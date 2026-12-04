#!/usr/bin/env python3
"""Collect single-turn answers, create blinded review sheets, and compare paired runs."""
import argparse
import hashlib
import json
import math
import os
import random
import re
import statistics
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

VARIANTS = ("rows-only", "rows-outline")
# Canonical JSON SHA-256 of the two pre-registered question sets.
MAIN_QUESTIONS = "10a228124bb7c5cdf428aaeb319cd2f52eef1c7e8ddba98bb21bf4d8b5283f10"
FULL_VIDEO_PROBE = "485156dcfeece7f31a3f0452b6ec0f14c544d1678297cc69fb7339c5ca6b7daa"
SCOPE_ROUTES = {"Q13": "CROSS_CHAPTER", "Q14": "CROSS_CHAPTER", "S01": "GLOBAL_SUMMARY"}
SCOPE_RULE = ("Q13、Q14、S01 的配对判定要求加入大纲后至少一题新答出一个有直接引文支撑的预设要点，"
              "或由错变对且全部要点有直接支撑。改善题的引用必须全部有效。三题都应保留此前正确的要点和整题正确性。"
              "单列每题获支撑的引用数与引用总数。仅数量、分母或比例变化不计改善。")
INLINE = re.compile(r"\[#([0-9]+)\]")
QUESTION_PATH = Path(__file__).resolve().parents[1] / "docs/evidence/bge-m3-transformer-zh/questions.jsonl"


def digest(value):
    canonical = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(canonical.encode()).hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, value):
    path.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, encoding="utf-8", delete=False) as out:
        json.dump(value, out, ensure_ascii=False, indent=2, allow_nan=False)
        out.write("\n")
    os.replace(out.name, path)


def labels_at(path):
    labels = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    ids = [q["id"] for q in labels]
    if len(ids) != len(set(ids)) or not ids:
        raise ValueError("题号重复或题集为空")
    for q in labels:
        if not q["q"].strip() or not isinstance(q["evidence"], list) or not q["reference_answer"].strip():
            raise ValueError(f"{q['id']} 标注不完整")
    return labels


def http(url, payload=None, timeout=120):
    data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode()
    req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as reply:
        return json.load(reply)


def valid_count(value):
    return type(value) is int and value >= 0


def source_rows(rows):
    result = {}
    for row in rows:
        seq = row["seq"]
        if (not valid_count(seq) or seq in result or not isinstance(row["text"], str)
                or not all(type(row[k]) in (int, float) and math.isfinite(row[k]) for k in ("startSeconds", "endSeconds"))
                or not 0 <= row["startSeconds"] < row["endSeconds"]):
            raise ValueError("时间轴数据异常")
        result[seq] = row
    return result


def check_answer(response, rows, task_id, require_citable=False):
    answer, citations, trace = response["answer"], response["citations"], response["trace"]
    if not isinstance(answer, str) or not answer.strip() or not isinstance(citations, list) or not isinstance(trace, dict):
        raise ValueError("回答或 trace 缺失；请在评测实例开启 VT_QA_DEBUG")
    visible = trace["lines"]
    if not isinstance(visible, list) or any(not valid_count(s) or s not in rows for s in visible) or len(set(visible)) != len(visible):
        raise ValueError("trace.lines 与已发布时间轴不符")
    if require_citable and "citableLines" not in trace:
        raise ValueError("单轮调试端点缺少 trace.citableLines")
    permitted = trace.get("citableLines", visible)
    if (not isinstance(permitted, list) or any(not valid_count(s) or s not in visible for s in permitted)
            or len(set(permitted)) != len(permitted)):
        raise ValueError("trace.citableLines 必须是展示行号的无重复子集")
    for key in ("contextChars", "outlineChars", "evidenceRows", "providerCalls"):
        if not valid_count(trace[key]):
            raise ValueError(f"trace.{key} 无效")
    inline = {int(x) for x in INLINE.findall(answer)}
    ids = set()
    bad = 0
    for citation in citations:
        seq = citation["seq"]
        if not valid_count(seq):
            raise ValueError("引用序号无效")
        row = rows.get(seq)
        valid = row is not None and seq in permitted and seq in inline and seq not in ids
        if row:
            valid &= all(type(citation[k]) in (int, float) and citation[k] == row[k] for k in ("startSeconds", "endSeconds"))
            frames = {f"/api/parse-tasks/{task_id}/frames/{s['frameIndex']}" for s in row.get("src", [])
                      if s.get("frameIndex") is not None}
            valid &= citation.get("frameUrl") is None or citation["frameUrl"] in frames
        if not valid:
            bad += 1
        ids.add(seq)
    missing = inline - ids
    return {"checked": len(citations) + len(missing), "invalid": bad + len(missing)}


