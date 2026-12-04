#!/usr/bin/env python3
"""Score both frozen 13-turn conversations and the separate M08 scope recheck, without calling a model."""
import argparse
import importlib.util
from pathlib import Path
import re

HERE = Path(__file__).resolve()
spec = importlib.util.spec_from_file_location('memory_score', HERE.with_name('score-memory.py'))
short = importlib.util.module_from_spec(spec)
spec.loader.exec_module(short)
read, write, require = short.answers.read, short.answers.write, short.require


def excerpt_matches(excerpt, original):
    cleaned = re.sub(r'\s+', ' ', re.sub(r'\[#?\d+\]', '', original)).strip()
    if excerpt.endswith('…'):
        prefix = excerpt[:-1]
        return bool(prefix) and len(prefix) < len(cleaned) and cleaned.startswith(prefix)
    return bool(excerpt) and excerpt == cleaned


def audit_summary(snapshot, case):
    turns = case['turns']
    through = snapshot['through']
    require(snapshot['taskId'] == case['taskId'] and snapshot['latestTurn'] == len(turns)
            and 0 <= through <= len(turns) - 2, 'Final snapshot is not bound to this archived conversation')
    summary = snapshot['summary']
    require((summary is None and through == 0) or (isinstance(summary, str) and summary.strip() and through > 0),
            'Inconsistent database summary and archive cursor')
    lines = []
    prior = 0
    for entry in (summary or '').splitlines():
        match = re.fullmatch(r'第([1-9]\d*)轮 问 (.+) 答 (.+)', entry)
        require(match is not None, 'Unrecognized summary excerpt')
        turn_no = int(match[1])
        require(prior < turn_no <= through, 'Summary turn outside archive cursor or duplicate')
        prior = turn_no
        turn = turns[turn_no - 1]
        require(turn['restored'] is True, 'Source turn lacks a matching server history read')
        lines.append({'sourceTurn': turn_no, 'questionMatchesArchivedText': excerpt_matches(match[2], turn['question']),
                      'answerMatchesArchivedText': excerpt_matches(match[3], turn['response']['answer'])})
    return {'latestTurn': len(turns), 'archivedThroughTurn': through, 'storedChars': len(summary or ''),
            'excerpts': lines, 'allExcerptsMatchArchivedTurns':
                all(line['questionMatchesArchivedText'] and line['answerMatchesArchivedText'] for line in lines)
                if lines else None}


def run_case(path, arm, label, case_sha, input_sha, rows):
    require(short.sha(path) == input_sha, f'{arm} run differs from the reviewed data')
    run = read(path)
    require(run['meta']['variant'] == arm and run['meta']['casesSha256'] == case_sha
            and set(run['cases']) == {label['id']}, f'{arm} question set or variant mismatch')
    case = run['cases'][label['id']]
    turns = case['turns']
    require(case['taskId'] == run['meta']['tasks'][label['id']] and case['variant'] == arm
            and case['freshStatus'] == 204 and [t['question'] for t in turns] == label['turns'], 'Wrong task or turns')
    audits = [short.evaluate_turn(turn, rows, case['taskId']) for turn in turns]
    responses = [t['response'] for t in turns]
    require(len({r['conversationId'] for r in responses}) == 1
            and len({r['messageId'] for r in responses}) == len(responses), 'Unstable conversation or duplicate message')
    return case, audits


def checkpoint_results(case, checks, judgments, rows):
    result = []
    for item in checks:
        n = item['turn']
        replies = [t['response'] for t in case['turns'][n - 2:n]]
        targets = short.recall(*replies, item['ranges'], rows)['targets']
        result.append({'turn': n, 'expect': item['expect'], 'targets': targets,
                       'summaryChars': replies[1]['trace']['summaryChars'],
                       'answer': replies[1]['answer'], 'citedSeqs': [c['seq'] for c in replies[1]['citations']],
                       'judgment': judgments[str(n)]})
    return result


