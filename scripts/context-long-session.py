#!/usr/bin/env python3
"""Run a multi-turn conversation against one app and record per-turn context usage/compression."""
import argparse
import http.client
import json
import time
from pathlib import Path
from urllib.parse import urlparse


def request(url, method, payload=None):
    parsed = urlparse(url)
    body = None if payload is None else json.dumps(payload, ensure_ascii=False).encode()
    headers = {} if body is None else {"Content-Type": "application/json"}
    for attempt in range(3):
        connection = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=180)
        try:
            connection.request(method, parsed.path, body=body, headers=headers)
            response = connection.getresponse()
            data = response.read()
            if response.status in (502, 503, 504) and attempt < 2:
                time.sleep(1 + attempt)
                continue
            if response.status < 200 or response.status >= 300:
                raise RuntimeError(f"HTTP {response.status}: {data.decode('utf-8', 'replace')[:200]}")
            return json.loads(data) if data else {}
        finally:
            connection.close()
    raise RuntimeError("request retries exhausted")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--benchmark", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--turns", type=int, required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    questions = [json.loads(line) for line in args.benchmark.read_text(encoding="utf-8").splitlines() if line.strip()]
    if args.turns > len(questions):
        raise SystemExit(f"turns {args.turns} > questions {len(questions)}")
    base = args.base_url.rstrip("/")
    conversation = request(f"{base}/api/parse-tasks/{args.task_id}/conversations", "POST", {})
    conversation_id = conversation["conversationId"]
    turns = []
    for index, question in enumerate(questions[:args.turns], 1):
        started = time.monotonic()
        response = request(f"{base}/api/parse-tasks/{args.task_id}/ask", "POST",
                           {"question": question["q"], "conversationId": conversation_id})
        trace = response.get("trace") or {}
        manifest = trace.get("contextManifest") or {}
        turns.append({
            "turn": index, "id": question["id"], "group": question.get("group"),
            "level": manifest.get("level"), "chars": trace.get("contextChars"),
            "estimatedTokens": trace.get("contextTokens"),
            "utilization": manifest.get("utilization"),
            "promptTokens": trace.get("promptTokens"), "providerCalls": trace.get("providerCalls"),
            "citations": len(response.get("citations") or []),
            "latencyMs": round((time.monotonic() - started) * 1000),
        })
        print(args.label, index, turns[-1]["level"], turns[-1]["estimatedTokens"], turns[-1]["utilization"], flush=True)
    levels = {}
    for turn in turns:
        levels[turn["level"]] = levels.get(turn["level"], 0) + 1
    output = {"label": args.label, "turns": args.turns, "conversationId": conversation_id,
              "levels": levels, "summary": {
                  "maxEstimatedTokens": max((t["estimatedTokens"] or 0) for t in turns),
                  "avgEstimatedTokens": round(sum(t["estimatedTokens"] or 0 for t in turns) / len(turns), 1),
                  "lastEstimatedTokens": turns[-1]["estimatedTokens"],
                  "maxUtilization": max((t["utilization"] or 0) for t in turns),
                  "providerCalls": sum(t["providerCalls"] or 0 for t in turns),
              }, "turnsData": turns}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(output["summary"], ensure_ascii=False), levels)


if __name__ == "__main__":
    main()
