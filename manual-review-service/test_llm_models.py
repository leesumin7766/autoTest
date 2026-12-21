import os
import sys
import unittest
from unittest.mock import patch

import claude_client as cc
import llm_models as cm
from test_claude_client import SCHEMA, SYSTEM, fake_client, fake_sdk

ENV = ('CLAUDE_USE_MANUAL_REVIEW', 'CLAUDE_USE_CRAWL_REVIEW', 'CLAUDE_MODEL_HAIKU', 'CLAUDE_MODEL_SONNET', 'CLAUDE_MODEL_OPUS',
       'LLM_USE_MANUAL_REVIEW', 'LLM_USE_CRAWL_REVIEW', 'LLM_USE_TC_PLAN', 'CLAUDE_USE_TC_PLAN', 'LLM_MODEL_QWEN', 'LLM_OLLAMA_URL', 'OLLAMA_BASE_URL', 'LLM_QWEN_VISION', 'LLM_MODEL_LOCAL', 'LLM_LOCAL_VISION',
       'MANUAL_REVIEW_CLAUDE_MODE', 'ANTHROPIC_API_KEY')


class ClaudeModelsTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        for name in ENV:
            os.environ.pop(name, None)

    def tearDown(self):
        self.env.stop()

    def test_three_tiers_in_one_place_and_default_uses(self):
        self.assertEqual({tier: model.id for tier, model in cm.TIERS.items()},
                         {'haiku': 'claude-haiku-5-5', 'sonnet': 'claude-sonnet-5-5', 'opus': 'claude-opus-5-5',
                          'gemma4:26b-a4b-it-qat': 'gemma4:26b-a4b-it-qat',
                          'qwen3.8:27b': 'qwen3.8:27b', 'qwen3:8b': 'qwen3:8b', 'qwen3:4b': 'qwen3:4b'})
        self.assertEqual({tier: model.provider for tier, model in cm.TIERS.items()},
                         {'haiku': 'anthropic', 'sonnet': 'anthropic', 'opus': 'anthropic',
                          'gemma4:26b-a4b-it-qat': 'ollama', 'qwen3.8:27b': 'ollama', 'qwen3:8b': 'ollama', 'qwen3:4b': 'ollama'})
        self.assertIsInstance(cm.for_use('manual-review'), cm.Opus)
        self.assertIsInstance(cm.for_use('crawl-review'), cm.Haiku)
        self.assertEqual(cc.current_model(), 'claude-opus-5-5')
        self.assertEqual(cc.current_model('crawl-review'), 'claude-haiku-5-5')

    def test_each_tier_overrides_only_what_differs(self):
        self.assertEqual(cm.Haiku().call_options(), {}, 'Haiku 5.5 has no server-side fallback')
        for model in (cm.Sonnet(), cm.Opus()):
            self.assertEqual(model.call_options(), {'betas': [cm.FALLBACK_BETA], 'fallbacks': 'default'})

    def test_use_and_model_id_can_be_changed_without_code(self):
        os.environ['CLAUDE_USE_CRAWL_REVIEW'] = 'Sonnet'
        os.environ['CLAUDE_MODEL_SONNET'] = 'claude-sonnet-next'
        self.assertEqual(cc.current_model('crawl-review'), 'claude-sonnet-next')
        self.assertEqual(cc.current_model(), 'claude-opus-5-5', 'other uses keep their tier')
        os.environ['CLAUDE_USE_CRAWL_REVIEW'] = 'gpt'
        with self.assertRaises(cc.ClaudeNotConfigured):
            cc.current_model('crawl-review')
        with self.assertRaises(ValueError):
            cm.for_use('unknown-use')

    def test_haiku_call_sends_no_fallbacks_and_opus_call_does(self):
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        os.environ['ANTHROPIC_API_KEY'] = 'test-only-not-a-secret'
        client = fake_client()
        with patch('claude_client._get_client', return_value=client), patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA, use='crawl-review')
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
        haiku, opus = client.beta.messages.calls
        self.assertEqual(haiku['model'], 'claude-haiku-5-5')
        self.assertNotIn('fallbacks', haiku); self.assertNotIn('betas', haiku)
        self.assertEqual(opus['model'], 'claude-opus-5-5')
        self.assertEqual(opus['fallbacks'], 'default')


