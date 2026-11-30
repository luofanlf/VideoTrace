#!/usr/bin/env python3
"""Submit a concurrent burst of fresh MP4s to a dedicated test instance; retains media and tasks."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import importlib
import json
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid

bench = importlib.import_module('benchmark-parse')


def submit(base, media):
    path = f"{base}/api/media/{media['mediaId']}/parse"
    try:
        with urlopen(Request(path, method='POST'), timeout=15) as response:
            if response.status != 202:
                raise ValueError(f'unexpected status {response.status}')
            return json.load(response)['taskId']
    except HTTPError as error:
        if error.code != 429:
            raise
        if int(error.headers.get('Retry-After', 0)) < 1:
            raise ValueError('429 response missing Retry-After') from error
        return None


def verify(base, video, samples, concurrency, expected):
    base = base.rstrip('/')
    bench.require_mock(base)
    source = bench.SampleVideo(video)
    api = bench.upload.API(base)
    media = [source.upload_new(api, uuid.uuid4()) for _ in range(samples)]
    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        tasks = list(pool.map(lambda m: submit(base, m), media))
    elapsed = time.monotonic() - started
    accepted = [t for t in tasks if t is not None]
    denied = samples - len(accepted)
    print(json.dumps(dict(samples=samples, concurrency=concurrency, accepted=len(accepted), denied=denied,
                          durationMs=round(elapsed * 1000), taskIds=accepted), ensure_ascii=False))
    if not accepted or len(accepted) != len(set(accepted)):
        raise ValueError('expected distinct tasks for fresh contents')
    if (expected == 'limited') != bool(denied):
        raise ValueError(f'expected {expected} profile, got {denied} declined')
    for m, task in zip(media, tasks):
        if task is None:
            code, _ = bench.request(base, 'GET', f"/api/media/{m['mediaId']}/parse", 10)
            if code != 204:
                raise ValueError('declined submission created a task')
        elif submit(base, m) != task:
            raise ValueError('existing task did not bypass admission or its receipt changed')

    pending = set(accepted)
    deadline = time.monotonic() + 120
    while pending and time.monotonic() < deadline:
        for task in tuple(pending):
            _, result = bench.request(base, 'GET', f'/api/parse-tasks/{task}', 10)
            if result['status'] == 'FAILED':
                raise ValueError(f"task {task} failed: {result['error']}")
            if result['status'] == 'SUCCEEDED':
                pending.remove(task)
        if pending:
            time.sleep(.3)
    if pending:
        raise TimeoutError(f'accepted tasks still pending: {sorted(pending)}')
    print(f'all {len(accepted)} accepted tasks reached SUCCEEDED')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', default='http://127.0.0.1:19090')
    parser.add_argument('--video', required=True, type=Path, help='a small, preferably silent MP4')
    parser.add_argument('--samples', default=48, type=int)
    parser.add_argument('--concurrency', default=16, type=int)
    parser.add_argument('--expect', choices=('limited', 'unlimited'), default='limited')
    args = parser.parse_args()
    if min(args.samples, args.concurrency) < 1:
        parser.error('samples and concurrency must be positive')
    verify(args.base_url, args.video, args.samples, args.concurrency, args.expect)
