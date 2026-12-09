import base64
import unittest
from unittest import mock

import crawl_review as cr

JPEG = base64.b64encode(b'\xff\xd8' + b'0' * 100).decode()


def item(**extra):
    return {'id': 'a1', 'kind': 'NO_STATE_CHANGE', 'menuPath': ['메뉴', 'Main', '대시보드'], 'recheck': 'OTHER_SCREEN',
            'sourceUrl': 'https://gs.example.test/dashboard', 'resultUrl': 'https://gs.example.test/dashboard', 'image': JPEG, **extra}


class CrawlReviewTest(unittest.TestCase):
    def test_input_is_trimmed_and_bad_images_dropped(self):
        request = cr.clean({'product': 'https://gs.example.test', 'items': [
            item(bodyExcerpt='x' * 5000), item(id='a2', image='bm90LWpwZWc=')]})
        self.assertEqual(len(request['items'][0]['bodyExcerpt']), 1500)
        self.assertEqual(request['items'][0]['image'], JPEG)
        self.assertIsNone(request['items'][1]['image'])
        blocks = cr.content(request)
        self.assertEqual([block['type'] for block in blocks], ['text', 'text', 'image', 'text'])

    def test_rejects_unknown_kind_and_duplicate_ids(self):
        for body in ({'items': [item(kind='OTHER')]}, {'items': [item(), item()]}, {'items': []}, {'items': [item()] * 21}):
            with self.assertRaises(cr.ReviewInputError):
                cr.clean(body)

    def test_verdicts_cover_exactly_the_items_sent(self):
        request = cr.clean({'items': [item(), item(id='a2', kind='LOAD_TIMEOUT')]})
        answers = cr.verdicts(request, {'verdicts': [
            {'id': 'a1', 'verdict': 'EXPECTED', 'reason': '현재 화면 메뉴', 'waitSeconds': 20, 'fromOtherScreen': True},
            {'id': 'zz', 'verdict': 'NO_RESPONSE', 'reason': '', 'waitSeconds': 0, 'fromOtherScreen': False}]})
        self.assertEqual([a['id'] for a in answers], ['a1', 'a2'])
        self.assertEqual(answers[0], {'id': 'a1', 'verdict': 'EXPECTED', 'reason': '현재 화면 메뉴', 'waitSeconds': 0, 'fromOtherScreen': False})
        self.assertEqual(answers[1]['verdict'], 'UNKNOWN')
        retry = cr.verdicts(request, {'verdicts': [{'id': 'a2', 'verdict': 'RETRY', 'reason': '로딩', 'waitSeconds': 99, 'fromOtherScreen': True}]})
        self.assertEqual((retry[1]['waitSeconds'], retry[1]['fromOtherScreen']), (30, True))

    def test_mock_call_sends_images_and_returns_unknown(self):
        with mock.patch.dict('os.environ', {'MANUAL_REVIEW_CLAUDE_MODE': 'mock'}):
            result = cr.review({'product': 'p', 'items': [item()]})
        self.assertEqual(result['verdicts'][0]['verdict'], 'UNKNOWN')
        self.assertEqual(result['promptVersion'], cr.PROMPT_VERSION)
        self.assertEqual(result['model'], 'claude-haiku-5-5', '02 uses the crawl-review tier (Haiku by default)')

    def test_defect_is_not_a_crawl_verdict(self):
        self.assertNotIn('DEFECT', cr.VERDICTS)
        self.assertNotIn('DEFECT', cr.SCHEMA['properties']['verdicts']['items']['properties']['verdict']['enum'])


if __name__ == '__main__':
    unittest.main()
