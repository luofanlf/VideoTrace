import copy
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('score_memory', Path(__file__).with_name('score-memory.py'))
scoring = importlib.util.module_from_spec(spec)
spec.loader.exec_module(scoring)


class ScoreMemoryTest(unittest.TestCase):
    def test_target_boundary_and_previous_only_row(self):
        rows = {62: {'startSeconds': 1860, 'endSeconds': 1890}, 63: {'startSeconds': 1890, 'endSeconds': 1920}}
        first = {'citations': [{'seq': 62}, {'seq': 63}]}
        trace = {'currentLines': [62], 'previousLines': [62]}
        def recall():
            return scoring.recall(first, {'trace': trace}, [[1890, 1915]], rows)
        self.assertFalse(recall()['allTargetRangesVisible'])
        self.assertEqual(recall()['missingPrevious'], [63])
        trace['previousLines'].append(63)
        self.assertTrue(recall()['allPreviousCitationsReturned'])
        self.assertTrue(recall()['allTargetRangesVisible'])
        self.assertEqual(recall()['targets'][0]['fromCurrent'], [])
        self.assertEqual(recall()['targets'][0]['fromPrevious'], [63])
        trace['previousLines'].append(61)
        with self.assertRaisesRegex(ValueError, 'not cited'):
            recall()

    def test_zero_support_and_missing_tokens_remain_explicit(self):
        final = {'trace': {'previousLines': [], 'currentLines': []}}
        result = scoring.recall({'citations': []}, final, [], {})
        self.assertFalse(result['allPreviousCitationsReturned'])
        self.assertFalse(result['allTargetRangesVisible'])
        self.assertEqual(scoring.distribution([None, None])['p95'], None)
        self.assertEqual(scoring.distribution([1, None, 9]),
                         {'observed': 2, 'total': 3, 'p50': 5, 'p95': 9, 'max': 9})
        self.assertEqual(scoring.rate(0, 0)['fraction'], None)

    def test_visible_rows_and_frozen_times_are_independently_checked(self):
        directory = scoring.EVIDENCE / 'qa-memory-transformer-zh'
        run = scoring.answers.read(directory / 'short-memory.json')
        case = run['cases']['M01']
        turn = copy.deepcopy(case['turns'][1])
        source = scoring.answers.read(scoring.EVIDENCE / 'bge-m3-transformer-zh/source.json')
        rows = scoring.frozen_rows(source, None, None)
        turn['response']['citations'][0]['startSeconds'] += 1
        with self.assertRaisesRegex(ValueError, 'citation audit'):
            scoring.evaluate_turn(turn, rows, case['taskId'])
        turn = copy.deepcopy(case['turns'][1])
        turn['response']['trace']['currentLines'].append(0)
        with self.assertRaisesRegex(ValueError, 'Visible set'):
            scoring.evaluate_turn(turn, rows, case['taskId'])


if __name__ == '__main__':
    unittest.main()
