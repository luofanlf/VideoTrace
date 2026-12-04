#!/usr/bin/env python3
"""Verify the timeline pipeline on a dedicated local stack with real Qdrant.
Run the app in timeline mode with VT_QA_DEBUG=true, 3s parse windows, 1 frame
per window and the local model endpoints described in the architecture review.
The scripted transcript and unit vectors verify contracts, not model quality.
"""
import argparse
from contextlib import ExitStack
import importlib
import json
from pathlib import Path
import re
import threading
import time
from urllib.request import Request, urlopen
import uuid

legacy = importlib.import_module('verify-deepseek')
require = legacy.require
TRANSCRIPT = ['本节介绍公司成立。', '向日葵计划在第三季度启动。', '客户第二年没有续费。']


class Provider(legacy.Stub):
    def do_POST(self):
        try:
            payload = self.request_body()
            if self.path == '/v1/tools/asr':
                n = self.server.counts['asr']
                self.server.counts['asr'] += 1
                response = {'text': TRANSCRIPT[n]}
            elif self.path == '/v1/embeddings':
                rows = json.loads(payload)['input']
                self.server.counts['embedding'] += 1
                response = {'data': [{'index': i, 'embedding': self.vector(text)} for i, text in enumerate(rows)]}
            elif self.path == '/chat/completions':
                body = json.loads(payload)
                system, user = [message['content'] for message in body['messages']]
                if '概括时间轴' in system:
                    self.server.counts['outline'] += 1
                    result = {'summary': '成立、启动项目、客户续约', 'keywords': ['公司','向日葵','客户']}
                elif '将相邻批次' in system:
                    self.server.counts['outline'] += 1
                    result = {'chapters': [{'firstBatch': 0, 'lastBatch': 0, 'title': '公司经营',
                                            'summary': '项目与续约', 'keywords': ['公司','向日葵','客户']}]}
                elif '视频问答' in system:
                    if isinstance(user, str):
                        text, images = user, []
                    else:
                        text = '\n'.join(part['text'] for part in user if part['type'] == 'text')
                        images = [legacy.jpeg_digest(part) for part in user if part['type'] == 'image_url']
                    # The material sent to the model, not the user's question, must carry the cited row.
                    evidence, _, question = text.partition('[本轮证据·可引用]\n')[2].partition('\n[问题]\n')
                    ids = re.findall(r'^\[#(\d+)\] ', evidence, re.MULTILINE)
                    require(ids, 'QA prompt lacks time-indexed evidence')
                    seq = int(ids[0])
                    visual = '画面' in question
                    if visual and not images:
                        result = {'answer':'现有材料不足以回答。','citations':[],'needsFrames':[seq]}
                    else:
                        result = {'answer':f'核对到对应片段。[#{seq}]','citations':[seq],'needsFrames':[]}
                    self.server.counts['qa'] += 1
                else:
                    raise ValueError('unexpected chat stage')
                response = legacy.completion(result)
            else:
                raise ValueError('unexpected route')
            status = 200
        except Exception as error:
            self.server.errors.append(str(error))
            status, response = 400, {'error': 'invalid test request'}
        data = json.dumps(response, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def vector(self, text):
        # A deliberately known nearest neighbour for the synonym-only question.
        pos = 2 if any(x in text for x in ['没有续费','为何流失']) else 1 if '向日葵' in text else 0
        vector = [0.0] * self.server.dimension
        vector[pos] = 1.0
        return vector


def request(base, method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = Request(base + path, method=method, data=data, headers={'Content-Type': 'application/json'})
    with urlopen(req, timeout=30) as res:
        raw = res.read()
        return json.loads(raw) if raw else None


def wait_for(read, valid, timeout, errors):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = read()
        if errors:
            raise ValueError(errors[0])
        if result.get('status') == 'FAILED':
            raise ValueError(result.get('error') or 'task or index failed')
        if valid(result):
            return result
        time.sleep(.4)
    raise TimeoutError('timed out waiting for local pipeline')


def verify(args, counts, errors):
    base = args.base_url.rstrip('/')
    require(request(base, 'GET', '/api/parse-config').get('pipeline') == 'timeline', 'enable timeline pipeline')
    media = legacy.bench.SampleVideo(args.fixtures / 'cuts-audio.mp4').upload_new(legacy.bench.upload.API(base), uuid.uuid4())
    submit = f"/api/media/{media['mediaId']}/parse"
    task_id = request(base, 'POST', submit)['taskId']
    task = f'/api/parse-tasks/{task_id}'
    done = wait_for(lambda: request(base, 'GET', task), lambda r: r['status']=='SUCCEEDED', args.timeout, errors)
    require(done['timeline']['chapterCount'] == 1 and done['timeline']['report'] is None, 'outline and report contract')
    require(request(base,'GET',task+'/chapters/0')['title'] == '公司经营', 'outline unexpectedly degraded')
    rows = request(base, 'GET', task + '/timeline')
    require([r['text'] for r in rows] == TRANSCRIPT, 'unexpected source text or order')
    require(len(rows)==3 and all(r['src'] and r['seq']==i and abs(r['startSeconds']-3*i)<.1 for i,r in enumerate(rows)),
            'timeline provenance, timestamps or seq invalid')
    index = lambda: request(base,'GET',task+'/index')
    wait_for(index, lambda r:r['status']=='READY', args.timeout, errors)
    before = dict(counts)
    require(request(base,'POST',submit)['taskId']==task_id and counts==before, 'resubmission repeated offline work')
    modes = ['BM25_ONLY','DENSE_ONLY','HYBRID_GLOBAL','HYBRID_ROUTED']
    for mode in modes:
        question = '客户为何流失' if mode=='DENSE_ONLY' else '向日葵'
        found = request(base, 'POST', task+'/retrieve', {'mode':mode,'question':question})
        target = 2 if mode=='DENSE_ONLY' else 1
        require(found['ranked'] and found['ranked'][0]['seq']==target, f'{mode}: wrong first match')
        if mode != 'BM25_ONLY':
            require(found['dense'] and found['denseSeqs'][0]==target, f'{mode}: expected Qdrant result')
        if mode != 'DENSE_ONLY':
            require(found['bm25'] and found['bm25Seqs'][0]==target, f'{mode}: expected Lucene result')
        if mode == 'HYBRID_ROUTED':
            require(found['chapters']==[0], 'production query skipped outline routing')
    before_embedding = counts['embedding']
    at = request(base,'POST',task+'/ask',{'question':'00:07 讲了什么？'})
    require(any(c['startSeconds'] <= 7 < c['endSeconds'] for c in at['citations']), 'wrong time citation')
    require(counts['embedding']==before_embedding and not at['trace']['dense'], 'direct time requested a vector')
    image = request(base,'POST',task+'/ask',{'question':'00:04 的画面是什么？'})
    require(image['trace']['framesFetched'] > 0 and image['trace']['providerCalls']==2, 'visual follow-up missing')
    require(image['citations'] and image['citations'][0]['frameUrl'], 'visual citation missing')
    before = dict(counts)
    request(base,'POST',task+'/reindex')
    wait_for(index, lambda r:r['status']=='READY', args.timeout, errors)
    require(counts==before, 'unchanged reindex repeated ASR, outline or embeddings')
    print(f'PASS task={task_id} rows=3 modes=4 real_qdrant=true citations=true '
          f'visual_calls=2 same_version_reindex_model_calls=0 counts={counts}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url',default='http://127.0.0.1:29090')
    parser.add_argument('--fixtures',required=True,type=Path)
    parser.add_argument('--chat-port',default=29092,type=int)
    parser.add_argument('--embedding-port',default=29100,type=int)
    parser.add_argument('--dimension',default=1024,type=int)
    parser.add_argument('--timeout',default=150,type=int)
    args = parser.parse_args()
    counts = dict.fromkeys(['asr','outline','embedding','qa'],0)
    errors = []
    with ExitStack() as stack:
        for port in [args.chat_port,args.embedding_port]:
            server = stack.enter_context(legacy.ThreadingHTTPServer(('127.0.0.1',port),Provider))
            server.counts, server.errors, server.dimension = counts, errors, args.dimension
            threading.Thread(target=server.serve_forever,daemon=True).start()
            stack.callback(server.shutdown)
        verify(args,counts,errors)
