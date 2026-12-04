#!/usr/bin/env python3
"""Run the shared 30-question QA benchmark over A (one-shot RAG), B (Agent without frames)
and C (Agent with frames), and persist answers, traces and deterministic citation metrics.

Correctness and faithfulness are added by scripts/judge-qa-benchmark.py; this collector does
not call a judge model.
"""
import argparse
import json
import re
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

INLINE = re.compile(r"\[#([0-9]+)\]")


def http(url, payload=None, timeout=180):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {} if data is None else {"Content-Type": "application/json"}
    request = urllib.request.Request(url, data=data, headers=headers)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.load(response)


def overlap(start, end, gold):
    return start < gold[1] and gold[0] < end


def citation_metrics(response, rows, gt):
    citations = response.get("citations") or []
    if not gt:
        return {"precision": None, "recall": None, "citations": len(citations)}
    precision = None
    if citations:
        precision = sum(1 for c in citations if any(overlap(c["startSeconds"], c["endSeconds"], g) for g in gt)) / len(citations)
    covered = sum(1 for g in gt if any(overlap(c["startSeconds"], c["endSeconds"], g) for c in citations))
    return {"precision": precision, "recall": covered / len(gt), "citations": len(citations)}


def context_metrics(response, rows, gt):
    trace = response.get("trace") or {}
    seqs = trace.get("citableLines")
    if not isinstance(seqs, list):
        seqs = trace.get("lines")
    if not isinstance(seqs, list) or not gt:
        return {"precision": None, "recall": None, "rows": None}
    context = [rows[seq] for seq in seqs if seq in rows]
    if not context:
        return {"precision": None, "recall": None, "rows": 0}
    precision = sum(1 for row in context if any(overlap(row["startSeconds"], row["endSeconds"], g) for g in gt)) / len(context)
    covered = sum(1 for g in gt if any(overlap(row["startSeconds"], row["endSeconds"], g) for row in context))
    return {"precision": precision, "recall": covered / len(gt), "rows": len(context)}


def citation_check(response, rows):
    answer = response.get("answer")
    citations = response.get("citations")
    if not isinstance(answer, str) or not isinstance(citations, list):
        return {"ok": False, "error": "回答或引用缺失"}
    inline = {int(x) for x in INLINE.findall(answer)}
    seen = set()
    invalid = []
    for c in citations:
        seq = c.get("seq") if isinstance(c, dict) else None
        row = rows.get(seq)
        local = (row is not None and seq not in seen
                 and c.get("startSeconds") == row["startSeconds"]
                 and c.get("endSeconds") == row["endSeconds"]
                 and seq in inline)
        if not local:
            invalid.append(seq)
        seen.add(seq)
    missing = sorted(inline - seen)
    return {"ok": not invalid and not missing, "citations": len(citations),
            "invalidSeqs": invalid, "missingInlineSeqs": missing}


def tokens(response):
    if response.get("agent"):
        prompt = completion = 0
        seen_p = seen_c = False
        for step in response["agent"].get("steps", []):
            if step.get("promptTokens") is not None:
                prompt += step["promptTokens"]; seen_p = True
            if step.get("completionTokens") is not None:
                completion += step["completionTokens"]; seen_c = True
        return (prompt if seen_p else None, completion if seen_c else None)
    trace = response.get("trace") or {}
    return trace.get("promptTokens"), trace.get("completionTokens")


def run(url, path, payload, rows, gt):
    started = time.monotonic()
    try:
        response = http(url + path, payload)
        return {
            "latencyMs": round((time.monotonic() - started) * 1000),
            "response": response,
            "citationCheck": citation_check(response, rows),
            "citationMetrics": citation_metrics(response, rows, gt),
            "contextMetrics": context_metrics(response, rows, gt),
            "tokens": tokens(response),
        }
    except urllib.error.HTTPError as error:
        return {"httpStatus": error.code, "error": error.read().decode("utf-8", "replace")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--benchmark", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090", help="A/C app")
    parser.add_argument("--b-url", default="http://127.0.0.1:19091", help="B app with frames disabled")
    parser.add_argument("--ids", default="")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    questions = [json.loads(line) for line in args.benchmark.read_text(encoding="utf-8").splitlines() if line.strip()]
    wanted = {item.strip() for item in args.ids.split(",") if item.strip()}
    if wanted:
        questions = [q for q in questions if q["id"] in wanted]
    rows = {row["seq"]: row for row in http(f"{args.base_url.rstrip('/')}/api/parse-tasks/{args.task_id}/timeline")}
    records = []
    for q in questions:
        gt = q.get("gt_ranges") or []
        record = {key: q.get(key) for key in ("id", "q", "type", "group", "gt_ranges", "reference_answer", "evidence", "needs_visual")}
        common = q["q"]
        record["A"] = run(args.base_url.rstrip("/"), f"/api/parse-tasks/{args.task_id}/ask-single",
                          {"question": common}, rows, gt)
        for arm, url in (("B", args.b_url), ("C", args.base_url)):
            try:
                conversation = http(f"{url.rstrip('/')}/api/parse-tasks/{args.task_id}/conversations", {})
                record[arm] = run(url.rstrip("/"), f"/api/parse-tasks/{args.task_id}/ask",
                                  {"question": common, "conversationId": conversation["conversationId"]}, rows, gt)
                record[arm]["conversationId"] = conversation["conversationId"]
            except urllib.error.HTTPError as error:
                record[arm] = {"httpStatus": error.code, "error": error.read().decode("utf-8", "replace")}
        records.append(record)
        def meta(arm):
            item = record[arm]
            response = item.get("response") or {}
            trace = response.get("agent") or response.get("trace") or {}
            status = trace.get("status") if response.get("agent") else "ONE_SHOT"
            return f"{arm}:{status}:cite={item.get('citationCheck', {}).get('ok')}:lat={item.get('latencyMs')}"
        print(f"{q['id']} {meta('A')} {meta('B')} {meta('C')}", flush=True)
    output = {
        "taskId": args.task_id,
        "benchmark": str(args.benchmark),
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "questionCount": len(records),
        "records": records,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
