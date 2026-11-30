#!/usr/bin/env python3
"""Run against a dedicated DeepSeek-mode test stack using an in-process HTTP double.

Configure the app's DeepSeek endpoint for 127.0.0.1:<stub-port> with API key
contract-test, VT_PARSE_WINDOW_SECONDS=3 and VT_PARSE_FRAMES_PER_WINDOW=1.
Both existing fixture videos will be retained in that stack.
"""
import argparse
import base64
from email import policy
from email.parser import BytesParser
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib
import io
import json
from pathlib import Path
import re
import sys
import threading
import time
from urllib.request import urlopen
import uuid
import wave

bench = importlib.import_module('benchmark-parse')
require = bench.upload.require
SPEECH = '本地协议测试音轨'
SUMMARY = '本地协议测试报告'
OCR_TEXT = '本地 OCR 测试 +56K'


def completion(content):
    return {'id': 'contract', 'object': 'chat.completion', 'created': 1, 'model': 'deepseek-flash',
            'choices': [{'index': 0, 'message': {'role': 'assistant', 'content': json.dumps(content, ensure_ascii=False)},
                         'finish_reason': 'stop'}]}


def jpeg_digest(part):
    require(part['type'] == 'image_url', 'expected image block')
    prefix, encoded = part['image_url']['url'].split(',', 1)
    require(prefix == 'data:image/jpeg;base64', 'expected inline JPEG')
    jpeg = base64.b64decode(encoded, validate=True)
    require(jpeg.startswith(b'\xff\xd8\xff') and jpeg.endswith(b'\xff\xd9'), 'invalid JPEG')
    return hashlib.sha256(jpeg).digest()


