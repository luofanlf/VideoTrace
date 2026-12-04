#!/usr/bin/env python3
"""Compare two official VideoTrace four-mode runs against the same frozen gold labels."""
import argparse
import hashlib
import json
from pathlib import Path

ROUTED = "HYBRID_ROUTED"
CONTROLS = ("BM25_ONLY", "DENSE_ONLY", "HYBRID_GLOBAL")
METRICS = ("recall@5", "recall@10", "mrr@10", "evidenceCoverage", "allEvidenceCovered")


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def route(run):
    named = {"GLOBAL_SUMMARY": "全片总结，检索全片", "CROSS_CHAPTER": "跨章综合，检索全片",
             "GLOBAL_BASELINE": "固定全片对照"}
    if run.get("route") in named:
        if run["outlineMiss"] or run["chapters"] or run["explicitTime"] is not None:
            raise ValueError("Explicit full-film route has incompatible chapter/time metadata")
        return named[run["route"]]
    if run["explicitTime"] is not None:
        return "时间直查"
    if run["outlineMiss"]:
        return "选章未命中回全片"
    if run["chapters"]:
        return "选章 " + "、".join(str(n + 1) for n in run["chapters"])
    return "主动全片"


def row_evidence(run, span):
    start, end = span
    def touches(row):
        if start == end:
            return row["startSeconds"] <= start < row["endSeconds"]
        return row["startSeconds"] < end and start < row["endSeconds"]

    rank = next((i for i, row in enumerate(run["ranked"], 1) if touches(row)), None)
    covering = sorted((r for r in run["context"] if touches(r)), key=lambda r: r["startSeconds"])
    cursor = start
    for row in covering:
        if row["startSeconds"] > cursor:
            break
        cursor = max(cursor, row["endSeconds"])
    return {"firstRank": rank, "covered": bool(covering) and cursor >= end,
            "contextSeq": [r["seq"] for r in covering]}


def changes(before, after):
    return [key for key in ("ranked", "context", "metrics", "chapters", "outlineMiss", "timeFallback",
                            "explicitTime", "bm25", "dense", "validMode") if before[key] != after[key]]


def rank_metrics(run, spans):
    rows = [row_evidence(run, s) for s in spans]
    first = min((r["firstRank"] for r in rows if r["firstRank"] is not None), default=None)
    result = {"mrr@10": 1/first if first and first <= 10 else 0,
              "evidenceCoverage": sum(r["covered"] for r in rows) / len(rows),
              "allEvidenceCovered": all(r["covered"] for r in rows)}
    for k in (5, 10):
        result[f"recall@{k}"] = sum(r["firstRank"] is not None and r["firstRank"] <= k for r in rows) / len(rows)
    if result != run["metrics"]:
        raise ValueError("Span-level recalculation disagrees with official evaluator")
    return result


def compare(old, new, labels):
    if old["counts"] != new["counts"] or new["counts"]["incomplete"]:
        raise ValueError("Incomplete or unpaired runs")
    if [q["id"] for q in old["questions"]] != [q["id"] for q in labels] or len(labels) != len(new["questions"]):
        raise ValueError("Mismatched question set")
    controls = {mode: [] for mode in CONTROLS}
    questions = []
    for previous, current, label in zip(old["questions"], new["questions"], labels):
        qid = label["id"]
        for key in ("id", "q", "type", "gt_ranges"):
            if previous[key] != current[key] or current[key] != label[key]:
                raise ValueError(f"{qid}: label changed: {key}")
        for mode in CONTROLS:
            delta = changes(previous["modes"][mode], current["modes"][mode])
            if delta:
                controls[mode].append({"id": qid, "fields": delta})
        before = previous["modes"][ROUTED]
        after = current["modes"][ROUTED]
        if current["category"] != previous["category"]:
            raise ValueError(f"{qid}: category changed")
        spans = label["gt_ranges"]
        if spans:
            for run in (before, after):
                rank_metrics(run, spans)
        evidence = [{"rangeSeconds": s, "before": row_evidence(before, s), "after": row_evidence(after, s)} for s in spans]
        fields = changes(before, after)
        if after.get("route") in ("GLOBAL_SUMMARY", "CROSS_CHAPTER"):
            fixed_global = current["modes"]["HYBRID_GLOBAL"]
            if changes(fixed_global, after):
                raise ValueError(f"{qid}: global production results differ from the fixed global control")
        lower = [k for k in METRICS if spans and after["metrics"][k] < before["metrics"][k]]
        higher = [k for k in METRICS if spans and after["metrics"][k] > before["metrics"][k]]
        questions.append({"id": qid, "category": current["category"], "route": [route(before), route(after)],
                          "newRouteCode": after.get("route"),
                          "changedFields": fields, "improvedMetrics": higher, "lowerMetrics": lower,
                          "evidence": evidence,
                          "metrics": [before["metrics"], after["metrics"]],
                          "contextRows": [len(before["context"]), len(after["context"])]})
    return {"counts": new["counts"], "fixedModeDifferences": controls, "pairedMeans": [old["pairedMeans"], new["pairedMeans"]],
            "explicitTimePassed": [old["explicitTimePassed"], new["explicitTimePassed"]],
            "unanswerableWithContext": [old["unanswerableWithContext"], new["unanswerableWithContext"]],
            "questions": questions}


