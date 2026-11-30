#!/usr/bin/env python3
"""Loopback mock ASR. Responses advance per valid WAV request and repeat the last code."""
import argparse
from collections import Counter, deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import struct
import tempfile
import threading
import time
import wave


def serve(port, responses, retry_after):
    lock = threading.Lock()
    totals = Counter()
    recent = deque(maxlen=1000)
    scenario = {'responses': responses, 'retryAfter': retry_after, 'index': 0}

    class Handler(BaseHTTPRequestHandler):
        def send_json(self, status, body, retry=None):
            data = json.dumps(body, ensure_ascii=False).encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(data)))
            if retry is not None:
                self.send_header('Retry-After', str(retry))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.path == '/scenario':
                with lock:
                    current = dict(scenario)
                return self.send_json(200, current)
            if self.path != '/metrics':
                return self.send_json(404, {})
            with lock:
                metrics = {'calls': sum(totals.values()), 'byStatus': dict(totals), 'recent': list(recent)}
            self.send_json(200, metrics)

        def do_POST(self):
            if self.path == '/scenario':
                return self.set_scenario()
            if self.path != '/transcribe':
                return self.send_json(404, {})
            try:
                length = int(self.headers.get('Content-Length', '-1'))
            except ValueError:
                length = -1
            if not 44 <= length <= 2**31:
                return self.send_json(400, {'message': 'expected a WAV body with Content-Length'})
            try:
                with tempfile.TemporaryFile() as audio:
                    remaining = length
                    while remaining:
                        block = self.rfile.read(min(remaining, 64 * 1024))
                        if not block:
                            raise ValueError('truncated body')
                        audio.write(block)
                        remaining -= len(block)
                    audio.seek(0)
                    with wave.open(audio, 'rb') as wav:
                        duration = wav.getnframes() / wav.getframerate()
            except (ValueError, EOFError, wave.Error, struct.error):
                return self.send_json(400, {'message': 'invalid WAV'})
            with lock:
                codes = scenario['responses']
                code = codes[min(scenario['index'], len(codes) - 1)]
                scenario['index'] += 1
                delay = scenario['retryAfter']
                totals[code] += 1
                recent.append({'time': time.time(), 'status': code, 'taskId': self.headers.get('X-Task-Id')})
            if code != 200:
                return self.send_json(code, {'message': f'simulated HTTP {code}'},
                                      retry=delay if code in (429, 503) else None)
            self.send_json(200, {'segments': [{'startSeconds': 0, 'endSeconds': duration,
                                               'text': '模拟转写：已读取此段音轨。'}]})

        def set_scenario(self):
            try:
                length = int(self.headers.get('Content-Length', '-1'))
                if not 0 < length <= 4096:
                    raise ValueError
                setting = json.loads(self.rfile.read(length))
                codes = setting['responses']
                delay = setting.get('retryAfter')
                index = setting.get('index', 0)
                if type(index) is not int or index < 0:
                    raise ValueError
                if not isinstance(codes, list) or not codes or any(
                    type(code) is not int or code != 200 and not 400 <= code <= 599 for code in codes
                ):
                    raise ValueError
                if delay is not None and (type(delay) is not int or delay < 0):
                    raise ValueError
            except (KeyError, TypeError, ValueError):
                return self.send_json(400, {'message': 'invalid scenario'})
            with lock:
                scenario.update(responses=codes, retryAfter=delay, index=index)
            self.send_json(200, {'responses': codes})

    ThreadingHTTPServer(('127.0.0.1', port), Handler).serve_forever()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=19092)
    parser.add_argument('--responses', default='200', help='comma-separated HTTP status sequence')
    parser.add_argument('--retry-after', type=int, default=None, metavar='SECONDS')
    args = parser.parse_args()
    try:
        codes = [int(value) for value in args.responses.split(',')]
    except ValueError:
        parser.error('responses must be integers')
    if not codes or any(code != 200 and not 400 <= code <= 599 for code in codes):
        parser.error('use 200 or HTTP errors from 400 to 599')
    serve(args.port, codes, args.retry_after)
