import argparse
import contextlib
import importlib.util
import io
import json
import tempfile
import urllib.error
import unittest
from pathlib import Path
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("eval_answers", Path(__file__).with_name("eval-answers.py"))
ev = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ev)
ROWS = [{"seq": 2, "startSeconds": 6.0, "endSeconds": 9.0, "text": "正文", "src": [{"frameIndex": 1}]}]
REF = {"seq": 2, "startSeconds": 6, "endSeconds": 9, "frameUrl": "/api/parse-tasks/7/frames/1"}


def answer(variant):
    return {"answer": "某事实 [#2]。", "citations": [dict(REF)],
            "trace": {"lines": [2], "route": "GLOBAL_SUMMARY", "contextChars": 44,
                      "outlineChars": 0 if variant == "rows-only" else 12,
                      "evidenceRows": 1, "providerCalls": 1, "promptTokens": None, "completionTokens": 7}}


class AnswerEvaluationTest(unittest.TestCase):
    def test_final_draft_permission_controls_frame_only_citations(self):
        rows = ev.source_rows([{**ROWS[0], "text": "", "src": [{"type": "FRAME", "frameIndex": 1}]}])
        reply = answer("rows-only")
        with self.assertRaisesRegex(ValueError, "citableLines"):
            ev.check_answer(reply, rows, 7, require_citable=True)
        self.assertEqual(ev.check_answer(reply, rows, 7)["invalid"], 0)  # Historical trace.
        reply["trace"]["citableLines"] = []
        self.assertEqual(ev.check_answer(reply, rows, 7)["invalid"], 1)
        reply["trace"]["citableLines"] = [2]
        self.assertEqual(ev.check_answer(reply, rows, 7)["invalid"], 0)
        reply["trace"]["citableLines"] = [999]
        with self.assertRaisesRegex(ValueError, "子集"):
            ev.check_answer(reply, rows, 7)

    def test_citations_require_visibility_time_inline_unique_and_owned_frame(self):
        rows = ev.source_rows(ROWS)
        response = answer("rows-only")
        self.assertEqual(ev.check_answer(response, rows, 7), {"checked": 1, "invalid": 0})
        for key, value in (("frameUrl", "/api/parse-tasks/7/frames/9"), ("endSeconds", 10), ("seq", 99)):
            with self.subTest(key=key):
                changed = {**response, "citations": [{**REF, key: value}]}
                self.assertGreater(ev.check_answer(changed, rows, 7)["invalid"], 0)
        response["trace"]["lines"] = []
        self.assertEqual(ev.check_answer(response, rows, 7)["invalid"], 1)
        response["trace"]["lines"] = [2]
        response["answer"] = "其他 [#99]"
        self.assertEqual(ev.check_answer(response, rows, 7), {"checked": 2, "invalid": 2})
        response["answer"] = "某事实 [#2]"
        response["citations"].append(dict(REF))
        self.assertEqual(ev.check_answer(response, rows, 7), {"checked": 2, "invalid": 1})

    def test_known_frame_without_reported_usage_does_not_impute_tokens(self):
        q = {"checked": 1, "invalid": 0, "supported": 1, "type": "global", "refused": False, "correct": True,
             "contextChars": 6500, "latencyMs": 24, "promptTokens": None, "completionTokens": 7}
        result = ev.aggregate([q, {**q, "contextChars": 7900, "promptTokens": 20}])
        self.assertEqual(result["contextCharsP95"], 7900)
        self.assertEqual(result["promptTokens"], {"reported": 1, "total": None})
        self.assertEqual(result["completionTokens"], {"reported": 2, "total": 14})

    def test_scope_requires_supported_substantive_gain(self):
        base = {"id": "Q13", "route": "CROSS_CHAPTER", "outlineChars": 0, "invalid": 0, "correct": False,
                "pointMarks": [True, False], "pointEvidence": [[1], []], "supported": 2, "checked": 3}
        after = {**base, "outlineChars": 60, "supported": 3, "checked": 4}
        self.assertFalse(ev.scope_pair(base, after, "CROSS_CHAPTER")["supportedGain"])
        after["pointMarks"] = [True, True]
        self.assertFalse(ev.scope_pair(base, after, "CROSS_CHAPTER")["supportedGain"])
        after["pointEvidence"] = [[1], [2]]
        self.assertTrue(ev.scope_pair(base, after, "CROSS_CHAPTER")["supportedGain"])
        switched = {**after, "pointMarks": [False, True], "pointEvidence": [[], [2]]}
        self.assertTrue(ev.scope_pair(base, switched, "CROSS_CHAPTER")["regression"])
        self.assertFalse(ev.scope_pair(base, {**after, "invalid": 1}, "CROSS_CHAPTER")["supportedGain"])

    def test_combined_gate_uses_registered_probe_and_detects_ties(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()):
            tmp = Path(tmp)
            args = argparse.Namespace(main_report=tmp/"main.json", probe_report=tmp/"probe.json", out=tmp/"decision.json")
            for path, ids, fingerprint in ((args.main_report, [f"Q{i:02}" for i in range(1, 21)], ev.MAIN_QUESTIONS),
                                           (args.probe_report, ["S01"], ev.FULL_VIDEO_PROBE)):
                study = {"model": "same", "modelKind": "model", "frozenCorpus": True, "timelineSha256": "t", "chaptersSha256": "c",
                         "questionsSha256": fingerprint}
                questions = {variant: {qid: {"id": qid, "route": ev.SCOPE_ROUTES.get(qid), "correct": qid not in ev.SCOPE_ROUTES,
                                    "type": "unanswerable" if qid in ("Q19", "Q20") else "fact",
                                    "refused": qid in ("Q19", "Q20"), "latencyMs": 3, "contextChars": 50,
                                    "promptTokens": 20, "completionTokens": 2, "pointMarks": [True, False], "pointEvidence": [[2], []], "invalid": 0,
                                    "supported": 2, "checked": 2, "outlineChars": 0 if variant == "rows-only" else 50}
                            for qid in ids} for variant in ev.VARIANTS}
                ev.write(path, {"study": study, "questions": questions, "gates":
                                ev.core_gates(study, ev.aggregate(list(questions["rows-outline"].values())))})
            self.assertEqual(ev.combine(args), 2)
            self.assertEqual(ev.read(args.out)["scopeConclusion"], "not-demonstrated")
            probe = ev.read(args.probe_report)
            probe["questions"]["rows-outline"]["S01"].update(pointMarks=[True, True], pointEvidence=[[2], [3]], correct=True)
            probe["gates"] = ev.core_gates(probe["study"], ev.aggregate(list(probe["questions"]["rows-outline"].values())))
            ev.write(args.probe_report, probe)
            self.assertEqual(ev.combine(args), 0)
            self.assertTrue(ev.read(args.out)["readyForPhaseB"])
            main = ev.read(args.main_report)
            main["gates"]["accuracy"] = False
            ev.write(args.main_report, main)
            with self.assertRaisesRegex(ValueError, "逐题重算"):
                ev.combine(args)
            for qid in ("Q01", "Q02", "Q03", "Q04", "Q05"):
                main["questions"]["rows-outline"][qid]["correct"] = False
            ev.write(args.main_report, main)
            self.assertEqual(ev.combine(args), 2)
            main["study"]["model"] = "different"
            ev.write(args.main_report, main)
            with self.assertRaisesRegex(ValueError, "不匹配"):
                ev.combine(args)

    def test_continue_collecting_and_audit_legacy_retry(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stdout(io.StringIO()):
            root = Path(folder)
            labels = ev.labels_at(ev.QUESTION_PATH)[:3]
            qfile = root / "questions.jsonl"
            qfile.write_text("\n".join(json.dumps(q) for q in labels))
            args = argparse.Namespace(questions=qfile, base_url="http://fixture", task_id=7, variant="rows-only",
                                      legacy_single_endpoint=True,
                                      model="fixture", model_kind="fixture", interval=0, timeout=1, timeline_out=None,
                                      frozen_rows=None, retry_errors=False, continue_on_error=True, out=root/"run.json")
            calls = []
            status_by_question = {labels[0]["q"]: 502, labels[1]["q"]: 403}
            def serve(url, payload=None, timeout=120):
                if url.endswith("/timeline"):
                    return ROWS
                if url.endswith("/chapters"):
                    return []
                if url.endswith("/conversation"):
                    raise urllib.error.HTTPError(url, 404, "missing", {}, None)
                if url.endswith("/ask"):
                    q = payload["question"]
                    calls.append(q)
                    code = status_by_question.pop(q, None)
                    if code:
                        raise urllib.error.HTTPError(url, code, "failure", {}, None)
                    return answer("rows-only")
                return {"generation": 3}
            with patch.object(ev, "http", side_effect=serve):
                self.assertEqual(ev.collect(args), 2)
                run = ev.read(args.out)
                self.assertEqual(calls, [q["q"] for q in labels[:2]])
                self.assertEqual(run["availability"]["unattempted"], 1)
                self.assertEqual(run["availability"]["questionUnavailableAttempts"], 1)
                self.assertEqual(run["availability"]["environmentErrorAttempts"], 1)
                for record in run["records"].values():
                    self.assertTrue(record["attempts"][0]["startedAt"])
                    self.assertTrue(record["attempts"][0]["finishedAt"])
                # Resume an old 502 without reissuing it. An unresolved 403 must still stop the run.
                del run["records"]["Q01"]["attempts"]
                ev.write(args.out, run)
                self.assertEqual(ev.collect(args), 2)
                self.assertEqual(len(calls), 2)
                args.retry_errors = True
                self.assertEqual(ev.collect(args), 0)
                run = ev.read(args.out)
                self.assertEqual(run["availability"]["askAttempts"], 5)
                self.assertEqual(run["availability"]["answeredAfterRetry"], 2)
                self.assertEqual(run["availability"]["firstAttemptAnswered"], 1)
                self.assertEqual(run["records"]["Q01"]["attempts"][0]["httpStatus"], 502)
                self.assertTrue(run["records"]["Q01"]["attempts"][0]["legacy"])
                self.assertIsNone(run["records"]["Q01"]["attempts"][0]["startedAt"])
                self.assertEqual(run["records"]["Q02"]["attempts"][0]["httpStatus"], 403)
                self.assertEqual(ev.collect(args), 0)
                self.assertEqual(len(calls), 5)

    def test_collect_resume_blinded_grades_and_paired_gates(self):
        with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()):
            root = Path(temporary)
            labels = ev.labels_at(ev.QUESTION_PATH)
            corpus = root / "timeline.json"
            runs = []
            for variant in ev.VARIANTS:
                path = root / f"{variant}.json"
                fail_q = labels[1]["q"]
                seen = []
                def serve(endpoint, payload=None, timeout=120):
                    if endpoint.endswith("/timeline"):
                        return ROWS
                    if endpoint.endswith("/chapters"):
                        return []
                    if endpoint.endswith("/ask-single"):
                        self.assertEqual(set(payload), {"question"})
                        seen.append(payload["question"])
                        if payload["question"] == fail_q and seen.count(fail_q) == 1:
                            raise TimeoutError("attempt interrupted")
                        result = answer(variant)
                        result["trace"]["citableLines"] = [2]
                        if payload["question"] in [q["q"] for q in labels[-2:]]:
                            result.update(answer="材料未给出。", citations=[])
                        return result
                    return {"generation": 4}
                args = argparse.Namespace(questions=ev.QUESTION_PATH, base_url="http://127.0.0.1:1", task_id=7,
                                          legacy_single_endpoint=False,
                                          variant=variant, model="controlled", model_kind="fixture", interval=0,
                                          timeout=60, timeline_out=corpus, frozen_rows=None, retry_errors=False, continue_on_error=False, out=path)
                with patch.object(ev, "http", side_effect=serve):
                    self.assertEqual(ev.collect(args), 2)
                    args.retry_errors = True
                    self.assertEqual(ev.collect(args), 0)
                    self.assertEqual(ev.collect(args), 0)
                    self.assertEqual(len(seen), 21)
                runs.append(path)
            args = argparse.Namespace(runs=runs, questions=ev.QUESTION_PATH, timeline=corpus,
                                      key=root/"key.json", out=root/"blind.json")
            ev.review(args)
            raw = ev.read(args.out)
            key = ev.read(args.key)
            self.assertEqual(len(raw["cases"]), 40)
            self.assertNotIn("rows-only", json.dumps(raw))
            raw["reviewer"] = "Independent fixture reviewer"
            for item in raw["cases"]:
                variant, qid = key["mapping"][item["id"]]
                correct = (variant, qid) != ("rows-only", "Q14")
                for point in item["points"]:
                    point["met"] = correct
                    if "supportedBy" in point:
                        point["supportedBy"] = [2] if correct else []
                item.update(correct=correct, refused=qid in ("Q19", "Q20"), reason="fixture expectation",
                            support={seq: True for seq in item["support"]})
            ev.write(args.out, raw)
            args.review, args.out = args.out, root/"summary.json"
            args.portable_out = root/"judgments.json"
            self.assertEqual(ev.score(args), 0)
            report = ev.read(args.out)
            self.assertIsNone(report["readyForPhaseB"])
            self.assertTrue(report["gates"]["refusals"])
            self.assertFalse(report["gates"]["modelRun"])
            self.assertFalse(report["gates"]["frozenCorpus"])
            published = args.portable_out.read_text()
            self.assertNotIn("正文", published)
            self.assertNotIn("citedText", published)
            self.assertNotIn(answer("rows-only")["answer"], published)
            args.judgments = args.portable_out
            args.out = root/"recalculated.json"
            self.assertEqual(ev.rescore(args), 0)
            self.assertEqual(report, ev.read(args.out))
            modified_key = {**key, "mapping": dict(key["mapping"])}
            modified_key["mapping"]["A001"] = key["mapping"]["A002"]
            ev.write(args.key, modified_key)
            with self.assertRaisesRegex(ValueError, "映射指纹"):
                ev.rescore(args)
            ev.write(args.key, key)
            ev.write(corpus, [{**ROWS[0], "text": "changed"}])
            with self.assertRaisesRegex(ValueError, "时间轴不符"):
                ev.rescore(args)
            raw["cases"][0]["answer"] = "edited after review"
            ev.write(args.review, raw)
            with self.assertRaisesRegex(ValueError, "题目或答复"):
                ev.score(args)


if __name__ == "__main__":
    unittest.main()