def verify_frozen(rows_path, snapshot, outline):
    if rows_path is None:
        return False
    manifest = read(QUESTION_PATH.parent / "source.json")
    if hashlib.sha256(rows_path.read_bytes()).hexdigest() != manifest["rowHashSha256"]:
        raise ValueError("传入的冻结字幕行 SHA-256 不匹配")
    expected = read(rows_path)
    fields = ("seq", "startSeconds", "endSeconds", "text")
    def project(items, keys):
        return [tuple(item[k] for k in keys) for item in items]
    if project(snapshot, fields) != project(expected, fields):
        raise ValueError("在线时间轴文本、行号或时间与冻结输入不一致")
    chapters_path = QUESTION_PATH.parent / "chapters.json"
    if hashlib.sha256(chapters_path.read_bytes()).hexdigest() != manifest["chapterHashSha256"]:
        raise ValueError("冻结大纲 SHA-256 不匹配")
    keys = ("index", "startSeconds", "endSeconds", "title", "summary", "keywords")
    if project(outline, keys) != project(read(chapters_path), keys):
        raise ValueError("在线大纲与冻结三章不一致")
    return True


# These /ask responses establish that this request reached a gateway or rate limit.
# An unconfigured provider or unavailable retrieval can return 503 for every question.
QUESTION_HTTP_ERRORS = {408, 429, 502, 504}


def error_kind(http_status):
    return "question-unavailable" if http_status in QUESTION_HTTP_ERRORS else "environment-error"


def attempts_for(record):
    if "attempts" in record:
        return record["attempts"]
    # Older checkpoints have the error message and elapsed time, but no wall-clock timestamps.
    legacy = {"startedAt": None, "finishedAt": None, "latencyMs": record["latencyMs"],
              "outcome": "answered", "legacy": True}
    if "error" in record:
        match = re.match(r"HTTP Error ([0-9]{3})\b", record["error"])
        status = int(match[1]) if match else None
        legacy.update(outcome=error_kind(status), httpStatus=status, error=record["error"])
    return [legacy]


def availability(records, planned):
    histories = [attempts_for(record) for record in records.values()]
    outcomes = [attempt["outcome"] for history in histories for attempt in history]
    answered = sum("error" not in record for record in records.values())
    return {"plannedQuestions": planned, "attemptedQuestions": len(records), "answered": answered,
            "unattempted": planned - len(records), "unresolved": len(records) - answered,
            "firstAttemptAnswered": sum(history[0]["outcome"] == "answered" for history in histories),
            "answeredAfterRetry": sum(len(history) > 1 and history[-1]["outcome"] == "answered" for history in histories),
            "askAttempts": len(outcomes), "questionUnavailableAttempts": outcomes.count("question-unavailable"),
            "environmentErrorAttempts": outcomes.count("environment-error"),
            "totalAttemptLatencyMs": sum(attempt["latencyMs"] for history in histories for attempt in history)}