class Stub(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def request_body(self):
        limit = 48 * 1024**2
        if self.headers.get('Transfer-Encoding', '').lower() == 'chunked':
            data = bytearray()
            while True:
                size = int(self.rfile.readline(128).split(b';', 1)[0].strip(), 16)
                if not size:
                    return bytes(data)
                require(size > 0 and len(data) + size <= limit, 'invalid chunk length')
                data.extend(self.rfile.read(size))
                require(self.rfile.read(2) == b'\r\n', 'incomplete HTTP chunk')
        length = int(self.headers.get('Content-Length', '0'))
        require(0 < length <= limit, 'invalid request size')
        return self.rfile.read(length)

    def do_POST(self):
        try:
            require(self.headers.get('Authorization') == 'Bearer contract-test', 'unexpected test bearer')
            payload = self.request_body()
            if self.path == '/v1/tools/asr':
                status, result = self.asr(payload)
            else:
                require(self.path == '/chat/completions', 'unexpected endpoint ' + self.path)
                body = json.loads(payload)
                require(body['model'] == 'deepseek-flash', 'expected deepseek-flash')
                system = next(m['content'] for m in body['messages'] if m['role'] == 'system')
                contents = next(m['content'] for m in body['messages'] if m['role'] == 'user')
                if isinstance(contents, str):
                    contents = [{'type': 'text', 'text': contents}]
                if contents[0].get('text', '').startswith('frameId: '):
                    result = self.ocr(contents)
                else:
                    result = self.report(system, contents)
                status = 200
        except Exception as error:
            self.server.errors.append(str(error))
            status, result = 400, {'error': 'invalid contract-test request'}
        data = json.dumps(result, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def asr(self, payload):
        header = 'Content-Type: ' + self.headers.get('Content-Type', '') + '\r\n\r\n'
        parts = BytesParser(policy=policy.default).parsebytes(header.encode() + payload)
        files = [p for p in parts.iter_parts() if p.get_param('name', header='content-disposition') == 'file']
        require(len(files) == 1 and files[0].get_content_type() == 'audio/wav', 'expected one WAV file part')
        audio = files[0].get_payload(decode=True)
        with wave.open(io.BytesIO(audio), 'rb') as wav:
            require((wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) == (1, 2, 16000), 'wrong PCM format')
            duration = wav.getnframes() / wav.getframerate()
            require(2.94 < duration < 3.06, 'unexpected fixture audio duration')
            require(len(wav.readframes(wav.getnframes())) == wav.getnframes() * 2, 'truncated audio')
        self.server.audio.append(hashlib.sha256(audio).digest())
        if len(self.server.audio) == 1:
            self.await_other_branch()
            return 429, {'error': 'simulated rate limit'}
        return 200, {'text': SPEECH + str(len(self.server.audio) - 1), 'duration_ms': round(duration * 1000), 'request_id': 'contract-test'}

    def await_other_branch(self):
        # Neither HTTP handler returns until the sibling branch has arrived.
        try:
            self.server.parallel.wait(timeout=15)
        except threading.BrokenBarrierError as error:
            raise ValueError('ASR and OCR did not reach the test provider concurrently') from error

    def ocr(self, contents):
        require(len(contents) in (2, 6), 'expected all fixture images in one OCR request')
        images, items = [], []
        for i in range(0, len(contents), 2):
            frame_id = f'F{i // 2}'
            require(contents[i] == {'type': 'text', 'text': 'frameId: ' + frame_id}, 'invalid OCR frame ID')
            images.append(jpeg_digest(contents[i + 1]))
            items.append({'frameId': frame_id, 'text': ''})
        # Synthetic text for checking its transport and citation, independent of OCR quality.
        items[-1]['text'] = OCR_TEXT
        self.server.ocr_batches.append(images)
        if len(images) == 1:
            # The provider can omit the frames wrapper for a single labeled image.
            return completion(items[0])
        self.await_other_branch()
        return completion({'frames': list(reversed(items))})

    def report(self, system, contents):
        prompt = '\n'.join(part['text'] for part in contents if part['type'] == 'text')
        images = [jpeg_digest(part) for part in contents if part['type'] == 'image_url']
        stage = next((s for s in ('章节执行器', '章节审阅器', '全片概览') if s in system), None)
        require(stage is not None, 'unknown report stage')
        self.server.stages.append(stage)
        frames = self.server.ocr_batches[-1]
        if stage == '全片概览':
            for index in range(len(frames)):
                require(f'测试章节{index}' in prompt, 'overview is missing an approved chapter')
            return completion({'summary': SUMMARY})
        frame_ids = re.findall(r'^F(\d+) \[', prompt, flags=re.MULTILINE)
        require(len(images) == len(frame_ids) == 1, 'expected one labeled frame per window')
        index = int(frame_ids[0])
        require(index < len(frames) and images[0] == frames[index], 'wrong JPEG for the cited frame')
        if stage == '章节审阅器':
            if not self.server.rejected:
                self.server.rejected = True
                return completion({'approved': False, 'feedback': '纠正草稿中的人数'})
            return completion({'approved': True, 'feedback': ''})
        sections = [{'evidenceId': f'F{index}', 'text': '关键帧依据'}]
        if index == len(frames) - 1:
            require(OCR_TEXT in prompt, 'last chapter did not receive the screen text')
            sections.append({'evidenceId': f'O{index}', 'text': OCR_TEXT})
        if len(frames) == 3:
            require(SPEECH + str(index + 1) in prompt, 'window speech mismatch')
            sections.append({'evidenceId': f'T{index}', 'text': SPEECH + str(index + 1)})
        summary = f'测试章节{index}' if self.server.rejected else '待修订草稿'
        return completion({'title': f'第 {index + 1} 章', 'summary': summary, 'sections': sections})


def verify(options, stub):
    base = options.base_url.rstrip('/')
    request = lambda method, path: bench.request(base, method, path, 15)
    _, config = request('GET', '/api/parse-config')
    require(config['provider'] == 'deepseek' and config['configured'], 'test stack needs DeepSeek mode and dummy key')
    for sample, has_audio in [('cuts-audio.mp4', True), ('still-silent.mp4', False)]:
        media = bench.SampleVideo(options.fixtures / sample).upload_new(bench.upload.API(base), uuid.uuid4())
        path = f"/api/media/{media['mediaId']}/parse"
        code, receipt = request('POST', path)
        require(code == 202, 'expected a durable task receipt')
        deadline = time.monotonic() + options.timeout
        while time.monotonic() < deadline:
            _, task = request('GET', f"/api/parse-tasks/{receipt['taskId']}")
            if stub.errors:
                raise ValueError(stub.errors[0])
            if task['status'] == 'FAILED':
                raise ValueError(task['error'])
            if task['status'] == 'SUCCEEDED':
                break
            time.sleep(.2)
        else:
            raise TimeoutError('no terminal result')
        timeline = task['timeline']
        hashes = stub.ocr_batches[-1]
        count = 3 if has_audio else 1
        require(len(hashes) == len(timeline['frames']) == timeline['chapterCount'] == count, 'unexpected coverage')
        require(timeline['transcriptSource'] == ('DeepSeek ASR' if has_audio else '无音轨'), 'wrong transcript attribution')
        require(timeline['report']['summary'] == SUMMARY, 'approved overview missing')
        base_path = f"/api/parse-tasks/{task['taskId']}/chapters"
        _, catalog = request('GET', base_path)
        require(len(catalog) == count, 'chapter catalog incomplete')
        entries = timeline['context']['evidence']
        require([e['startSeconds'] for e in entries] == sorted(e['startSeconds'] for e in entries), 'unordered context')
        by_id = {e['id']: e for e in entries}
        require(len(timeline['segments']) == (count if has_audio else 0), 'ASR coverage mismatch')
        for i, item in enumerate(catalog):
            start, end = i * 3, (i + 1) * 3
            require((item['index'], item['startSeconds'], item['endSeconds']) == (i, start, end), 'gap in chapter coverage')
            _, chapter = request('GET', f'{base_path}/{i}')
            require(chapter['summary'] == f'测试章节{i}', 'unapproved chapter or wrong section')
            citations = {s['evidenceId'] for s in chapter['sections']}
            expected = {f'F{i}'} | ({f'T{i}'} if has_audio else set()) | ({f'O{i}'} if i == count - 1 else set())
            require(citations == expected, 'chapter evidence was lost')
            frame = timeline['frames'][i]
            require(by_id[f'F{i}']['startSeconds'] == frame['timeSeconds'] == start, 'frame time mismatch')
            with urlopen(base + frame['url'], timeout=10) as image:
                require(hashlib.sha256(image.read()).digest() == hashes[i], 'stored JPEG differs from OCR input')
            for section in chapter['sections']:
                e = by_id[section['evidenceId']]
                require((section['startSeconds'], section['endSeconds']) == (e['startSeconds'], e['endSeconds']),
                        'chapter citation does not resolve to the original evidence')
            if has_audio:
                require(by_id[f'T{i}']['text'] == SPEECH + str(i + 1), 'wrong stored speech')
            if i == count - 1:
                require(by_id[f'O{i}']['text'] == OCR_TEXT, 'last window lost its OCR')
        before = (len(stub.audio), len(stub.ocr_batches), len(stub.stages))
        _, repeat = request('POST', path)
        _, existing = request('GET', path)
        require(repeat['taskId'] == task['taskId'] and existing['timeline'] == timeline, 'completed result was not reused')
        require(before == (len(stub.audio), len(stub.ocr_batches), len(stub.stages)), 'cached task made extra calls')
        print(f"PASS {sample}: task={task['taskId']} windows={count}, final OCR citation=O{count - 1}", flush=True)
    require(len(stub.audio) == 4 and stub.audio[0] == stub.audio[1], 'expected one 429 and three successful ASR windows')
    require(len(stub.ocr_batches) == 2, 'unexpected OCR batch count')
    require(stub.stages.count('章节执行器') == stub.stages.count('章节审阅器') == 5, 'expected exactly one chapter rewrite')
    require(stub.stages.count('全片概览') == 2, 'unexpected overview count')
    print('PASS concurrent recognition, 429 replay, bounded Critic rewrite, MySQL chapter publication and task reuse')



if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--base-url', default='http://127.0.0.1:29090')
    cli.add_argument('--stub-port', type=int, default=29092)
    cli.add_argument('--timeout', type=float, default=120)
    cli.add_argument('--fixtures', type=Path, required=True)
    options = cli.parse_args()
    try:
        with ThreadingHTTPServer(('127.0.0.1', options.stub_port), Stub) as stub:
            stub.errors, stub.audio, stub.ocr_batches, stub.stages = [], [], [], []
            stub.rejected = False
            stub.parallel = threading.Barrier(2)
            thread = threading.Thread(target=stub.serve_forever, daemon=True)
            thread.start()
            try:
                verify(options, stub)
            finally:
                stub.shutdown()
                thread.join()
    except (ValueError, OSError, bench.upload.VerificationError) as error:
        sys.exit(f'FAIL {error}')
