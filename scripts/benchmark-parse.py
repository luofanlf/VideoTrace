#!/usr/bin/env python3
"""Compare synchronous parsing with queued task submission on a local test instance.

Uploads and retains one fresh MP4 for each sample. The server's benchmark profile
must expose the sync endpoint with its own parse version. Transcription is simulated.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import importlib
import json
import math
import os
from pathlib import Path
import platform
import struct
import sys
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid

# Reuse the multipart implementation that exercises the public upload API.
upload = importlib.import_module("verify-upload")


def request(base, method, route, timeout):
    with urlopen(Request(base + route, method=method), timeout=timeout) as response:
        data = response.read()
        return response.status, json.loads(data) if data else None


def require_mock(base):
    _, config = request(base, 'GET', '/api/parse-config', 10)
    if config['provider'] != 'mock':
        raise ValueError('This local benchmark requires VT_PARSE_PROVIDER=mock')


class SampleVideo:
    def __init__(self, filename):
        self.path = filename
        self.size = filename.stat().st_size
        self.digest = hashlib.md5()
        with filename.open('rb') as stream:
            if stream.read(8)[4:] != b'ftyp':
                raise ValueError(f'{filename} must be an MP4 with an ftyp header')
            stream.seek(0)
            for part in iter(lambda: stream.read(upload.CHUNK_SIZE), b''):
                self.digest.update(part)

    def upload_new(self, api, token):
        # A trailing ISO BMFF free box changes the content hash without changing the tracks.
        suffix = struct.pack('>I4s16s', 24, b'free', token.bytes)
        digest = self.digest.copy()
        digest.update(suffix)
        identifier = digest.hexdigest()
        size = self.size + len(suffix)
        count = math.ceil(size / upload.CHUNK_SIZE)
        check = upload.success(api.json('check', dict(identifier=identifier,
            filename=f'benchmark-{token}.mp4', totalSize=size, totalChunks=count)), 'upload check')
        if check['status'] != 'NEW':
            raise ValueError(f'benchmark input unexpectedly reused {identifier}')
        with self.path.open('rb') as stream:
            for index in range(count):
                data = stream.read(upload.CHUNK_SIZE)
                room = upload.CHUNK_SIZE - len(data)
                data += suffix[:room]
                suffix = suffix[room:]
                upload.success(api.chunk(identifier, index, data), f'upload chunk {index}')
        media_id = upload.completed(upload.success(api.merge(identifier), 'upload merge'))
        return dict(mediaId=media_id, md5=identifier, video=self.path.name)


def measure(base, media, mode, timeout, poll):
    row = dict(mediaId=media['mediaId'], video=media['video'], md5=media['md5'])
    try:
        if mode == 'async':
            code, _ = request(base, 'GET', f"/api/media/{row['mediaId']}/parse", timeout)
            if code != 204:
                raise ValueError('task existed before measurement')
            endpoint = f"/api/media/{row['mediaId']}/parse"
        else:
            endpoint = f"/api/parse-benchmark/media/{row['mediaId']}/sync"
        started = time.monotonic()
        code, task = request(base, 'POST', endpoint, timeout)
        row['httpMs'] = round((time.monotonic() - started) * 1000, 3)
        row['submitStatus'] = code
        if mode == 'async' and code != 202:
            raise ValueError(f'expected 202, received {code}')
        row['taskId'] = task['taskId']
        if mode == 'async':
            deadline = started + timeout
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError('task did not reach a terminal state')
                _, task = request(base, 'GET', f"/api/parse-tasks/{row['taskId']}", remaining)
                if task['status'] in ('FAILED', 'SUCCEEDED'):
                    break
                time.sleep(min(poll, remaining))
        row.update(status=task['status'], queueMs=task.get('queueMs'), elapsedMs=task.get('elapsedMs'))
        if row['status'] != 'SUCCEEDED':
            raise ValueError(task.get('error') or 'parse failed')
        if row['queueMs'] is None or row['elapsedMs'] is None:
            raise ValueError('terminal task has missing server-side queue or completion time')
    except HTTPError as e:
        row.update(error=f'HTTP {e.code}', errorBody=e.read(1024).decode(errors='replace'))
    except (KeyError, ValueError, TypeError, OSError) as e:
        row['error'] = str(e)
    return row


def distribution(values):
    values = sorted(values)
    if not values:
        return dict(count=0, p50=None, p95=None)
    return dict(count=len(values), p50=values[math.ceil(.50 * len(values)) - 1],
                p95=values[math.ceil(.95 * len(values)) - 1])


def summarize(rows):
    successful = [row for row in rows if 'error' not in row]
    # Keep HTTP timing for every accepted request, even if parsing later fails.
    return dict(total=len(rows), completed=len(successful),
                errorRate=(len(rows) - len(successful)) / len(rows) if rows else None,
                httpMs=distribution(row['httpMs'] for row in rows if 'submitStatus' in row),
                queueMs=distribution(row['queueMs'] for row in successful),
                elapsedMs=distribution(row['elapsedMs'] for row in successful))


def benchmark(options):
    run_id = uuid.uuid4()
    videos = [SampleVideo(path) for path in options.video]
    base = options.base_url.rstrip('/')
    require_mock(base)
    api = upload.API(base)
    report = dict(runId=str(run_id), startedAt=datetime.now(timezone.utc).isoformat(),
                  clientPlatform=platform.platform(), clientMachine=platform.machine(),
                  cpuCount=os.cpu_count(), python=platform.python_version(), environment=options.environment,
                  baseUrl=base, concurrency=options.concurrency, warmupCount=options.warmup,
                  requestedSamples=options.samples, taskTimeoutSeconds=options.timeout, pollSeconds=options.poll,
                  methodology='Closed-loop, equal concurrency per arm; same uploaded bytes with separate parse versions; '
                              'sync includes parsing, async HTTP ends on durable 202 receipt; queueMs and elapsedMs '
                              'come from terminal server timestamps. Warmups and uploads excluded. '
                              'Nearest-rank percentiles; transcription is simulated.',
                  videos=[dict(path=str(v.path), bytes=v.size, originalMd5=v.digest.hexdigest()) for v in videos])
    try:
        for phase, count in [('warmup', options.warmup), ('measurement', options.samples)]:
            print(f'{phase}: preparing {count} fresh MP4s', file=sys.stderr, flush=True)
            samples = [videos[i % len(videos)].upload_new(api, uuid.uuid5(run_id, f'{phase}-{i}'))
                       for i in range(count)]
            arms = {}
            report[phase] = arms
            for mode in ['sync', 'async']:
                print(f'{phase}: {mode}, {count} samples', file=sys.stderr, flush=True)
                with ThreadPoolExecutor(max_workers=options.concurrency) as pool:
                    rows = list(pool.map(lambda sample: measure(base, sample, mode, options.timeout, options.poll), samples))
                if mode == 'async':
                    sync_ids = {r['taskId'] for r in arms['sync']['rows'] if 'taskId' in r}
                    for row in rows:
                        if row.get('taskId') in sync_ids:
                            row['error'] = 'sync and async unexpectedly reused a task ID'
                arms[mode] = dict(summary=summarize(rows), rows=rows)
                if phase == 'warmup' and arms[mode]['summary']['errorRate']:
                    raise ValueError(f'{mode} warmup failed; see warmup rows')
    except (OSError, TypeError, KeyError, ValueError, upload.VerificationError) as e:
        report['error'] = str(e)
    valid = 'error' not in report and all(
        report['measurement'][m]['summary']['completed'] == options.samples for m in ('async', 'sync'))
    report['allCompleted'] = valid
    report['asyncSubmitP95Under50ms'] = (
        report['measurement']['async']['summary']['httpMs']['p95'] < 50
        if valid and options.samples >= 100 else None)
    report['finishedAt'] = datetime.now(timezone.utc).isoformat()
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', default='http://127.0.0.1:19090')
    parser.add_argument('--video', type=Path, action='append', required=True, help='source MP4, repeatable')
    parser.add_argument('--samples', type=int, default=100)
    parser.add_argument('--warmup', type=int, default=5)
    parser.add_argument('--concurrency', type=int, default=1, help='active requests/tasks per arm')
    parser.add_argument('--timeout', type=float, default=300, help='maximum seconds per task')
    parser.add_argument('--poll', type=float, default=.25, help='task status polling interval in seconds')
    parser.add_argument('--output', type=Path, help='JSON report, stdout by default')
    parser.add_argument('--environment', default='', help='server hardware, JVM/worker and rate-limit settings')
    options = parser.parse_args()
    if min(options.samples, options.warmup, options.concurrency, options.timeout, options.poll) <= 0:
        parser.error('samples, warmup, concurrency, timeout and poll interval must be positive')
    report = benchmark(options)
    result = json.dumps(report, ensure_ascii=False, indent=2)
    if options.output:
        options.output.write_text(result + '\n', encoding='utf-8')
    else:
        print(result)
    return 0 if report['allCompleted'] else 1


if __name__ == '__main__':
    sys.exit(main())