def collect(args):
    labels = labels_at(args.questions)
    base = args.base_url.rstrip("/") + f"/api/parse-tasks/{args.task_id}"
    endpoint = "/ask" if args.legacy_single_endpoint else "/ask-single"
    rows = source_rows(http(base + "/timeline"))
    headings = http(base + "/chapters")
    outline = [http(base + f"/chapters/{h['index']}") for h in headings]
    snapshot = list(rows.values())
    if args.timeline_out:
        write(args.timeline_out, snapshot)
    if args.legacy_single_endpoint:
        try:
            http(base + "/conversation")
        except urllib.error.HTTPError as exc:
            if exc.code != 404:
                raise
        except json.JSONDecodeError:
            # An empty 204 is the new server's valid response before the first turn.
            raise ValueError("--legacy-single-endpoint 仅适用于没有会话 API 的旧版服务") from None
        else:
            raise ValueError("--legacy-single-endpoint 仅适用于没有会话 API 的旧版服务")
    meta = dict(variant=args.variant, model=args.model, modelKind=args.model_kind, taskId=args.task_id,
                generation=http(base)["generation"], frozenCorpus=verify_frozen(args.frozen_rows, snapshot, outline),
                timelineSha256=digest(snapshot), chaptersSha256=digest(outline),
                questionsSha256=digest(labels), singleTurnEndpoint=endpoint)
    if args.out.exists():
        run = read(args.out)
        if {"singleTurnEndpoint": "/ask", **run["meta"]} != meta:
            raise ValueError("已有采集记录属于另一配置，请更换输出路径")
    else:
        run = {"meta": meta, "startedAt": datetime.now(timezone.utc).isoformat(), "records": {}}
    for question in labels:
        qid = question["id"]
        old = run["records"].get(qid)
        history = attempts_for(old) if old is not None else []
        if old is not None:
            if "error" not in old:
                continue
            if not args.retry_errors:
                if args.continue_on_error and history[-1]["outcome"] == "question-unavailable":
                    continue
                print(f"{qid} 已有错误，请排查后使用 --retry-errors")
                return 2
        start = time.monotonic()
        attempt = {"startedAt": datetime.now(timezone.utc).isoformat()}
        try:
            response = http(base + endpoint, {"question": question["q"]}, args.timeout)
            checks = check_answer(response, rows, args.task_id, require_citable=not args.legacy_single_endpoint)
            if "conversationId" in response or any(response["trace"].get(k, 0) for k in ("historyChars", "previousRows", "summaryChars")):
                raise ValueError("单轮评测收到带会话记忆的响应")
            item = {"response": response, "citations": checks}
            attempt["outcome"] = "answered"
        except (ValueError, KeyError, TypeError, OSError) as exc:
            status = exc.code if isinstance(exc, urllib.error.HTTPError) else None
            attempt.update(outcome=error_kind(status), httpStatus=status, error=str(exc))
            item = {"error": str(exc)}
        attempt["latencyMs"] = round((time.monotonic() - start) * 1000)
        attempt["finishedAt"] = datetime.now(timezone.utc).isoformat()
        item.update(latencyMs=attempt["latencyMs"], attempts=[*history, attempt])
        run["records"][qid] = item
        run["availability"] = availability(run["records"], len(labels))
        write(args.out, run)
        print(qid, item.get("error", "OK"), flush=True)
        if "error" in item and (not args.continue_on_error or attempt["outcome"] == "environment-error"):
            return 2
        if args.interval > 0:
            time.sleep(args.interval)
    return 2 if any("error" in r for r in run["records"].values()) else 0


def paired_runs(paths, labels):
    pairs = {}
    ids = {q["id"] for q in labels}
    for path in paths:
        run = read(path)
        variant = run["meta"]["variant"]
        if variant in pairs or variant not in VARIANTS or run["meta"]["questionsSha256"] != digest(labels):
            raise ValueError("运行版本或题集指纹不匹配")
        if set(run["records"]) != ids or any("error" in v for v in run["records"].values()):
            raise ValueError(f"{variant} 有题目未成功完成；可使用 collect --retry-errors 续跑")
        pairs[variant] = run
    if set(pairs) != set(VARIANTS):
        raise ValueError("需要 rows-only 和 rows-outline 两份完整采集")
    a, b = [pairs[v]["meta"] for v in VARIANTS]
    if a.get("singleTurnEndpoint", "/ask") != b.get("singleTurnEndpoint", "/ask"):
        raise ValueError("两组单轮采集端点不一致，不能配对")
    if any(a[k] != b[k] for k in ("model", "modelKind", "frozenCorpus", "timelineSha256", "chaptersSha256")):
        raise ValueError("两组模型、时间轴或章节不同，不能配对")
    for qid in ids:
        ta, tb = [pairs[v]["records"][qid]["response"]["trace"] for v in VARIANTS]
        if ta["outlineChars"] != 0 or ta["route"] != tb["route"] or ta["lines"] != tb["lines"]:
            raise ValueError(f"{qid} 的对照组大纲、检索路由或可见证据与配对设计不符")
    return pairs


