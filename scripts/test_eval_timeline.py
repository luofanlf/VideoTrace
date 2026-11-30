import importlib.util
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("timeline_eval", Path(__file__).with_name("eval-timeline.py"))
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def row(seq, start, end):
    return dict(seq=seq, startSeconds=start, endSeconds=end)


def label(q, ranges, kind="fact"):
    return dict(id=q, q=q, type=kind, gt_ranges=ranges)


class TimelineEvaluationTest(unittest.TestCase):
    def test_point_at_boundary_and_context_union(self):
        rows = [row(0, 0, 3), row(1, 3, 6), row(2, 8, 12)]
        self.assertFalse(module.touches(rows[0], [3, 3]))
        self.assertTrue(module.touches(rows[1], [3, 3]))
        self.assertTrue(module.span_covered(rows, [2, 5]))
        self.assertFalse(module.span_covered(rows, [4, 9]))
        metrics = module.score(rows[:1], rows, [[2, 4], [10, 10]])
        self.assertEqual(metrics["recall@5"], .5)
        self.assertEqual(metrics["evidenceCoverage"], 1)

    def test_failure_excluded_from_four_way_paired_comparison(self):
        def query(q, mode):
            explicit = 3 if q == "time" else None
            bm25, dense = (False, False) if explicit is not None else module.MODES[mode]
            if q == "degraded" and mode == "HYBRID_ROUTED":
                dense = False
            return dict(explicitTime=explicit, bm25=bm25, dense=dense, ranked=[row(0, 0, 9)],
                        rows=[row(0, 0, 9)], outlineMiss=False, chapters=[], timeFallback=False)

        result = module.evaluate([label("ok", [[3, 4]]), label("degraded", [[3, 4]]),
                                  label("time", [[3, 3]], "explicit_time"), label("no", [])], query)
        self.assertEqual(result["counts"]["pairedRanked"], 1)
        self.assertEqual(result["counts"]["incomplete"], 1)
        self.assertEqual(result["explicitTimePassed"], 1)
        self.assertEqual(result["unanswerableWithContext"]["BM25_ONLY"], 1)
        self.assertEqual(result["pairedMeans"]["HYBRID_ROUTED"]["mrr@10"], 1)


if __name__ == "__main__":
    unittest.main()
