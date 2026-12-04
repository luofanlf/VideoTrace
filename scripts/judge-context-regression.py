#!/usr/bin/env python3
"""Judge 60Q answers from the no-compression and compression arms with one fixed prompt."""
import argparse
import http.client
import json
import os
import subprocess
from urllib.parse import urlparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

PROMPT = """你是严格的视频问答评测员。只输出一个 JSON 对象，不要输出解释。
[问题]
{q}

[参考答案]
{reference}

[参考要点]
{points}

[候选答案]
{answer}

[候选引用原文]
{cited}

评分规则：
1. correct：0/1。参考答案的所有关键点是否齐全且正确；语义等价即可；多余但不矛盾的内容不扣；遗漏或错误关键点记 0。无答案题中，候选明确说材料不足/无法确定记 1；给出材料未提供的具体事实记 0。
2. faithful：0/1。候选答案中的事实是否能由上述引用原文（或参考要点）支持；没有引用且不是正确拒答记 0；正确拒答记 1。
3. reason：一句话说明扣分原因；满分写“关键点齐全且引用支持”。

只输出：
{{"correct":0,"faithful":0,"reason":"..."}}
"""


def judge(key, prompt):
    body = json.dumps({"model": "deepseek-flash", "messages": [{"role": "user", "content": prompt}],
                       "temperature": 0, "response_format": {"type": "json_object"}}, ensure_ascii=False)
    result = subprocess.run(
        ["curl", "-sS", "--max-time", "120", "https://api.deepseek.com/chat/completions",
         "-H", "Content-Type: application/json", "-H", "Authorization: Bearer " + key,
         "--data-binary", "@-"],
        input=body, text=True, capture_output=True, check=True)
    data = json.loads(result.stdout)
    parsed = json.loads(data["choices"][0]["message"]["content"])
    return {"correct": 1 if parsed.get("correct") in (1, True) else 0,
            "faithful": 1 if parsed.get("faithful") in (1, True) else 0,
            "reason": str(parsed.get("reason", ""))[:500]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--off", type=Path, required=True)
    parser.add_argument("--on", type=Path, required=True)
    parser.add_argument("--benchmark", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    key = os.environ.get("DEEPSEEK_API_KEY")
    if not key:
        raise SystemExit("DEEPSEEK_API_KEY is not set")
    questions = {json.loads(line)["id"]: json.loads(line)
                 for line in args.benchmark.read_text(encoding="utf-8").splitlines() if line.strip()}
    parsed = urlparse(args.base_url)
    connection = http.client.HTTPConnection(parsed.hostname, parsed.port, timeout=60)
    connection.request("GET", f"/api/parse-tasks/{args.task_id}/timeline")
    response = connection.getresponse()
    raw = response.read()
    connection.close()
    if response.status != 200:
        raise SystemExit(f"timeline HTTP {response.status}: {raw[:200]}")
    rows = {row["seq"]: row for row in json.loads(raw)}
    arms = {"off": json.loads(args.off.read_text()), "on": json.loads(args.on.read_text())}
    jobs = []
    for arm, run in arms.items():
        for record in run["records"]:
            q = questions[record["id"]]
            citations = record.get("citations") or []
            cited = []
            for citation in citations:
                row = rows.get(citation.get("seq"))
                if row:
                    cited.append(f"[#{citation['seq']}] {row['text'][:400]}")
            prompt = PROMPT.format(q=q["q"], reference=q.get("reference_answer", ""),
                                   points="\n".join("- " + point for point in q.get("evidence", [])) or "（无）",
                                   answer=record.get("answer", ""), cited="\n".join(cited) or "（无引用）")
            jobs.append((arm, record["id"], prompt))
    results = {"off": {}, "on": {}}
    errors = []

    def one(job):
        arm, qid, prompt = job
        try:
            return arm, qid, judge(key, prompt)
        except Exception as error:
            return arm, qid, {"error": f"{type(error).__name__}: {error}"[:500]}

    with ThreadPoolExecutor(max_workers=4) as pool:
        futures = [pool.submit(one, job) for job in jobs]
        for index, future in enumerate(as_completed(futures), 1):
            arm, qid, result = future.result()
            results[arm][qid] = result
            if "error" in result:
                errors.append((arm, qid, result["error"]))
            print(f"{index}/{len(jobs)} {arm}-{qid} {result.get('correct')}/{result.get('faithful')}", flush=True)
    output = {"off": args.off.name, "on": args.on.name, "model": "deepseek-flash",
              "results": results, "errors": errors}
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({arm: {
        "correct": sum(v.get("correct", 0) for v in values.values()),
        "faithful": sum(v.get("faithful", 0) for v in values.values()),
        "total": len(values)} for arm, values in results.items()}, ensure_ascii=False))


if __name__ == "__main__":
    main()