def bound_rows(path, pairs):
    snapshot = read(path)
    if digest(snapshot) != pairs[VARIANTS[0]]["meta"]["timelineSha256"]:
        raise ValueError("评审证据与采集时的时间轴不符")
    return source_rows(snapshot)


def blind_case(rid, question, response, rows):
    evidence = {str(c["seq"]): rows.get(c["seq"], {}).get("text") for c in response["citations"]}
    points = [{"expected": p, "met": None} for p in question["evidence"]]
    if question["id"] in SCOPE_ROUTES:
        for point in points:
            point["supportedBy"] = None
    return dict(id=rid, question=question["q"], expected=question["reference_answer"], answer=response["answer"],
                citations=response["citations"], citedText=evidence, points=points,
                correct=None, refused=None, support={seq: None for seq in evidence}, reason="")


def review(args):
    if args.out.exists() or args.key.exists() or args.key.resolve() == args.out.resolve():
        raise ValueError("请为新盲评选择两个独立的新路径，以保留已有评审")
    labels = labels_at(args.questions)
    pairs = paired_runs(args.runs, labels)
    rows = bound_rows(args.timeline, pairs)
    jobs = [(v, q) for v in VARIANTS for q in labels]
    random.SystemRandom().shuffle(jobs)
    tasks, mapping = [], {}
    for index, (v, q) in enumerate(jobs, 1):
        item = pairs[v]["records"][q["id"]]["response"]
        rid = f"A{index:03}"
        mapping[rid] = [v, q["id"]]
        tasks.append(blind_case(rid, q, item, rows))
    write(args.key, {"runHashes": {v: digest(r) for v, r in pairs.items()}, "mapping": mapping,
                     "caseHashes": {t["id"]: digest(review_content(t)) for t in tasks}})
    write(args.out, {"reviewer": "", "instructions": (
        "按冻结参考要点、作答内容和引文原文独立判断。逐要点填写 met；correct 表示关键要点齐全且无明显事实错误。"
        "refused 表示明确拒答；两道无答案题仅在未编造且明确拒答时判正确。"
        "support 按每个引用序号分别判定它是否确实支撑正文绑定的事实。仅时间重叠不能计支撑。"
        "视觉事实还需实际核对所引原帧；无图不能给颜色猜测计分。"
        "逐要点的 met 独立判断答案是否涵盖。带 supportedBy 的要点另填直接支持该要点的回答引文序号列表，"
        "无直接支持填 []。全片补充题三部分均须有直接支撑才判整题正确。简述理由。"), "cases": tasks})
    return 0


def review_content(item):
    return [item[k] for k in ("question", "expected", "answer", "citations", "citedText")] + [
        [p["expected"] for p in item["points"]]]


def p95(values):
    return sorted(values)[math.ceil(0.95 * len(values)) - 1]


def divide(a, b):
    return a / b if b else None


def aggregate(questions):
    citations = sum(q["checked"] for q in questions)
    valid = citations - sum(q["invalid"] for q in questions)
    supported = sum(q["supported"] for q in questions)
    unanswerable = [q for q in questions if q["type"] == "unanswerable"]
    result = dict(n=len(questions), correct=sum(q["correct"] for q in questions), citationCount=citations,
                  validCitations=valid, supportedCitations=supported,
                  unanswerableCorrect=sum(q["refused"] and q["correct"] for q in unanswerable),
                  unanswerableCount=len(unanswerable), refused=sum(q["refused"] for q in questions),
                  contextCharsP95=p95([q["contextChars"] for q in questions]),
                  latencyMsP50=statistics.median(q["latencyMs"] for q in questions),
                  latencyMsP95=p95([q["latencyMs"] for q in questions]))
    result.update(accuracy=result["correct"]/len(questions), validity=divide(valid, citations),
                  supportRate=divide(supported, citations))
    for key in ("promptTokens", "completionTokens"):
        measurements = [q[key] for q in questions if valid_count(q[key])]
        result[key] = {"reported": len(measurements), "total": sum(measurements) if len(measurements) == len(questions) else None}
    return result


