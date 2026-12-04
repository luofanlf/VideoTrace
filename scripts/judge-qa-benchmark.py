#!/usr/bin/env python3
"""Judge correctness and faithfulness for the shared 30-question A/B/C run.

The judge sees the reference answer/points, the candidate answer, and the cited row texts.
It is an auxiliary scorer: the report must also state the prompt, model and any spot-check.
"""
import argparse
import json
import os
import re
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

PROMPT = """你是严格的视频问答评测员。只输出一个 JSON 对象，不要输出解释。
[问题]
{q}

[题型]
{group}{visual}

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
2. faithful：0/1。候选答案中的事实是否能由上述引用原文（或参考要点）支持；没有引用且不是正确拒答记 0；正确拒答记 1；视觉题若候选答案与参考中的视觉细节一致，视为画面已支持，不因引用文本没有颜色而扣。
3. reason：一句话说明扣分原因；满分写“关键点齐全且引用支持”。

只输出：
{{"correct":0,"faithful":0,"reason":"..."}}
"""


def call(key, payload):
    body = json.dumps({
        "model": "deepseek-flash",
        "messages": [{"role": "user", "content": payload}],
        "temperature": 0,
        "response_format": {"type": "json_object"},
    }, ensure_ascii=False).encode("utf-8")
    request = urllib.request.Request("https://api.deepseek.com/chat/completions", data=body,
                                     headers={"Content-Type": "application/json", "Authorization": "Bearer " + key})
    with urllib.request.urlopen(request, timeout=120) as response:
        data = json.load(response)
    content = data["choices"][0]["message"]["content"]
    return json.loads(content)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument("--task-id", type=int, required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:19090")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    run = json.loads(args.run.read_text())
    rows = {row["seq"]: row for row in json.load(urllib.request.urlopen(
        f"{args.base_url.rstrip('/')}/api/parse-tasks/{args.task_id}/timeline"))}
    key = os.environ.get("DEEPSEEK_API_KEY")
    if not key:
        raise SystemExit("DEEPSEEK_API_KEY is not set")

    jobs = []
    for record in run["records"]:
        for arm in ("A", "B", "C"):
            item = record.get(arm) or {}
            response = item.get("response")
            if not response:
                continue
            citations = response.get("citations") or []
            cited = []
            for citation in citations:
                row = rows.get(citation.get("seq"))
                if row:
                    cited.append(f"[#{citation['seq']}] {row['text'][:400]}")
            prompt = PROMPT.format(
                q=record["q"],
                group=record.get("group") or record.get("type"),
                visual="（视觉题，参考答案涉及原帧内容）" if record.get("needs_visual") else "",
                reference=record.get("reference_answer", ""),
                points="\n".join("- " + point for point in record.get("evidence", [])) or "（无）",
                answer=response.get("answer", ""),
                cited="\n".join(cited) or "（无引用）",
            )
            jobs.append((record["id"], arm, prompt))

    results = {}
    errors = []
    def one(job):
        qid, arm, prompt = job
        try:
            parsed = call(key, prompt)
            correct = 1 if parsed.get("correct") in (1, True) else 0
            faithful = 1 if parsed.get("faithful") in (1, True) else 0
            return qid, arm, {"correct": correct, "faithful": faithful, "reason": str(parsed.get("reason", ""))[:500]}
        except Exception as error:
            return qid, arm, {"error": f"{type(error).__name__}: {error}"[:500]}

    with ThreadPoolExecutor(max_workers=4) as pool:
        futures = [pool.submit(one, job) for job in jobs]
        for i, future in enumerate(as_completed(futures), 1):
            qid, arm, result = future.result()
            results.setdefault(qid, {})[arm] = result
            if "error" in result:
                errors.append((qid, arm, result["error"]))
            print(f"{i}/{len(jobs)} {qid}-{arm} {result.get('correct')}/{result.get('faithful')}", flush=True)

    args.output.write_text(json.dumps({"run": str(args.run), "model": "deepseek-flash",
                                       "judgedAt": __import__("datetime").datetime.now(__import__("datetime").timezone.utc).isoformat(),
                                       "results": results, "errors": errors},
                                      ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {args.output}; errors={len(errors)}")


if __name__ == "__main__":
    main()