def clock(t):
    return f"{int(t)//60:02d}:{int(t)%60:02d}"


def pair(values):
    s, t = values
    return s if s == t else f"{s} → {t}"


def display_ranks(r):
    return ", ".join(str(i) if i is not None and i <= 10 else "—" for i in r) or "不适用"


def fmt(value, mode):
    return f"{value:.3f}" if mode == "mrr@10" else f"{100*value:.2f}%"


def ids(rows):
    return "、".join(q["id"] for q in rows) or "无"


def render(diff, labels, probes):
    qlist = diff["questions"]
    ranked = [q for q in qlist if q["category"] == "ranked"]
    this = next(q for q in qlist if q["id"] == "Q14")
    evidence = this['evidence']
    labels_by_id = {q['id']: q for q in labels}
    metrics_old, metrics_new = diff['pairedMeans']
    counts = diff["counts"]
    n = len(ranked)
    texts = [
        "# 全片与跨章路由的配对复测",
        "",
        f"采用上轮冻结的 {len(qlist)} 道题与同一份字幕时间轴、章节和真实 BGE-M3 索引，重放全部四种模式。{n} 道可排名题共有 {sum(len(x['evidence']) for x in ranked)} 处必需证据，另外 {counts['explicit_time']} 道显式时间题和 {counts['unanswerable']} 道材料不足题单列。",
        "",
        "## 生产路由的变化",
        "",
        "| 指标 | 旧路由 | 新路由 |",
        "| --- | ---: | ---: |",
    ]
    for key, name in zip(METRICS, ("Recall@5", "Recall@10", "MRR@10", "最终区间覆盖", "最终找齐全部证据")):
        values = []
        for mode in (metrics_old, metrics_new):
            v = mode[ROUTED][key]
            values.append(f"{round(n*v)}/{n} 题" if key=="allEvidenceCovered" else fmt(v,key))
        texts.append(f"| {name} | {values[0]} | {values[1]} |")
    texts += ["", "前五、前十按每题找回的标注区间比例取平均。MRR 取前十中第一条命中结果的倒数排名。最终覆盖需要材料行完整覆盖证据区间，跨行可拼接。", "",
              "## Q14 的三段证据", "",
              f"Q14 要把训练样本、模型分工和编码器结构串起来。旧路由为“{this['route'][0]}”，新路由为“{this['route'][1]}”。下表给出证据第一次出现的名次和最终上下文的完整覆盖情况。",
              "", "| 原片区间 | 证据要点 | 旧 → 新名次 | 旧 → 新完整覆盖 |", "| --- | --- | ---: | --- |"]
    for i, e in enumerate(evidence):
        a, b = e['rangeSeconds']
        ranks = [display_ranks([e[r]['firstRank']]) for r in ('before','after')]
        cover = ['是' if e[r]['covered'] else '否' for r in ('before','after')]
        texts.append(f"| [{clock(a)}–{clock(b)}](https://www.youtube.com/watch?v=n9TlOhRjYoc&t={a}s) | {labels_by_id['Q14']['evidence'][i]} | {ranks[0]} → {ranks[1]} | {cover[0]} → {cover[1]} |")
    others = [q for q in qlist if q['id'] != 'Q14']
    old_new_raw = [q for q in others if 'ranked' in q['changedFields'] or 'context' in q['changedFields']]
    lowered = [q for q in others if q['lowerMetrics']]
    raised = [q for q in others if q['improvedMetrics']]
    texts += ["", "## 其余题目的变动", "",
              f"其余 {len(others)} 题中，{len(lowered)} 题出现评分下降，{len(raised)} 题出现评分提升。原始排名或最终材料改变的有 {len(old_new_raw)} 题。"]
    for q in lowered:
        texts.append(f"{q['id']} 下降的指标包括 " + "、".join(q["lowerMetrics"]) + "。")
    for q in old_new_raw:
        e = q["evidence"]
        r_old, r_new = [display_ranks([s[side]["firstRank"] for s in e]) for side in ("before","after")]
        text = f"{q['id']} 的路径从“{q['route'][0]}”到“{q['route'][1]}”，标注证据旧、新名次分别为 {r_old} 与 {r_new}。"
        texts.append(text)
    intentional = [q for q in qlist if q["newRouteCode"] in ("GLOBAL_SUMMARY", "CROSS_CHAPTER")]
    if intentional:
        texts += ["", f"{ids(intentional)} 主动走全片混合，逐行排名和最终材料与同轮固定全片混合对照完全一致。"]
    texts += ["", "### 逐题校验", "", "同一格内的多个名次依证据时间先后排列。短横线表示该证据未进前十。“材料”列给出完整覆盖的必需区间数，无答案题显示候选行数。", "",
              "| 题号 | 路由（旧 → 新） | 名次（旧 → 新） | 材料（旧 → 新） | 完整排名和上下文 |",
              "| --- | --- | --- | --- | --- |"]
    for q in qlist:
        e = q["evidence"]
        ranks = [display_ranks([s[side]["firstRank"] for s in e]) for side in ("before","after")]
        covered = [str(sum(s[side]["covered"] for s in e)) + '/' + str(len(e)) for side in ("before","after")] if e else [f'{n} 候选行' for n in q['contextRows']]
        which = [label for key,label in [('ranked','排名'),('context','材料')] if key in q['changedFields']]
        texts.append(f"| {q['id']} | {pair(q['route'])} | {pair(ranks)} | {pair(covered)} | {('、'.join(which)+'变化') if which else '相同'} |")
    same_controls = [m for m,x in diff['fixedModeDifferences'].items() if not x]
    texts += ["", "## 三组固定对照与特殊题", "",
              f"比较了全部 {len(qlist)} 道题在 BM25、全片向量、全片混合三组的实际排名、最终材料、通道状态、路由和评分。完全一致的模式有 {len(same_controls)}/3 组。"]
    for m, changes_ in diff['fixedModeDifferences'].items():
        if changes_:
            texts.append(f"{m} 的变动涉及 {ids(changes_)}。")
    before_time, after_time = diff["explicitTimePassed"]
    texts += ["", f"显式时间题在全部四种模式下通过的题数为 {before_time} → {after_time}。材料不足题有候选的题数在新生产路由为 {diff['unanswerableWithContext'][1][ROUTED]}/{counts['unanswerable']}。没有运行作答模型，无法据此评价拒答或答案质量。视觉题按原先核验的画面时间计分。", "",
              "这次是同一讲座、同一题单上的配对回归。Q14 来自发现旧路由限制的题单，题单里也没有单独考查“概括整段视频”的开放题。对未见问法的分流和对长视频要点的覆盖仍需另测。", "",
              "[冻结题单与参考答案](../questions.jsonl) · [上一轮原始排名](../results.json) · [本轮原始排名](results.json) · [逐证据变化](delta.json)", ""]
    if probes:
        examples = ["## 独立的意图分流检查", "",
                    "另用以下问法检查调试接口在默认生产路由下实际使用的检索范围。它们没有加入上表的 20 道评分题，也未用于判断全片总结的内容质量。", "",
                    "| 新问题 | 实际路径 | 启用通道 |", "| --- | --- | --- |"]
        for probe in probes:
            channels = "、".join(name for name, key in (("BM25", "bm25"), ("BGE-M3", "dense")) if probe[key])
            examples.append(f"| {probe['question']} | {route(probe)} | {channels} |")
        texts[-2:-2] = examples + [""]
    return "\n".join(texts)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--baseline", type=Path, required=True, help="Prior run folder containing frozen questions.jsonl and results.json")
    cli.add_argument("--current", type=Path, required=True)
    cli.add_argument("--probes", type=Path, help="Additional unscored route probe observations")
    cli.add_argument("--out-dir", type=Path, required=True)
    a = cli.parse_args()
    old_path, gold_path = a.baseline/'results.json', a.baseline/'questions.jsonl'
    labels = [json.loads(x) for x in gold_path.read_text().splitlines() if x]
    d = compare(load(old_path), load(a.current), labels)
    d["sha256"] = {"gold": digest(gold_path), "baseline": digest(old_path), "current": digest(a.current)}
    a.out_dir.mkdir(parents=True, exist_ok=True)
    (a.out_dir/'delta.json').write_text(json.dumps(d, ensure_ascii=False, indent=1)+'\n')
    (a.out_dir/'report.md').write_text(render(d, labels, load(a.probes) if a.probes else []))


if __name__ == "__main__":
    main()