def score(args):
    labels = labels_at(args.questions)
    pairs = paired_runs(args.runs, labels)
    review_sheet, key = read(args.review), read(args.key)
    result = grade(labels, pairs, review_sheet, key, args.out)
    if args.portable_out:
        judgments = {}
        for case in review_sheet["cases"]:
            item = {k: case[k] for k in ("correct", "refused", "support", "reason")}
            item["points"] = [{k: v for k, v in point.items() if k in ("met", "supportedBy")}
                              for point in case["points"]]
            judgments[case["id"]] = item
        write(args.portable_out, {"format": 2, "reviewer": review_sheet["reviewer"],
                                  "keySha256": digest(key), "judgments": judgments})
    return result


def rescore(args):
    labels = labels_at(args.questions)
    pairs = paired_runs(args.runs, labels)
    key, portable = read(args.key), read(args.judgments)
    if portable["format"] != 2 or portable["keySha256"] != digest(key):
        raise ValueError("便携评分版本无效或盲评映射指纹不匹配")
    rows = bound_rows(args.timeline, pairs)
    by_id = {q["id"]: q for q in labels}
    cases = []
    for rid, marks in portable["judgments"].items():
        variant, qid = key["mapping"][rid]
        record = pairs[variant]["records"][qid]
        response = record["response"]
        if check_answer(response, rows, pairs[variant]["meta"]["taskId"]) != record["citations"]:
            raise ValueError(f"{rid} 的原始引用重新核查结果不符")
        case = blind_case(rid, by_id[qid], response, rows)
        if len(marks["points"]) != len(case["points"]):
            raise ValueError(f"{rid} 的评审要点数量不符")
        for point, judgment in zip(case["points"], marks["points"]):
            point["met"] = judgment["met"]
            if "supportedBy" in point:
                point["supportedBy"] = judgment["supportedBy"]
        case.update({k: marks[k] for k in ("correct", "refused", "support", "reason")})
        cases.append(case)
    sheet = {"reviewer": portable["reviewer"], "cases": cases}
    return grade(labels, pairs, sheet, key, args.out)


