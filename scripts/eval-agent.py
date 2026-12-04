#!/usr/bin/env python3
"""Run the M1 bounded-ReAct comparison on one timeline task and one question set.

Each question gets a fresh conversation for /ask, then the same question is sent to the
debug-only one-shot endpoint. Citation validity is checked against the published timeline.
Correctness is left to the review sheet produced by the companion report; this script records
the answers, traces and citation checks without calling a second judge model.
"""
import argparse
import json
import re
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

DEFAULT_IDS = ("Q01", "Q02", "Q03", "Q05", "Q06", "Q07", "Q08", "Q09", "Q13", "Q14")
INLINE = re.compile(r"\[#([0-9]+)\]")


def read_labels(path, ids):
    labels = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    by_id = {item["id"]: item for item in labels}
    missing = [item for item in ids if item not in by_id]
    if missing:
        raise SystemExit(f"题号不存在：{', '.join(missing)}")
    return [by_id[item] for item in ids]


def http(url, payload=None, timeout=180):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {} if data is None else {"Content-Type": "application/json"}
    request = urllib.request.Request(url, data=data, headers=headers)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.load(response)


def citation_check(response, rows):
    answer = response.get("answer") if isinstance(response, dict) else None
    citations = response.get("citations") if isinstance(response, dict) else None
    if not isinstance(answer, str) or not isinstance(citations, list):
        return {"ok": False, "error": "回答或引用缺失"}
    inline = {int(item) for item in INLINE.findall(answer)}
    seen = set()
    invalid = []
    for citation in citations:
        seq = citation.get("seq") if isinstance(citation, dict) else None
        row = rows.get(seq)
        local = (row is not None and seq not in seen
                 and citation.get("startSeconds") == row["startSeconds"]
                 and citation.get("endSeconds") == row["endSeconds"]
                 and seq in inline)
        if not local:
            invalid.append(seq)
        seen.add(seq)
    missing = sorted(inline - seen)
    return {
        "ok": not invalid and not missing,
        "citations": len(citations),
        "inlineMarkers": len(inline),
        "invalidSeqs": invalid,
        "missingInlineSeqs": missing,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090")
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--questions", type=Path, required=True)
    parser.add_argument("--ids", default=",".join(DEFAULT_IDS))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    ids = tuple(item.strip() for item in args.ids.split(",") if item.strip())
    labels = read_labels(args.questions, ids)
    rows = {row["seq"]: row for row in http(f"{base}/api/parse-tasks/{args.task_id}/timeline")}

    records = []
    for label in labels:
        record = {
            "id": label["id"],
            "type": label["type"],
            "question": label["q"],
            "referenceAnswer": label["reference_answer"],
            "referenceEvidence": label["evidence"],
            "gtRanges": label["gt_ranges"],
        }
        conversation = http(f"{base}/api/parse-tasks/{args.task_id}/conversations", {})
        record["conversationId"] = conversation["conversationId"]
        started = time.monotonic()
        try:
            agent = http(f"{base}/api/parse-tasks/{args.task_id}/ask", {
                "question": label["q"], "conversationId": conversation["conversationId"],
            })
            record["agent"] = {
                "latencyMs": round((time.monotonic() - started) * 1000),
                "response": agent,
                "citationCheck": citation_check(agent, rows),
            }
        except urllib.error.HTTPError as error:
            record["agent"] = {"httpStatus": error.code, "error": error.read().decode("utf-8", "replace")}
        started = time.monotonic()
        try:
            single = http(f"{base}/api/parse-tasks/{args.task_id}/ask-single", {"question": label["q"]})
            record["oneShot"] = {
                "latencyMs": round((time.monotonic() - started) * 1000),
                "response": single,
                "citationCheck": citation_check(single, rows),
            }
        except urllib.error.HTTPError as error:
            record["oneShot"] = {"httpStatus": error.code, "error": error.read().decode("utf-8", "replace")}
        records.append(record)
        agent_meta = record["agent"]
        if "response" in agent_meta:
            trace = agent_meta["response"].get("agent") or {}
            print(f"{label['id']} agent={trace.get('status')} rounds={trace.get('iterations')} "
                  f"tools={trace.get('toolCalls')} citeOk={agent_meta['citationCheck']['ok']} "
                  f"oneShotCiteOk={record['oneShot'].get('citationCheck', {}).get('ok')}", flush=True)
        else:
            print(f"{label['id']} agent=ERROR {agent_meta}", flush=True)

    output = {
        "taskId": args.task_id,
        "baseUrl": base,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "questionIds": list(ids),
        "records": records,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main()
