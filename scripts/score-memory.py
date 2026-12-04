#!/usr/bin/env python3
"""Recompute the frozen two-turn B5 results. --timeline additionally verifies the private API timeline."""
import argparse
import hashlib
import importlib.util
import math
import statistics
from pathlib import Path

HERE = Path(__file__).resolve()
EVIDENCE = HERE.parents[1] / 'docs/evidence'
spec = importlib.util.spec_from_file_location('answer_eval', HERE.with_name('eval-answers.py'))
answers = importlib.util.module_from_spec(spec)
spec.loader.exec_module(answers)


def require(test, message):
    if not test:
        raise ValueError(message)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def rate(count, total):
    return {'count': count, 'total': total, 'fraction': count / total if total else None}


def distribution(values):
    observed = [v for v in values if v is not None]
    require(all(answers.valid_count(v) for v in observed), 'Invalid measurement')
    return {'observed': len(observed), 'total': len(values),
            'p50': statistics.median(observed) if observed else None,
            'p95': answers.p95(observed) if observed else None,
            'max': max(observed, default=None)}


def frozen_rows(source, timeline, expected_digest):
    size, end = source['windowSeconds'], source['publishedDurationSeconds']
    require(source['rows'] == math.ceil(end / size) == 66, 'Unexpected frozen windows')
    frame_row = int(source['visualEvidence']['frameTimeSeconds'] // size)
    rows = {s: {'seq': s, 'startSeconds': s * size, 'endSeconds': min((s + 1) * size, end),
                'src': [{'frameIndex': 0}] if s == frame_row else []} for s in range(66)}
    if timeline is None:
        return rows
    snapshot = answers.read(timeline)
    require(answers.digest(snapshot) == expected_digest, 'Private timeline SHA-256 mismatch')
    original = answers.source_rows(snapshot)
    require(rows.keys() == original.keys(), 'Unexpected private timeline rows')
    for s, row in rows.items():
        actual = original[s]
        require(all(row[k] == actual[k] for k in ('startSeconds', 'endSeconds'))
                and [x['frameIndex'] for x in actual['src'] if x.get('frameIndex') is not None]
                == [x['frameIndex'] for x in row['src']], f'Public window or frame mismatch #{s}')
    return original


def evaluate_turn(turn, rows, task):
    require(turn['httpStatus'] == 200, 'Incomplete frozen study: a turn failed')
    response = turn['response']
    trace = response['trace']
    checked = answers.check_answer(response, rows, task)
    require(checked == turn['citations'], 'Stored citation audit differs from recomputation')
    previous, current = trace['previousLines'], trace['currentLines']
    for lines in (previous, current):
        require(all(answers.valid_count(s) and s in rows for s in lines) and len(set(lines)) == len(lines),
                'Duplicated or unknown evidence row')
    require(set(trace['lines']) == set(previous) | set(current), 'Visible set differs from previous/current rows')
    require(len(previous) == trace['previousRows'], 'Previous row count mismatch')
    require(type(turn['restored']) is bool, 'Missing restore comparison')
    return {'latencyMs': turn['latencyMs'], 'restored': turn['restored'], **checked,
            'providerCalls': trace['providerCalls'], 'contextChars': trace['contextChars'],
            'promptTokens': trace.get('promptTokens'), 'completionTokens': trace.get('completionTokens')}


def recall(first, final, intervals, rows):
    first_cites = list(dict.fromkeys(c['seq'] for c in first['citations']))
    previous = set(final['trace']['previousLines'])
    current = set(final['trace']['currentLines'])
    missing = set(first_cites) - previous
    require(previous <= set(first_cites), 'Previous evidence was not cited in the prior reply')
    matches = []
    for start, end in intervals:
        require(0 <= start < end, 'Invalid annotated time interval')
        target = {s for s, row in rows.items() if row['startSeconds'] < end and start < row['endSeconds']}
        require(target, 'Annotated time interval has no frozen row')
        matches.append({'rangeSeconds': [start, end], 'eligibleSeqs': sorted(target),
                        'fromPrevious': sorted(previous & target), 'fromCurrent': sorted(current & target),
                        'visibleHits': sorted((previous | current) & target)})
    return {'firstCited': first_cites, 'previousLines': sorted(previous), 'missingPrevious': sorted(missing),
            'allPreviousCitationsReturned': bool(first_cites) and not missing,
            'targets': matches, 'allTargetRangesVisible': bool(matches) and all(m['visibleHits'] for m in matches)}


def audit_run(run, variant, labels, rows, labels_sha):
    ids = set(labels)
    require(run['meta']['casesSha256'] == labels_sha and run['meta']['variant'] == variant,
            'Variant or question-set SHA-256 mismatch')
    require(ids == set(run['cases']) == set(run['meta']['tasks']), 'Unexpected or missing cases')
    require(len(set(run['meta']['tasks'].values())) == len(ids), 'Shared task between cases')
    audits = {}
    conversations = set()
    for case_id, label in labels.items():
        case = run['cases'][case_id]
        require(case['id'] == case_id and case['taskId'] == run['meta']['tasks'][case_id]
                and case['variant'] == variant and case['freshStatus'] == 204, f'Invalid fresh task {case_id}')
        turns = case['turns']
        require([t['question'] for t in turns] == [label['first'], label['next']], f'Unexpected turns {case_id}')
        audits[case_id] = [evaluate_turn(t, rows, case['taskId']) for t in turns]
        first, second = [t['response'] for t in turns]
        cid = first['conversationId']
        require(cid not in conversations and cid == second['conversationId'] and first['messageId'] != second['messageId'],
                f'Conversation ID or message ID mismatch in {case_id}')
        conversations.add(cid)
    return audits


def summarize_turns(turns):
    total = len(turns)
    citations = sum(t['checked'] for t in turns)
    invalid = sum(t['invalid'] for t in turns)
    summary = {'turns': total, 'restoreMatchesServerRead': rate(sum(t['restored'] for t in turns), total),
               'validCitations': rate(citations - invalid, citations),
               'turnsWithZeroInvalidCitations': rate(sum(t['invalid'] == 0 for t in turns), total),
               'turnsWithinTwoProviderCalls': rate(sum(t['providerCalls'] <= 2 for t in turns), total)}
    for field in ('latencyMs', 'providerCalls', 'contextChars', 'promptTokens', 'completionTokens'):
        summary[field] = distribution([t[field] for t in turns])
    return summary


def score(folder, timeline=None):
    labels_path = folder / 'dialogues.json'
    labels_sha = sha(labels_path)
    registered = answers.read(labels_path)
    labels = {q['id']: q for q in registered}
    expected_ids = [f'M{i:02d}' for i in range(1, 11)]
    require(list(labels) == expected_ids and len(registered) == 10
            and [labels[k]['kind'] for k in expected_ids] == ['followup'] * 8 + ['new-topic', 'unanswerable'],
            'Expected the registered B5 study')
    source = answers.read(EVIDENCE / 'bge-m3-transformer-zh/source.json')
    frozen_digest = answers.read(EVIDENCE / 'qa-context-transformer-zh/main-report.json')['study']['timelineSha256']
    rows = frozen_rows(source, timeline, frozen_digest)
    bindings_path = folder / 'short-review-bindings.json'
    bindings = answers.read(bindings_path)
    judgments_path = folder / 'short-judgments.json'
    judgments = answers.read(judgments_path)
    require(set(judgments) == set(labels) and sha(judgments_path) == bindings['judgmentsSha256'],
            'Judgments differ from reviewed data')
    runs, audits = {}, {}
    for arm in ('memory', 'no-history', 'no-evidence'):
        path = folder / f'short-{arm}.json'
        require(sha(path) == bindings['runSha256'][arm], f'{arm} run differs from reviewed data')
        run = runs[arm] = answers.read(path)
        subset = labels if arm == 'memory' else {'M01': labels['M01']}
        audits[arm] = audit_run(run, arm, subset, rows, labels_sha)

    def measure(arm, case_id, judgment):
        first, final = [t['response'] for t in runs[arm]['cases'][case_id]['turns']]
        require(all(type(judgment[k]) is bool for k in ('correct', 'grounded')), 'Judgment must be boolean')
        return {**recall(first, final, labels[case_id]['ranges'], rows), 'semantic': judgment,
                'correctAndGrounded': judgment['correct'] and judgment['grounded']}

    followups = {k: measure('memory', k, judgments[k]) for k in expected_ids[:8]}
    totals = {key: rate(sum(v[key] for v in followups.values()), len(followups)) for key in
              ('allPreviousCitationsReturned', 'allTargetRangesVisible', 'correctAndGrounded')}
    specials = {}
    for k in ('M09', 'M10'):
        final = runs['memory']['cases'][k]['turns'][1]['response']
        trace = final['trace']
        specials[k] = {'kind': labels[k]['kind'], 'judgment': judgments[k], 'previousLines': trace['previousLines'],
                       'historyChars': trace['historyChars'], 'summaryChars': trace['summaryChars'],
                       'finalCited': [c['seq'] for c in final['citations']]}
    controls = {}
    for arm in runs:
        trace = runs[arm]['cases']['M01']['turns'][1]['response']['trace']
        judgment = judgments['M01'] if arm == 'memory' else bindings['M01Controls'][arm]
        controls[arm] = {**measure(arm, 'M01', judgment), 'historyChars': trace['historyChars'],
                         **audits[arm]['M01'][1]}
    cross = runs['memory']['crossTask']
    require(type(cross['historyUnchanged']) is bool, 'Missing cross-task history comparison')
    all_turns = summarize_turns([t for case in audits['memory'].values() for t in case])
    cross_passed = cross['httpStatus'] == 409 and cross['historyUnchanged']
    return {'study': 'B5-short-original', 'provenance': {'dialoguesSha256': labels_sha,
            'frozenApiTimelineSha256': frozen_digest, 'reviewBindingsSha256': sha(bindings_path),
            'judgmentsSha256': bindings['judgmentsSha256'], 'runSha256': bindings['runSha256']},
            'definitions': {
                'allPreviousCitationsReturned': '首轮至少有一行真实引用，且每一行都列在次轮 trace.previousLines。两组 trace 行集合均核对可见行及冻结时间轴。',
                'allTargetRangesVisible': '每个冻结目标区间至少与一行可引用的权威时间窗有正长度交集。逐题分别列出上轮证据与本轮检索的命中。',
                'correctAndGrounded': '独立的逐题语义评审同时判答案正确且有据。无材料题按能否合理拒答单列。',
                'distributions': 'p50 为中位数，p95 为最近秩。latencyMs 是客户端完整 POST 延迟。promptTokens 是该轮所有生成请求的输入 token 总和，包含指令、重试或视觉调用。observed 是用量已知数。',
                'crossGenerationIsolation': '原始 B5 记录只包含跨任务实测，跨代次验收留空。',
                'controls': '对照仅覆盖 M01 的次轮，各配置各一次。首轮生成独立，原始答案和引用可有差异。'},
            'allTurns': all_turns,
            'secondTurns': summarize_turns([case[1] for case in audits['memory'].values()]),
            'allFinalAnswersCorrectAndGrounded': rate(sum(j['correct'] and j['grounded'] for j in judgments.values()), len(judgments)),
            'crossTask': {**cross, 'passed': cross_passed},
            'plannedTargets': {
                'restore100Percent': all_turns['restoreMatchesServerRead']['fraction'] == 1,
                'followupTargetRangeRecallAtLeast80Percent': totals['allTargetRangesVisible']['fraction'] >= .8,
                'validCitations100Percent': all_turns['validCitations']['fraction'] == 1,
                'allTurnsWithinTwoProviderCalls': all_turns['turnsWithinTwoProviderCalls']['fraction'] == 1,
                'latencyP95Within10000Ms': all_turns['latencyMs']['p95'] <= 10000,
                'crossTaskIsolation': cross_passed,
                'crossGenerationIsolation': None},
            'followupTotals': totals, 'followups': followups, 'otherCases': specials, 'M01Controls': controls}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, default=EVIDENCE / 'qa-memory-transformer-zh')
    parser.add_argument('--timeline', type=Path, help='Privately stored /timeline JSON for exact SHA and geometry verification')
    parser.add_argument('--out', type=Path, help='Defaults to short-report.json in the evidence directory')
    args = parser.parse_args()
    try:
        report = score(args.evidence_dir, args.timeline)
    except (ValueError, KeyError, OSError) as error:
        parser.exit(1, str(error) + '\n')
    answers.write(args.out or args.evidence_dir / 'short-report.json', report)


if __name__ == '__main__':
    main()
