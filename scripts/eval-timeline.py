#!/usr/bin/env python3
"""Compare four retrieval modes on one published timeline using human-labeled timestamps."""
import argparse
import json
import math
import statistics
import sys
import urllib.error
import urllib.request
from pathlib import Path

MODES = {
    "BM25_ONLY": (True, False),
    "DENSE_ONLY": (False, True),
    "HYBRID_GLOBAL": (True, True),
    "HYBRID_ROUTED": (True, True),
}


def numeric(value):
    return type(value) in (float, int) and math.isfinite(value)


def load_questions(path):
    labels = []
    used = set()
    for line_no, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            label = json.loads(line)
            identity = str(label.get("id", line_no))
            spans = label["gt_ranges"]
            if not isinstance(label["q"], str) or not 0 < len(label["q"].strip()) <= 500:
                raise ValueError("问题为空或过长")
            if not isinstance(label["type"], str) or not label["type"].strip():
                raise ValueError("问题类型无效")
            if not isinstance(spans, list) or any(
                    not isinstance(s, list) or len(s) != 2 or not all(map(numeric, s))
                    or not 0 <= s[0] <= s[1] for s in spans):
                raise ValueError("gt_ranges 应为非负秒数区间列表")
            if identity in used:
                raise ValueError("问题 id 重复")
        except (TypeError, ValueError, KeyError, AttributeError) as error:
            raise ValueError(f"{path}:{line_no} 标注格式无效 ({error})") from error
        used.add(identity)
        labels.append(dict(id=identity, q=label["q"].strip(), type=label["type"], gt_ranges=spans))
    if not labels:
        raise ValueError("需要至少一条人工标注")
    return labels


def fetch(base_url, task_id, question, mode):
    endpoint = f"{base_url.rstrip('/')}/api/parse-tasks/{task_id}/retrieve"
    payload = json.dumps({"question": question, "mode": mode}).encode()
    request = urllib.request.Request(endpoint, data=payload, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def touches(row, span):
    a, b = span
    if a == b:
        return row["startSeconds"] <= a < row["endSeconds"]
    return row["startSeconds"] < b and row["endSeconds"] > a


def span_covered(rows, span):
    start, end = span
    if start == end:
        return any(touches(row, span) for row in rows)
    covered_until = start
    for row in sorted(rows, key=lambda r: r["startSeconds"]):
        if row["startSeconds"] > covered_until:
            break
        covered_until = max(covered_until, row["endSeconds"])
        if covered_until >= end:
            return True
    return False


def score(ranked, context, spans):
    first = next((i for i, row in enumerate(ranked[:10], 1) if any(touches(row, s) for s in spans)), None)
    metrics = {"mrr@10": 1 / first if first else 0.0}
    for k in (5, 10):
        metrics[f"recall@{k}"] = statistics.mean(any(touches(r, s) for r in ranked[:k]) for s in spans)
    supported = [span_covered(context, s) for s in spans]
    return {**metrics, "evidenceCoverage": statistics.mean(supported), "allEvidenceCovered": all(supported)}


def row_refs(rows):
    result = []
    seen = set()
    for row in rows:
        seq, start, end = row["seq"], row["startSeconds"], row["endSeconds"]
        if (type(seq) is not int or seq in seen or not numeric(start) or not numeric(end)
                or not 0 <= start < end):
            raise ValueError("返回了无效或重复的时间轴行")
        result.append({"seq": seq, "startSeconds": start, "endSeconds": end})
        seen.add(seq)
    return result


def evaluate_one(label, mode, raw):
    ranked = row_refs(raw["ranked"])
    context = row_refs(raw["rows"])
    bm25, dense, explicit = raw["bm25"], raw["dense"], raw["explicitTime"]
    if type(bm25) is not bool or type(dense) is not bool or (explicit is not None and not numeric(explicit)):
        raise ValueError("检索通道信息无效")
    valid = (not dense and not bm25) if explicit is not None else (bm25, dense) == MODES[mode]
    return {
        "validMode": valid, "route": raw.get("route"), "bm25": bm25, "dense": dense, "explicitTime": explicit,
        "outlineMiss": raw["outlineMiss"], "timeFallback": raw["timeFallback"], "chapters": raw["chapters"],
        "ranked": ranked, "context": context,
        "metrics": score(ranked, context, label["gt_ranges"]) if label["gt_ranges"] and valid else None,
    }


def evaluate(labels, query):
    details = []
    paired = {m: [] for m in MODES}
    time_checks = []
    unavailable = 0
    for label in labels:
        executions = {}
        for mode in MODES:
            try:
                executions[mode] = evaluate_one(label, mode, query(label["q"], mode))
            except (OSError, TimeoutError, ValueError, KeyError, TypeError) as error:
                executions[mode] = {"validMode": False, "error": str(error)}
        values = list(executions.values())
        comparable = all(r["validMode"] for r in values)
        actual_times = [r.get("explicitTime") for r in values]
        expected_explicit = label["type"].lower() in {"time", "explicit_time", "time_lookup", "时间定位"}
        explicit = expected_explicit or any(t is not None for t in actual_times)
        if explicit:
            comparable = comparable and None not in actual_times and len(set(actual_times)) == 1
        if not comparable:
            unavailable += 1
        if not label["gt_ranges"]:
            category = "unanswerable"
        elif explicit:
            category = "explicit_time"
            time_checks.append(comparable and all(r["metrics"]["allEvidenceCovered"] for r in values))
        else:
            category = "ranked"
            if comparable:
                for mode in MODES:
                    paired[mode].append(executions[mode]["metrics"])
        details.append({**label, "category": category, "complete": comparable, "modes": executions})
    counts = {category: sum(d["category"] == category for d in details)
              for category in ("ranked", "explicit_time", "unanswerable")}
    means = {mode: {k: statistics.mean(x[k] for x in rows) for k in rows[0]} if rows else None
             for mode, rows in paired.items()}
    return {
        "counts": {**counts, "pairedRanked": len(paired["BM25_ONLY"]), "incomplete": unavailable},
        "pairedMeans": means,
        "explicitTimePassed": sum(time_checks),
        "unanswerableWithContext": {
            mode: sum(bool(d["modes"][mode].get("context")) for d in details
                      if d["category"] == "unanswerable" and d["complete"])
            for mode in MODES
        },
        "questions": details,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--questions", type=Path, required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--source-label", default="未声明模型/替身")
    args = parser.parse_args()
    if args.task_id < 1:
        parser.error("task-id 必须为正整数")
    try:
        labels = load_questions(args.questions)
        result = evaluate(labels, lambda q, mode: fetch(args.base_url, args.task_id, q, mode))
        result.update(taskId=args.task_id, sourceLabel=args.source_label)
        report = json.dumps(result, indent=2, ensure_ascii=False, allow_nan=False) + "\n"
        if args.output:
            args.output.write_text(report, encoding="utf-8")
            print(json.dumps({k: v for k, v in result.items() if k != "questions"}, ensure_ascii=False))
        else:
            print(report, end="")
        return 2 if result["counts"]["incomplete"] else 0
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
