#!/usr/bin/env python3
"""Exercise parsing, duplicate delivery and ASR recovery on an isolated two-worker stack."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import importlib
import json
from pathlib import Path
import sys
from threading import Barrier
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid

bench = importlib.import_module('benchmark-parse')
upload = bench.upload
require = upload.require


def http(base, path, method='GET', body=None):
    data = json.dumps(body).encode() if body is not None else None
    request = Request(base + path, data=data, method=method, headers={'Content-Type': 'application/json'})
    with urlopen(request, timeout=20) as response:
        reply = response.read()
        return json.loads(reply) if reply else None


def wait(check, timeout, detail):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        value = check()
        if value:
            return value
        time.sleep(.15)
    raise upload.VerificationError('timeout: ' + detail)


def verify(args):
    base, peer, mock = (s.rstrip('/') for s in (args.base_url, args.peer_url, args.mock_url))
    require(base != peer, 'supply two distinct application instances')
    bench.require_mock(base)
    bench.require_mock(peer)
    api = upload.API(base)
    cuts = bench.SampleVideo(args.fixtures / 'cuts-audio.mp4')
    silent = bench.SampleVideo(args.fixtures / 'still-silent.mp4')
    def submit(host, mid):
        code, body = bench.request(host, 'POST', f'/api/media/{mid}/parse', 20)
        require(code == 202, f'expected 202, got {code}')
        return body['taskId']

    def terminal(tid, expected):
        def read():
            task = http(peer, f'/api/parse-tasks/{tid}')
            return task if task['status'] in ('SUCCEEDED', 'FAILED') else None
        task = wait(read, args.timeout, f'task {tid} terminal')
        require(task['status'] == expected, f'task {tid}: expected {expected}, got {task}')
        return task

    def workers():
        metrics = [http(host, '/api/parse-benchmark/metrics') for host in (base, peer)]
        return {key: sum(m[key] for m in metrics) for key in ('ffmpegStarts', 'skippedTerminal')}

    def events(tid):
        return [e for e in http(mock, '/metrics')['recent'] if str(e['taskId']) == str(tid)]

    def scenario(codes, retry_after=0):
        http(mock, '/scenario', 'POST', {'responses': codes, 'retryAfter': retry_after})

    original = http(mock, '/scenario')
    try:
        scenario([200])
        sample = cuts.upload_new(api, uuid.uuid4())
        before = workers()
        gate = Barrier(10)
        def renamed_submit(i):
            host = (base, peer)[i % 2]
            size = cuts.size + 24
            check = upload.API(host).json('check', dict(identifier=sample['md5'], filename=f'alias-{i}.mp4',
                                         totalSize=size, totalChunks=(size + upload.CHUNK_SIZE - 1) // upload.CHUNK_SIZE))
            require(upload.completed(upload.success(check, 'renamed media lookup')) == sample['mediaId'], 'renamed media ID mismatch')
            gate.wait(timeout=20)
            return submit(host, sample['mediaId'])
        with ThreadPoolExecutor(max_workers=10) as pool:
            ids = list(pool.map(renamed_submit, range(10)))
        require(len(set(ids)) == 1, f'concurrent submission created tasks {ids}')
        tid = ids[0]
        task = terminal(tid, 'SUCCEEDED')
        timeline = task['timeline']
        frames = timeline['frames']
        times = [f['timeSeconds'] for f in frames]
        require(len(times) == 3 and all(abs(x - y) < .15 for x, y in zip(times, [0, 3, 6])), f'unexpected scenes: {times}')
        require(timeline['hasAudio'] and timeline['transcriptSource'] == '模拟' and len(timeline['segments']) > 0,
                f'missing mock timeline: {timeline}')
        for segment in timeline['segments']:
            require(0 <= segment['startSeconds'] <= segment['endSeconds'] <= timeline['durationSeconds'] and segment['text'],
                    'invalid transcript segment')
        for frame in frames:
            with urlopen(base + frame['url'], timeout=20) as image:
                require(image.headers.get_content_type() == 'image/jpeg' and image.read(3) == b'\xff\xd8\xff', 'invalid JPEG frame')
        after = workers()
        require(after['ffmpegStarts'] - before['ffmpegStarts'] == 2 and len(events(tid)) == 1,
                'expected a single picture pass, a single audio pass and one ASR call')
        require(http(peer, f"/api/media/{sample['mediaId']}/parse")['taskId'] == tid, 'lost stored task')
        # Replay the same task after DB commit, as happens when the successful consume ACK is lost.
        for _ in range(3):
            http(base, f'/api/parse-benchmark/tasks/{tid}/redeliver', 'POST')
        def replay_metrics():
            current = workers()
            if current['skippedTerminal'] >= after['skippedTerminal'] + 3:
                return current
        final = wait(replay_metrics, args.timeout, 'all three replays consumed')
        require(final['ffmpegStarts'] == after['ffmpegStarts'] and len(events(tid)) == 1, 'replay restarted parsing')
        print(f'PASS submissions=10 taskIds={set(ids)} frames={times} ffmpegStarts=2 asrCalls=1 confirmedReplays=3', flush=True)

        silent_id = submit(base, silent.upload_new(api, uuid.uuid4())['mediaId'])
        task = terminal(silent_id, 'SUCCEEDED')
        timeline = task['timeline']
        require(not timeline['hasAudio'] and timeline['transcriptSource'] == '无音轨' and not timeline['segments']
                and [f['timeSeconds'] for f in timeline['frames']] == [0] and not events(silent_id), 'invalid silent timeline')
        data = (args.fixtures / 'invalid.txt').read_bytes() + uuid.uuid4().bytes
        digest = upload.md5(data)
        require(api.check(digest, 'invalid.txt', data)['status'] == 'NEW', 'invalid-media fixture reused')
        upload.success(api.chunk(digest, 0, data), 'invalid file upload')
        invalid_id = submit(base, upload.completed(upload.success(api.merge(digest), 'invalid file merge')))
        error = terminal(invalid_id, 'FAILED')['error']
        require(error and not events(invalid_id), 'missing invalid-media error or unexpected external call')
        print(f'PASS silent task={silent_id} frames=1 asrCalls=0; invalid task={invalid_id} error={error}', flush=True)

        for responses, observed, expected, retry_after in [
                ([429, 503, 200], [429, 503, 200], 'SUCCEEDED', 2),
                ([503], [503, 503, 503], 'FAILED', 0),
                ([401], [401], 'FAILED', 0)]:
            scenario(responses, retry_after)
            tid = submit(base, cuts.upload_new(api, uuid.uuid4())['mediaId'])
            task = terminal(tid, expected)
            trace = events(tid)
            require([e['status'] for e in trace] == observed and task['attempts'] == len(observed),
                    f"task {tid}: expected {observed}, attempts={task['attempts']}, trace={trace}")
            gaps = [round(b['time'] - a['time'], 3) for a, b in zip(trace, trace[1:])]
            require(all(gap >= max(2**i, retry_after) - .05 for i, gap in enumerate(gaps)), f'backoff too short: {gaps}')
            print(f"PASS task={tid} responses={observed} attempts={task['attempts']} gapsSeconds={gaps}", flush=True)
    finally:
        http(mock, '/scenario', 'POST', original)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--base-url', default='http://127.0.0.1:19090')
    cli.add_argument('--peer-url', required=True, help='second instance on the same database, Redis and MQ group')
    cli.add_argument('--mock-url', default='http://127.0.0.1:19092')
    cli.add_argument('--fixtures', type=Path, required=True, help='directory from make-parse-fixtures.py')
    cli.add_argument('--timeout', type=float, default=120, help='seconds per terminal/replay wait')
    try:
        verify(cli.parse_args())
    except HTTPError as exc:
        sys.exit(f'FAIL HTTP {exc.code} {exc.url}: {exc.read(1024).decode(errors="replace")}')
    except (ValueError, OSError, upload.VerificationError) as exc:
        sys.exit(f'FAIL {exc}')