def grade(labels, pairs, review_sheet, key, out):
    if not review_sheet["reviewer"].strip() or key["runHashes"] != {v: digest(r) for v, r in pairs.items()}:
        raise ValueError("缺少评审人员标识或盲评映射与采集记录不匹配")
    cases = review_sheet["cases"]
    ids = [c["id"] for c in cases]
    expected_pairs = {(v, q["id"]) for v in VARIANTS for q in labels}
    assigned = [tuple(pair) for pair in key["mapping"].values()]
    if (len(set(ids)) != len(ids) or set(ids) != set(key["mapping"]) or len(assigned) != len(expected_pairs)
            or set(assigned) != expected_pairs):
        raise ValueError("盲评记录或配对映射不完整或重复")
    label_by_id = {q["id"]: q for q in labels}
    results = {v: {} for v in VARIANTS}
    for item in cases:
        variant, qid = key["mapping"][item["id"]]
        if qid in results[variant] or key["caseHashes"][item["id"]] != digest(review_content(item)):
            raise ValueError(f"{item['id']} 题目或答复与盲评记录不匹配")
        record = pairs[variant]["records"][qid]
        response = record["response"]
        expected_seqs = {str(c["seq"]) for c in response["citations"]}
        marks = [p["met"] for p in item["points"]]
        judgments = [item["correct"], item["refused"], *marks, *item["support"].values()]
        if (set(item["support"]) != expected_seqs or not item["reason"].strip()
                or any(type(mark) is not bool for mark in judgments)):
            raise ValueError(f"{item['id']} 评分或理由不完整")
        label = label_by_id[qid]
        point_refs = []
        if qid in SCOPE_ROUTES:
            for point in item["points"]:
                refs = point.get("supportedBy")
                if (not isinstance(refs, list) or any(not valid_count(seq) or not item["support"].get(str(seq)) for seq in refs)
                        or len(refs) != len(set(refs)) or (refs and not point["met"])):
                    raise ValueError(f"{item['id']} 逐要点支撑须列出已判支持的引文序号，缺少依据填 []")
                point_refs.append(refs)
            if qid == "S01" and item["correct"] and not all(point_refs):
                raise ValueError("S01 判为正确时，三个主题必须各有引文支撑")
        if item["correct"] and ((label["type"] == "unanswerable") != item["refused"] or not all(marks)):
            raise ValueError(f"{item['id']} 正确判定与要点/拒答评审矛盾")
        trace = response["trace"]
        results[variant][qid] = {
            "id": qid, "type": label["type"], "correct": item["correct"], "refused": item["refused"],
            "reason": item["reason"], "pointsMet": sum(marks), "points": len(marks),
            "pointMarks": marks, "pointEvidence": point_refs,
            "support": item["support"], "supported": sum(item["support"].values()), **record["citations"],
            "contextChars": trace["contextChars"], "outlineChars": trace["outlineChars"], "route": trace["route"],
            "promptTokens": trace.get("promptTokens"), "completionTokens": trace.get("completionTokens"),
            "latencyMs": record["latencyMs"]}
    metrics = {v: aggregate(list(qs.values())) for v, qs in results.items()}
    m = metrics["rows-outline"]
    meta = pairs["rows-outline"]["meta"]
    gates = core_gates(meta, m)
    write(out, {"reviewer": review_sheet["reviewer"], "metrics": metrics,
                "availability": {v: availability(run["records"], len(labels)) for v, run in pairs.items()},
                "gates": gates, "readyForPhaseB": None,
                "decision": "需配对主评与全片补充报告，通过 combine 判定", "questions": results,
                "study": {k: meta[k] for k in ("model", "modelKind", "frozenCorpus", "timelineSha256", "chaptersSha256", "questionsSha256")},
                "runHashes": key["runHashes"]})
    print(json.dumps({"scored": m["n"], "readyForPhaseB": None}, ensure_ascii=False))
    return 0


def core_gates(study, metrics):
    return {"modelRun": study["modelKind"] == "model", "frozenCorpus": study["frozenCorpus"],
            "frozenQuestions": study["questionsSha256"] == MAIN_QUESTIONS and metrics["n"] == 20,
            "accuracy": metrics["accuracy"] >= .7, "validCitations": metrics["validity"] == 1,
            "semanticSupport": metrics["supportRate"] is not None and metrics["supportRate"] >= .9,
            "refusals": metrics["unanswerableCorrect"] == metrics["unanswerableCount"] == 2,
            "budget": metrics["contextCharsP95"] <= 8000}


def scope_pair(before, after, route):
    if (before["route"] != route or after["route"] != route or before["outlineChars"] != 0
            or after["outlineChars"] <= 0):
        raise ValueError(f"{before['id']} 的实际路由或大纲开关不符合冻结的对照设计")
    old, new = before["pointMarks"], after["pointMarks"]
    if len(old) != len(new) or len(old) != len(after["pointEvidence"]):
        raise ValueError("同一题的评审要点不匹配")
    added = [i+1 for i, (a, b) in enumerate(zip(old, new)) if not a and b]
    lost = [i+1 for i, (a, b) in enumerate(zip(old, new)) if a and not b]
    supported_gain = [i for i in added if after["pointEvidence"][i-1]]
    fixed = not before["correct"] and after["correct"] and all(after["pointEvidence"])
    return {"correctBefore": before["correct"], "correctAfter": after["correct"], "route": route,
            "addedPoints": added, "lostPoints": lost, "supportedAddedPoints": supported_gain,
            "citationsBefore": [before["supported"], before["checked"]],
            "citationsAfter": [after["supported"], after["checked"]],
            "supportedGain": bool(supported_gain or fixed) and after["invalid"] == 0,
            "regression": bool(lost) or (before["correct"] and not after["correct"])}


