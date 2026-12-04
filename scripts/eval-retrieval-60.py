#!/usr/bin/env python3
"""Retrieval-only ranking metrics on the shared 60-question benchmark via /retrieve."""
import argparse
import json
import math
import statistics
import urllib.request
from pathlib import Path

MODES = ("HYBRID_ROUTED", "HYBRID_GLOBAL", "BM25_ONLY", "DENSE_ONLY")


def fetch(base, task_id, question, mode):
    request = urllib.request.Request(
        f"{base.rstrip('/')}/api/parse-tasks/{task_id}/retrieve",
        data=json.dumps({"question": question, "mode": mode}).encode(),
        headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=120) as response:
        return json.load(response)


def touches(row, span):
    a, b = span
    if a == b:
        return row["startSeconds"] <= a < row["endSeconds"]
    return row["startSeconds"] < b and row["endSeconds"] > a


def covered(rows, span):
    start, end = span
    if start == end:
        return any(touches(row, span) for row in rows)
    until = start
    for row in sorted(rows, key=lambda x: x["startSeconds"]):
        if row["startSeconds"] > until:
            break
        until = max(until, row["endSeconds"])
        if until >= end:
            return True
    return False


def balls(ranked, spans):
    """Per-question ranking and context metrics."""
    k_metrics = {}
    for k in (5, 10):
        top = ranked[:k]
        relevant = [row for row in top if any(touches(row, span) for span in spans)]
        k_metrics[f"precision@{k}"] = len(relevant) / k if k else 0.0
        k_metrics[f"recall@{k}"] = statistics.mean(any(touches(row, span) for row in top) for span in spans)
    first = next((i for i, row in enumerate(ranked[:10], 1) if any(touches(row, span) for span in spans)), None)
    k_metrics["mrr@10"] = 1 / first if first else 0.0
    gains = [1 if any(touches(row, span) for span in spans) else 0 for row in ranked[:10]]
    dcg = sum(gain / math.log2(i + 2) for i, gain in enumerate(gains))
    ideal = sum(1 / math.log2(i + 2) for i in range(min(len(spans), 10)))
    k_metrics["ndcg@10"] = dcg / ideal if ideal else 0.0
    return k_metrics


def context_metrics(rows, spans):
    if not rows:
        return {"contextPrecision": 0.0, "contextRecall": 0.0, "contextRows": 0, "allEvidenceCovered": False}
    relevant = [row for row in rows if any(touches(row, span) for span in spans)]
    supported = [covered(rows, span) for span in spans]
    return {"contextPrecision": len(relevant) / len(rows),
            "contextRecall": statistics.mean(supported),
            "contextRows": len(rows),
            "allEvidenceCovered": all(supported)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--benchmark", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    questions = [json.loads(line) for line in args.benchmark.read_text().splitlines() if line.strip()]
    # Ranking metrics need gold spans and are not duplicated for explicit-time bypasses.
    rankable = [q for q in questions if q.get("gt_ranges") and q.get("type") != "explicit_time" and q.get("group") != "unanswerable"]
    output = {"taskId": args.task_id, "benchmark": str(args.benchmark), "questionCount": len(questions),
              "rankableCount": len(rankable), "modes": {}, "questions": []}
    for q in rankable:
        item = {"id": q["id"], "split": q.get("split"), "group": q.get("group"), "type": q.get("type"),
                "gtRanges": q["gt_ranges"], "modes": {}}
        for mode in MODES:
            raw = fetch(args.base_url, args.task_id, q["q"], mode)
            ranked = [{"seq": r["seq"], "startSeconds": r["startSeconds"], "endSeconds": r["endSeconds"]} for r in raw["ranked"]]
            context = [{"seq": r["seq"], "startSeconds": r["startSeconds"], "endSeconds": r["endSeconds"]} for r in raw["rows"]]
            item["modes"][mode] = {
                "route": raw.get("route"), "chapters": raw.get("chapters"), "bm25": raw.get("bm25"),
                "dense": raw.get("dense"), "ranked": ranked, "context": context,
                "metrics": {**balls(ranked, q["gt_ranges"]), **context_metrics(context, q["gt_ranges"])},
            }
        output["questions"].append(item)
        print(q["id"], " ".join(f"{m}:R10={item['modes'][m]['metrics']['recall@10']:.2f}" for m in MODES), flush=True)

    for mode in MODES:
        items = [q["modes"][mode]["metrics"] for q in output["questions"]]
        summary = {key: round(statistics.mean(item[key] for item in items), 4) for key in items[0]}
        summary["allEvidenceCoveredRate"] = round(statistics.mean(
            1 if q["modes"][mode]["metrics"]["allEvidenceCovered"] else 0
            for q in output["questions"]), 4)
        summary["n"] = len(items)
        summary["averageContextRows"] = round(statistics.mean(
            q["modes"][mode]["metrics"]["contextRows"] for q in output["questions"]), 2)
        output["modes"][mode] = summary
        for split in ("dev", "holdout"):
            subset = [q["modes"][mode]["metrics"] for q in output["questions"] if q["split"] == split]
            output["modes"][mode][split] = {
                "n": len(subset),
                **{key: round(statistics.mean(item[key] for item in subset), 4)
                   for key in ("precision@5", "precision@10", "recall@5", "recall@10", "mrr@10", "ndcg@10",
                               "contextPrecision", "contextRecall")},
            }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"rankableCount": len(rankable), "modes": output["modes"]}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
