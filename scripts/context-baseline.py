#!/usr/bin/env python3
"""D0: observe context chars/estimated tokens for the shared benchmark without changing answers."""
import argparse
import json
import statistics
import time
import http.client
import urllib.error
from pathlib import Path
from urllib.parse import urlparse


def post_json(url, payload):
    parsed = urlparse(url)
    body = json.dumps(payload, ensure_ascii=False).encode()
    for attempt in range(3):
        connection = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=180)
        try:
            connection.request("POST", parsed.path, body=body, headers={"Content-Type": "application/json"})
            response = connection.getresponse()
            data = response.read()
            if response.status in (502, 503, 504) and attempt < 2:
                time.sleep(1 + attempt)
                continue
            if response.status < 200 or response.status >= 300:
                raise RuntimeError(f"HTTP {response.status}: {data.decode('utf-8', 'replace')[:200]}")
            return json.loads(data)
        finally:
            connection.close()
    raise RuntimeError("request retries exhausted")

def percentile(values, fraction):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int(fraction * (len(ordered) - 1)))]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--benchmark", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090")
    parser.add_argument("--budget", type=int, default=16000,
                        help="provisional input-token budget used only to report utilization")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    questions = [json.loads(line) for line in args.benchmark.read_text(encoding="utf-8").splitlines() if line.strip()]
    records = []
    for question in questions:
        started = time.monotonic()
        response = post_json(f"{args.base_url.rstrip('/')}/api/parse-tasks/{args.task_id}/ask-single",
                        {"question": question["q"]})
        trace = response.get("trace") or {}
        manifest = trace.get("contextManifest") or {}
        records.append({
            "id": question["id"], "split": question.get("split"), "group": question.get("group"),
            "chars": trace.get("contextChars"), "estimatedTokens": trace.get("contextTokens"),
            "level": manifest.get("level"), "contextUtilization": manifest.get("utilization"),
            "promptTokens": trace.get("promptTokens"), "completionTokens": trace.get("completionTokens"),
            "providerCalls": trace.get("providerCalls"), "framesFetched": trace.get("framesFetched"),
            "route": trace.get("route"),
            "answer": response.get("answer"), "citations": response.get("citations"),
            "answerChars": len(response.get("answer") or ""), "citationCount": len(response.get("citations") or []),
            "latencyMs": round((time.monotonic() - started) * 1000),
        })
        print(question["id"], records[-1]["chars"], records[-1]["estimatedTokens"], records[-1]["promptTokens"], flush=True)
    tokens = [r["estimatedTokens"] for r in records if r["estimatedTokens"] is not None]
    chars = [r["chars"] for r in records if r["chars"] is not None]
    prompt = [r["promptTokens"] for r in records if r["promptTokens"] is not None]
    single = [r for r in records if r.get("providerCalls") == 1 and not r.get("framesFetched")
              and r["estimatedTokens"] is not None and r["promptTokens"]]
    errors = [abs(r["estimatedTokens"] - r["promptTokens"]) / r["promptTokens"] for r in single]
    output = {
        "taskId": args.task_id, "benchmark": str(args.benchmark), "budget": args.budget, "questionCount": len(records),
        "summary": {
            "charsAvg": round(statistics.mean(chars), 1) if chars else None,
            "charsP95": percentile(chars, .95),
            "estimatedTokensAvg": round(statistics.mean(tokens), 1) if tokens else None,
            "estimatedTokensP95": percentile(tokens, .95),
            "estimatedTokensMax": max(tokens) if tokens else None,
            "promptTokensAvg": round(statistics.mean(prompt), 1) if prompt else None,
            "promptTokensP95": percentile(prompt, .95),
            "singleCallEstimatedVsActualAvgError": round(statistics.mean(errors), 4) if errors else None,
            "singleCallSamples": len(single),
            "utilizationAvg": round(statistics.mean(tokens) / args.budget, 4) if tokens else None,
            "utilizationP95": round(percentile(tokens, .95) / args.budget, 4) if tokens else None,
            "levels": {level: sum(1 for r in records if r.get("level") == level)
                       for level in sorted({r.get("level") for r in records if r.get("level")})},
        },
        "records": records,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(output["summary"], ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