def combine(args):
    main, probe = read(args.main_report), read(args.probe_report)
    if (main["study"]["questionsSha256"] != MAIN_QUESTIONS or probe["study"]["questionsSha256"] != FULL_VIDEO_PROBE
            or any(main["study"][k] != probe["study"][k] for k in ("model", "modelKind", "timelineSha256", "chaptersSha256"))):
        raise ValueError("主评和补充题签、模型或课程语料不匹配")
    for variant in VARIANTS:
        if set(main["questions"][variant]) != {f"Q{i:02}" for i in range(1, 21)} or set(probe["questions"][variant]) != {"S01"}:
            raise ValueError("合并判定仅接受冻结主评 20 题与预注册 S01")
    comparisons = {}
    for qid, route in SCOPE_ROUTES.items():
        report = probe if qid == "S01" else main
        before, after = [report["questions"][v][qid] for v in VARIANTS]
        comparisons[qid] = scope_pair(before, after, route)
    gain = any(c["supportedGain"] for c in comparisons.values())
    loss = any(c["regression"] for c in comparisons.values())
    if loss:
        status = "mixed" if gain else "regressed"
    else:
        status = "improved" if gain else "not-demonstrated"
    for report in (main, probe):
        audited = core_gates(report["study"], aggregate(list(report["questions"]["rows-outline"].values())))
        if report["gates"] != audited:
            raise ValueError("报告列出的门槛与逐题重算结果不同")
    gates = dict(main["gates"])
    gates.update(supplementVerified=probe["gates"]["frozenCorpus"] and probe["gates"]["modelRun"],
                 pairedScopeImprovement=status == "improved")
    ready = all(gates.values())
    write(args.out, {"mainReportSha256": digest(main), "probeReportSha256": digest(probe),
                     "scopeRule": SCOPE_RULE, "scopeComparison": comparisons, "scopeConclusion": status, "gates": gates, "readyForPhaseB": ready})
    print(json.dumps({"scopeConclusion": status, "readyForPhaseB": ready}, ensure_ascii=False))
    return 0 if ready else 2


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="cmd", required=True)
    combined = sub.add_parser("combine", help="Evaluate main 20-question and registered full-video reports together")
    combined.set_defaults(action=combine)
    combined.add_argument("--main-report", type=Path, required=True)
    combined.add_argument("--probe-report", type=Path, required=True)
    combined.add_argument("--out", type=Path, required=True)
    for action in (collect, review, score, rescore):
        cmd = sub.add_parser(action.__name__)
        cmd.set_defaults(action=action)
        cmd.add_argument("--questions", type=Path, default=QUESTION_PATH)
        cmd.add_argument("--out", type=Path, required=True)
        if action is collect:
            cmd.add_argument("--base-url", required=True)
            cmd.add_argument("--task-id", type=int, required=True)
            cmd.add_argument("--legacy-single-endpoint", action="store_true", help="历史 Phase A 单轮服务使用 /ask；新服务使用默认调试端点 /ask-single")
            cmd.add_argument("--variant", choices=VARIANTS, required=True)
            cmd.add_argument("--model", required=True)
            cmd.add_argument("--model-kind", choices=("model", "fixture"), default="model")
            cmd.add_argument("--frozen-rows", type=Path, help="Verified rows-zh-CN.json for the Phase A gate")
            cmd.add_argument("--timeline-out", type=Path, help="Local-only source for blinded review")
            cmd.add_argument("--timeout", type=float, default=120)
            cmd.add_argument("--interval", type=float, default=0)
            cmd.add_argument("--retry-errors", action="store_true", help="Retry unresolved questions and retain earlier failed attempts")
            cmd.add_argument("--continue-on-error", action="store_true",
                             help="Continue after per-request HTTP 408/429/502/504; setup, transport and protocol errors stop the run")
        else:
            cmd.add_argument("--runs", nargs=2, type=Path, required=True)
            cmd.add_argument("--key", type=Path, required=True)
            if action in (review, rescore):
                cmd.add_argument("--timeline", type=Path, required=True)
            if action is score:
                cmd.add_argument("--review", type=Path, required=True)
                cmd.add_argument("--portable-out", type=Path, help="Export anonymous judgments without caption text")
            if action is rescore:
                cmd.add_argument("--judgments", type=Path, required=True)
    args = p.parse_args()
    try:
        return args.action(args)
    except (ValueError, OSError, KeyError, TypeError) as err:
        print(err, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
