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
        self.assertEqual(answers[0], {'id': 'a1', 'verdict': 'EXPECTED', 'reason': '현재 화면 메뉴', 'waitSeconds': 0, 'fromOtherScreen': False,
                                      'openFirst': [], 'openLink': False, 'ignoreLoading': False}, 'instructions only come with RETRY')
        self.assertEqual(answers[1]['verdict'], 'UNKNOWN')
        retry = cr.verdicts(request, {'verdicts': [{'id': 'a2', 'verdict': 'RETRY', 'reason': '로딩', 'waitSeconds': 99, 'fromOtherScreen': True}]})
        self.assertEqual((retry[1]['waitSeconds'], retry[1]['fromOtherScreen']), (30, True))

    def test_retry_instructions_are_limited_to_the_fixed_set(self):
        request = cr.clean({'items': [item()]})
        answer = cr.verdicts(request, {'verdicts': [{'id': 'a1', 'verdict': 'RETRY', 'reason': 'r', 'waitSeconds': 5, 'fromOtherScreen': False,
            'openFirst': [' 통계 ', '통계', '', 7, 'a', 'b', 'c'], 'openLink': 'yes', 'ignoreLoading': True, 'url': 'https://evil.example/'}]})[0]
        self.assertEqual(answer['openFirst'], ['통계', 'a', 'b'])
        self.assertEqual((answer['openLink'], answer['ignoreLoading']), (False, True))
        self.assertNotIn('url', answer)

    def test_knowledge_goes_first_and_a_shared_screen_is_sent_once(self):
        same = {'bodyExcerpt': '메인 화면', 'visibleMenus': ['통계'], 'openers': ['통계']}
        request = cr.clean({'product': 'p', 'knowledge': '[제품 지식] 통계 > 접속통계', 'items': [item(**same), item(id='a2', **same), item(id='a3', bodyExcerpt='다른 화면')]})
        blocks = cr.content(request)
        self.assertEqual(blocks[0]['text'], '[제품 지식] 통계 > 접속통계')
        self.assertEqual([b['type'] for b in blocks], ['text', 'text', 'text', 'image', 'text', 'text', 'image'], 'a2 reuses the screenshot of a1')
        self.assertIn('"sameScreenAs": "a1"', blocks[4]['text'])
        self.assertNotIn('메인 화면', blocks[4]['text'])
        self.assertNotIn('제품 지식', cr.content(cr.clean({'items': [item()]}))[0]['text'], 'no empty knowledge block')

    def test_mock_call_sends_images_and_returns_unknown(self):
        with mock.patch.dict('os.environ', {'MANUAL_REVIEW_CLAUDE_MODE': 'mock'}):
            result = cr.review({'product': 'p', 'items': [item()]})
        self.assertEqual(result['verdicts'][0]['verdict'], 'UNKNOWN')
        self.assertEqual(result['promptVersion'], cr.PROMPT_VERSION)
        self.assertEqual(result['model'], 'claude-haiku-5-5', '02 uses the crawl-review tier (Haiku by default)')

    def test_local_model_readiness_states(self):
        gemma = {'LLM_USE_CRAWL_REVIEW': 'gemma4:26b-a4b-it-qat'}
        cases = [({'gemma4:26b-a4b-it-qat'}, set(), 'READY', None),
                 (set(), {'gemma4:26b-a4b-it-qat'}, 'NOT_LOADED', 'REVIEW_MODEL_NOT_LOADED'),
                 (set(), {'qwen3:4b'}, 'NOT_INSTALLED', 'REVIEW_MODEL_NOT_INSTALLED')]
        for loaded, installed, state, code in cases:
            with mock.patch.dict('os.environ', gemma), \
                    mock.patch.object(cr, '_ollama_names', side_effect=lambda model, path: loaded if path == '/api/ps' else installed):
                result = cr.readiness()
            self.assertEqual((result['state'], result['ready'], result.get('skipCode')), (state, state == 'READY', code))
            self.assertEqual((result['provider'], result['paid'], result['waitSeconds']), ('ollama', False, cr.LOCAL_WAIT_DEFAULT))
        with mock.patch.dict('os.environ', gemma), mock.patch.object(cr, '_ollama_names', side_effect=OSError):
            self.assertEqual(cr.readiness()['skipCode'], 'REVIEW_MODEL_UNREACHABLE')

    def test_unloaded_local_model_is_skipped_without_calling_it(self):
        """Loading takes minutes: a review must not start the load and time out, it is refused at once."""
        with mock.patch.dict('os.environ', {'LLM_USE_CRAWL_REVIEW': 'gemma4:26b-a4b-it-qat'}), \
                mock.patch.object(cr, '_ollama_names', return_value=set()), \
                mock.patch.object(cr.cc, 'structured_call') as call:
            with self.assertRaises(cr.ReviewNotReady) as raised:
                cr.review({'product': 'p', 'items': [item()]})
        self.assertEqual(raised.exception.code, 'REVIEW_MODEL_NOT_INSTALLED')
        call.assert_not_called()

    def test_claude_readiness_needs_a_key_in_real_mode(self):
        with mock.patch.dict('os.environ', {'LLM_USE_CRAWL_REVIEW': 'haiku', 'MANUAL_REVIEW_CLAUDE_MODE': 'real', 'ANTHROPIC_API_KEY': ''}):
            self.assertEqual((cr.readiness()['state'], cr.readiness()['skipCode']), ('NOT_CONFIGURED', 'CLAUDE_NOT_CONFIGURED'))
        with mock.patch.dict('os.environ', {'LLM_USE_CRAWL_REVIEW': 'haiku', 'MANUAL_REVIEW_CLAUDE_MODE': 'real', 'ANTHROPIC_API_KEY': 'k'}):
            self.assertEqual((cr.readiness()['state'], cr.readiness()['ready'], cr.readiness()['waitSeconds']), ('PAID_API', True, 170))

    def test_warmup_loads_once_with_the_call_context(self):
        bodies = []
        release = cr.threading.Event()

        def load(model):
            bodies.append(model.id)
            release.wait(2)
        with mock.patch.dict('os.environ', {'LLM_USE_CRAWL_REVIEW': 'gemma4:26b-a4b-it-qat'}), \
                mock.patch.object(cr, '_ollama_names', side_effect=lambda model, path: set() if path == '/api/ps' else {'gemma4:26b-a4b-it-qat'}), \
                mock.patch.object(cr, '_load', side_effect=load):
            first, second = cr.warmup(), cr.warmup()
            release.set()
            cr._warmup['thread'].join(3)
        self.assertEqual((first['state'], second['state']), ('LOADING', 'LOADING'))
        self.assertEqual(bodies, ['gemma4:26b-a4b-it-qat'], 'a second click must not start another load')

    def test_defect_is_not_a_crawl_verdict(self):
        self.assertNotIn('DEFECT', cr.VERDICTS)
        self.assertNotIn('DEFECT', cr.SCHEMA['properties']['verdicts']['items']['properties']['verdict']['enum'])


if __name__ == '__main__':
    unittest.main()
