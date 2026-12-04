#!/usr/bin/env python3
"""Exercise the released conversation endpoints on separate copies of the same frozen video."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import time
import urllib.error
import urllib.request


HERE = Path(__file__).resolve()
spec = importlib.util.spec_from_file_location('vt_answer_eval', HERE.with_name('eval-answers.py'))
answers = importlib.util.module_from_spec(spec)
spec.loader.exec_module(answers)


def request(url, data=None):
    payload = None if data is None else json.dumps(data, ensure_ascii=False).encode()
    req = urllib.request.Request(url, data=payload, headers={'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=150) as result:
            return result.status, json.load(result) if result.status != 204 else None
    except urllib.error.HTTPError as exc:
        return exc.code, None


def history(base):
    status, value = request(base+'/conversation')
    if status != 200:
        raise ValueError(f'GET conversation returned {status}')
    return value


def run_case(base_url, task_id, label, variant):
    base = base_url.rstrip('/') + f'/api/parse-tasks/{task_id}'
    status, _ = request(base+'/conversation')
    if status != 204:
        raise ValueError(f'{label["id"]}: use a fresh isolated task, expected 204, got {status}')
    status, timeline = request(base+'/timeline')
    if status != 200:
        raise ValueError('Timeline unavailable')
    rows = answers.source_rows(timeline)
    turns = label.get('turns') or [label['first'], label['next']]
    result = {'id':label['id'], 'taskId':task_id, 'variant':variant, 'turns':[], 'freshStatus':204}
    conversation_id = None
    for index, question in enumerate(turns,1):
        query = {'question':question}
        if conversation_id is not None:
            query['conversationId'] = conversation_id
        started = time.monotonic()
        status, reply = request(base+'/ask',query)
        elapsed = round((time.monotonic()-started)*1000)
        if status != 200:
            result['turns'].append({'question':question,'httpStatus':status,'latencyMs':elapsed}); break
        if conversation_id is not None and reply['conversationId'] != conversation_id:
            raise ValueError('Conversation changed during a dialogue')
        conversation_id = reply['conversationId']
        checks = answers.check_answer(reply,rows,task_id)
        after = history(base)
        last = after['messages'][-2:]
        restored = (after['conversationId'] == conversation_id and len(after['messages'])==index*2
                    and [m['role'] for m in last] == ['USER','ASSISTANT']
                    and all(m['turnNo']==index for m in last) and last[0]['content']==question
                    and last[1]['id']==reply['messageId'] and last[1]['content']==reply['answer']
                    and last[1]['citations']==reply['citations'])
        result['turns'].append({'question':question, 'httpStatus':status, 'response':reply,
                                'latencyMs':elapsed,'citations':checks,'restored':restored})
        if not restored:
            raise ValueError('Stored turn differs from response')
        # Build the next request only from the persisted identifier, as a refreshed client does.
        conversation_id = after['conversationId']
    return result


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--base-url',required=True)
    p.add_argument('--tasks',type=Path,required=True,help='JSON mapping of registered case ID to a fresh task ID')
    p.add_argument('--cases',type=Path,default=HERE.parents[1]/'docs/evidence/qa-memory-transformer-zh/dialogues.json')
    p.add_argument('--variant',default='memory')
    p.add_argument('--only',nargs='+',help='Run selected case IDs')
    p.add_argument('--out',type=Path,required=True)
    args=p.parse_args()
    labels=answers.read(args.cases); tasks=answers.read(args.tasks)
    selected=[q for q in labels if args.only is None or q['id'] in args.only]
    if not selected or (args.only and set(args.only)!={q['id'] for q in selected}):
        p.error('unknown or empty case selection')
    if len({tasks[q['id']] for q in selected})!=len(selected):
        p.error('each case requires a distinct task')
    meta={'casesSha256':hashlib.sha256(args.cases.read_bytes()).hexdigest(),'tasks':{q['id']:tasks[q['id']] for q in selected},'variant':args.variant}
    report=answers.read(args.out) if args.out.exists() else {'meta':meta,'cases':{}}
    if report['meta']!=meta: p.error('existing output belongs to a different study')
    for q in selected:
        if q['id'] in report['cases']:
            continue
        row=run_case(args.base_url,tasks[q['id']],q,args.variant)
        report['cases'][q['id']]=row
        answers.write(args.out,report)
        print(q['id'],len(row['turns']),row['turns'][-1]['httpStatus'],flush=True)
    if len(selected)>1:
        a,b=selected[:2]; before=history(args.base_url.rstrip('/')+f'/api/parse-tasks/{tasks[b["id"]]}')
        other=report['cases'][a['id']]['turns'][0].get('response',{}).get('conversationId')
        if other is not None:
            dest=args.base_url.rstrip('/')+f'/api/parse-tasks/{tasks[b["id"]]}'
            status,_=request(dest+'/ask',{'conversationId':other,'question':'继续。'})
            report['crossTask']={'httpStatus':status,'historyUnchanged':history(dest)==before}
            answers.write(args.out,report)
    return int(any(row['turns'][-1]['httpStatus']!=200 for row in report['cases'].values()))


if __name__=='__main__':
    raise SystemExit(main())