def score(folder, timeline=None):
    labels_path, judge_path = folder / 'long-dialogue.json', folder / 'long-judgments.json'
    labels, judgments = read(labels_path), read(judge_path)
    require(len(labels) == 1 and labels[0]['id'] == 'long' and len(labels[0]['turns']) == 13
            and [q['turn'] for q in labels[0]['earlyChecks']] == [8, 13], 'Unexpected long study')
    label = labels[0]
    snapshots_path = folder / 'long-summary-checkpoints.json'
    snapshots = read(snapshots_path)
    require(len(snapshots) == len({s['taskId'] for s in snapshots}) == 2, 'Expected one final snapshot per arm')
    snapshot_by_task = {s['taskId']: s for s in snapshots}
    source = read(short.EVIDENCE / 'bge-m3-transformer-zh/source.json')
    timeline_sha = read(short.EVIDENCE / 'qa-context-transformer-zh/main-report.json')['study']['timelineSha256']
    rows = short.frozen_rows(source, timeline, timeline_sha)
    results = {}
    for arm in ('memory', 'no-summary'):
        case, audits = run_case(folder / f'long-{arm}.json', arm, label, short.sha(labels_path),
                                judgments['reviewedRunSha256'][arm], rows)
        snapshot = snapshot_by_task.pop(case['taskId'])
        turn_metrics = []
        for n, (t, audit) in enumerate(zip(case['turns'], audits), 1):
            tr = t['response']['trace']
            turn_metrics.append({'turn': n, 'contextChars': audit['contextChars'], 'promptTokens': audit['promptTokens'],
                                 'completionTokens': audit['completionTokens'], 'summaryChars': tr['summaryChars'],
                                 'historyChars': tr['historyChars'], 'latencyMs': audit['latencyMs']})
        aggregate = short.summarize_turns(audits)
        for key in ('promptTokens', 'completionTokens'):
            aggregate[key]['sum'] = sum(t[key] for t in audits) if all(t[key] is not None for t in audits) else None
        results[arm] = {'taskId': case['taskId'], 'aggregate': aggregate,
                        'summarySuppliedToTurns': [m['turn'] for m in turn_metrics if m['summaryChars'] > 0],
                        'turnMetrics': turn_metrics, 'finalSnapshot': audit_summary(snapshot, case),
                        'earlyChecks': checkpoint_results(case, label['earlyChecks'], judgments['earlyChecks'][arm], rows)}
    require(not snapshot_by_task, 'Unmatched task snapshot')
    short_labels_path = folder / 'dialogues.json'
    m08 = next(q for q in read(short_labels_path) if q['id'] == 'M08')
    recheck, audits = run_case(folder / 'scope-recheck.json', 'scope-recheck',
                              {**m08, 'turns': [m08['first'], m08['next']]}, short.sha(short_labels_path),
                              judgments['reviewedRunSha256']['scope-recheck'], rows)
    first, final = [t['response'] for t in recheck['turns']]
    repaired = {'taskId': recheck['taskId'], **short.recall(first, final, m08['ranges'], rows),
                'citedSeqs': [c['seq'] for c in final['citations']], 'judgment': judgments['M08Recheck'],
                'finalTurnAudit': audits[1]}
    original = short.score(folder, timeline)
    return {'study': 'C-original-long-and-independent-B5-M08-recheck',
            'provenance': {'questionsSha256': short.sha(labels_path), 'judgmentsSha256': short.sha(judge_path),
                           'runSha256': judgments['reviewedRunSha256'], 'finalSnapshotsSha256': short.sha(snapshots_path),
                           'apiTimelineSha256': timeline_sha, 'shortOriginalSha256': original['provenance']['runSha256']['memory']},
            'arms': results, 'M08': {'originalB5': original['followups']['M08'], 'separateRecheck': repaired},
            'interpretation': [
                '两组使用同一套冻结的 13 个问题，各运行一次。T8、T13 来自事先登记的早期事实检查。',
                '摘要证据只包括两个任务各自的最终数据库快照。逐行比对同一会话经 GET 恢复确认的原始问答，保留去引用、折叠空白及明确标记的截断。该核对衡量摘录是否忠实于原对话。',
                '摘要进入了哪些轮次依据每轮 trace.summaryChars。中间版本的摘要原文没有留存。',
                '上下文字符数取 trace.contextChars，输入和输出 token 取提供方每轮实际汇总用量。延迟取客户端完整 POST，p50 为中位数，p95 为最近秩。',
                '两组生成的早先答复与当前上下文可能不同。一次配对可以对照本次结果，无法据此估计普遍增益或长期增长趋势。M08 修复复测独立于原始 B5。']}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--evidence-dir', type=Path, default=short.EVIDENCE / 'qa-memory-transformer-zh')
    p.add_argument('--timeline', type=Path, help='Optional frozen API timeline for an independent full SHA check')
    p.add_argument('--out', type=Path)
    args = p.parse_args()
    try:
        report = score(args.evidence_dir, args.timeline)
    except (ValueError, KeyError, OSError) as e:
        p.exit(1, str(e) + '\n')
    write(args.out or args.evidence_dir / 'long-report.json', report)


if __name__ == '__main__':
    main()
