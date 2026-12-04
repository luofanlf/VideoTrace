from pathlib import Path
import importlib.util
import unittest

spec = importlib.util.spec_from_file_location('long_scores', Path(__file__).with_name('score-long-memory.py'))
score = importlib.util.module_from_spec(spec)
spec.loader.exec_module(score)


class ArchiveAuditTest(unittest.TestCase):
    def setUp(self):
        self.case = {'taskId': 7, 'turns': [
            {'question': '问题一', 'response': {'answer': '第一句。[#13]  第二句。'}, 'restored': True},
            {'question': '问题二', 'response': {'answer': '另一个答案。'}, 'restored': True},
            {}, {}]}
        self.snapshot = {'taskId': 7, 'through': 2, 'latestTurn': 4}

    def audit(self, line):
        return score.audit_summary({**self.snapshot, 'summary': line}, self.case)

    def test_excerpts_must_match_the_numbered_turn(self):
        self.assertTrue(self.audit('第1轮 问 问题一 答 第一句。 第二…')['allExcerptsMatchArchivedTurns'])
        self.assertFalse(self.audit('第1轮 问 问题一 答 另一个答案。')['allExcerptsMatchArchivedTurns'])
        self.assertFalse(self.audit('第1轮 问 问题一 答 第一句。 新…')['allExcerptsMatchArchivedTurns'])

    def test_cursor_and_persisted_sources(self):
        with self.assertRaisesRegex(ValueError, 'cursor'):
            self.audit('第3轮 问 问题 答 答案')
        self.case['turns'][0]['restored'] = False
        with self.assertRaisesRegex(ValueError, 'server history'):
            self.audit('第1轮 问 问题一 答 第一句。…')


if __name__ == '__main__':
    unittest.main()