class FakeResponse:
    def __init__(self, status, value):
        self.status_code, self._value = status, value

    def json(self):
        return self._value


class FakeHttp:
    calls = []
    answer = FakeResponse(200, {'message': {'content': '{"verdict": "NONE", "candidates": []}'}, 'done_reason': 'stop', 'prompt_eval_count': 12, 'eval_count': 3})

    def __init__(self, **options):
        pass

    def __enter__(self):
        return self

    def __exit__(self, *rest):
        return False

    def post(self, url, json):
        FakeHttp.calls.append((url, json))
        if isinstance(FakeHttp.answer, Exception):
            raise FakeHttp.answer
        return FakeHttp.answer


class LocalModelTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        for name in ENV:
            os.environ.pop(name, None)
        FakeHttp.calls = []
        FakeHttp.answer = FakeResponse(200, {'message': {'content': '{"verdict": "NONE", "candidates": []}'}, 'done_reason': 'stop', 'prompt_eval_count': 12, 'eval_count': 3})
        self.http = patch('httpx.Client', FakeHttp)
        self.http.start()

    def tearDown(self):
        self.http.stop()
        self.env.stop()

    def test_switching_a_use_to_qwen_calls_local_ollama_even_in_claude_mock_mode(self):
        os.environ['LLM_USE_TC_PLAN'] = 'qwen'
        os.environ['OLLAMA_BASE_URL'] = 'http://host.docker.internal:21434'
        image = {'type': 'image', 'source': {'type': 'base64', 'media_type': 'image/jpeg', 'data': 'AAAA'}}
        result = cc.structured_call(SYSTEM, [{'type': 'text', 'text': '화면'}, image], SCHEMA, use='tc-plan')
        self.assertEqual(result, {'data': {'verdict': 'NONE', 'candidates': []}, 'usage': {'input': 12, 'cacheRead': 0, 'cacheWrite': 0, 'output': 3}, 'model': 'qwen3.8:27b'})
        url, body = FakeHttp.calls[0]
        self.assertEqual(url, 'http://host.docker.internal:21434/api/chat')
        self.assertEqual(body['format'], SCHEMA)
        self.assertEqual(body['messages'][1]['images'], ['AAAA'])
        self.assertEqual(cc.current_mode('tc-plan'), 'ollama')
        self.assertEqual(cc.current_mode('crawl-review'), 'mock', 'other uses keep their provider')

    def test_text_only_local_model_gets_a_note_instead_of_the_image(self):
        os.environ['LLM_USE_TC_PLAN'] = 'qwen3:8b'
        image = {'type': 'image', 'source': {'type': 'base64', 'media_type': 'image/jpeg', 'data': 'AAAA'}}
        cc.structured_call(SYSTEM, [{'type': 'text', 'text': '화면'}, image], SCHEMA, use='tc-plan')
        body = FakeHttp.calls[0][1]
        self.assertNotIn('images', body['messages'][1])
        self.assertIn('스크린샷은 이 모델에 전달되지 않았습니다', body['messages'][1]['content'])
        self.assertEqual(body['model'], 'qwen3:8b')

    def test_qwen_versions_are_told_apart(self):
        self.assertEqual(cc.llm_models.resolve('qwen').id, 'qwen3.8:27b')
        os.environ['LLM_MODEL_QWEN'] = 'qwen3:4b'
        self.assertEqual(cc.llm_models.resolve('qwen').id, 'qwen3:4b', "'qwen' alone follows LLM_MODEL_QWEN")
        self.assertEqual((cc.llm_models.resolve('QWEN3:8B').id, cc.llm_models.resolve('qwen3:8b').vision), ('qwen3:8b', False))
        self.assertTrue(cc.llm_models.resolve('qwen3.8:27b').vision)
        other = cc.llm_models.resolve('qwen3:14b')
        self.assertEqual((other.id, other.provider, other.vision), ('qwen3:14b', 'ollama', False))
        self.assertIsNone(cc.llm_models.resolve('gpt-4'))
        os.environ['LLM_USE_TC_PLAN'] = 'qwen3:8b'
        self.assertEqual((cc.current_model('tc-plan'), cc.llm_models.assignments()['tc-plan']['version']), ('qwen3:8b', 'qwen3:8b'))
        os.environ['LLM_USE_TC_PLAN'] = 'llama3'
        with self.assertRaises(ValueError):
            cc.llm_models.for_use('tc-plan')

    def test_gemma_and_the_local_alias(self):
        gemma = cc.llm_models.resolve('local')
        self.assertEqual((gemma.id, gemma.provider, gemma.vision, gemma.family, gemma.paid), ('gemma4:26b-a4b-it-qat', 'ollama', True, 'gemma', False))
        os.environ['LLM_MODEL_LOCAL'] = 'qwen3:8b'
        self.assertEqual(cc.llm_models.resolve('local').id, 'qwen3:8b')
        self.assertEqual((cc.llm_models.resolve('gemma4:e4b').id, cc.llm_models.resolve('gemma4:e4b').family), ('gemma4:e4b', 'gemma'))
        os.environ['LLM_LOCAL_VISION'] = 'false'
        self.assertFalse(cc.llm_models.resolve('gemma4:26b-a4b-it-qat').vision)
        os.environ['LLM_USE_TC_PLAN'] = 'gemma4:26b-a4b-it-qat'
        self.assertEqual(cc.current_mode('tc-plan'), 'ollama')

    def test_local_failures_use_the_same_error_codes(self):
        import httpx
        os.environ['LLM_USE_TC_PLAN'] = 'qwen'
        for answer, error in ((FakeResponse(404, {}), cc.ClaudeNotConfigured), (FakeResponse(500, {}), cc.ClaudeUnavailable),
                              (httpx.ConnectError('down'), cc.ClaudeUnavailable),
                              (FakeResponse(200, {'message': {'content': 'not json'}}), cc.ClaudeBadOutput),
                              (FakeResponse(200, {'message': {'content': '{}'}}), cc.ClaudeBadOutput),
                              (FakeResponse(200, {'message': {'content': '{"verdict":'}, 'done_reason': 'length'}), cc.ClaudeTruncated)):
            FakeHttp.answer = answer
            with self.subTest(error=error.__name__), self.assertRaises(error):
                cc.structured_call(SYSTEM, 'x', SCHEMA, use='tc-plan')
        os.environ['LLM_OLLAMA_URL'] = 'https://api.example.com'
        with self.assertRaises(cc.ClaudeNotConfigured):
            cc.structured_call(SYSTEM, 'x', SCHEMA, use='tc-plan')

    def test_local_batch_has_the_anthropic_batch_shape(self):
        import time
        os.environ['LLM_USE_MANUAL_REVIEW'] = 'qwen'
        params = cc.build_message_params(SYSTEM, 'x', SCHEMA)
        batch = cc.submit_batch([('a', params), ('b', params)])
        self.assertTrue(batch.startswith('localbatch_'))
        for _ in range(100):
            if cc.batch_progress(batch)['status'] == 'ended':
                break
            time.sleep(0.02)
        self.assertEqual(cc.batch_progress(batch)['counts']['succeeded'], 2)
        rows = cc.batch_results(batch)
        self.assertEqual(rows['a']['data'], {'verdict': 'NONE', 'candidates': []})
        self.assertEqual(cc.current_mode(), 'ollama')
        with self.assertRaises(cc.ClaudeBadRequest):
            cc.batch_progress('localbatch_unknown')


if __name__ == '__main__':
    unittest.main()
