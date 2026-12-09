"""Claude client tests. Pass without the anthropic SDK installed: real-mode paths use fake clients and a fake SDK module."""
import hashlib
import os
import socket
import subprocess
import sys
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import claude_client as cc

HERE = Path(__file__).resolve().parent
SCHEMA = {
    'type': 'object',
    'properties': {
        'verdict': {'type': 'string', 'enum': ['NONE', 'CANDIDATE']},
        'candidates': {'type': 'array', 'items': {
            'type': 'object', 'properties': {'title': {'type': 'string'}},
            'required': ['title'], 'additionalProperties': False}},
    },
    'required': ['verdict', 'candidates'],
    'additionalProperties': False,
}
SYSTEM = ['criteria block', 'summary block']
USAGE = {'input_tokens': 11, 'cache_read_input_tokens': 7, 'cache_creation_input_tokens': 3, 'output_tokens': 5}


def message(text='{"verdict":"NONE","candidates":[]}', stop='end_turn', stop_details=None, usage=USAGE):
    return {'id': 'msg_fake', 'type': 'message', 'role': 'assistant', 'model': 'claude-opus-5-5',
            'content': [{'type': 'text', 'text': text}], 'stop_reason': stop,
            'stop_details': stop_details, 'usage': usage}


class Recorder:
    def __init__(self, response=None, error=None):
        self.response = response
        self.error = error
        self.calls = []

    def create(self, **kwargs):
        self.calls.append(kwargs)
        if self.error is not None:
            raise self.error
        return self.response


class FakeBatches:
    def __init__(self, rows=(), status='ended'):
        self.rows = list(rows)
        self.status = status
        self.created = []

    def create(self, requests):
        self.created.append(requests)
        return {'id': 'msgbatch_fake'}

    def retrieve(self, batch_id):
        return {'id': batch_id, 'processing_status': self.status}

    def results(self, batch_id):
        return iter(self.rows)


def fake_client(beta=None, batches=None):
    return SimpleNamespace(beta=SimpleNamespace(messages=beta or Recorder(message())),
                           messages=SimpleNamespace(batches=batches or FakeBatches()))


def fake_sdk():
    module = types.ModuleType('anthropic')

    class APIStatusError(Exception):
        def __init__(self, status_code, message='status'):
            super().__init__(message)
            self.status_code = status_code

    class AuthenticationError(APIStatusError):
        pass

    class PermissionDeniedError(APIStatusError):
        pass

    class RateLimitError(APIStatusError):
        pass

    class BadRequestError(APIStatusError):
        pass

    class APIConnectionError(Exception):
        pass

    for cls in (APIStatusError, AuthenticationError, PermissionDeniedError, RateLimitError,
                BadRequestError, APIConnectionError):
        setattr(module, cls.__name__, cls)
    return module


class ClaudeClientTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        for name in ('MANUAL_REVIEW_CLAUDE_MODE', 'ANTHROPIC_API_KEY', 'CLAUDE_USE_MANUAL_REVIEW', 'CLAUDE_USE_CRAWL_REVIEW',
                     'CLAUDE_MODEL_HAIKU', 'CLAUDE_MODEL_SONNET', 'CLAUDE_MODEL_OPUS'):
            os.environ.pop(name, None)

    def tearDown(self):
        self.env.stop()

    def real_mode(self, key=True):
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        if key:
            os.environ['ANTHROPIC_API_KEY'] = 'test-only-not-a-secret'

    # mock mode and configuration

    def test_mock_is_default_offline_and_fills_required_fields(self):
        with patch('claude_client._get_client', side_effect=AssertionError('no SDK in mock')), \
                patch.object(socket, 'socket', side_effect=AssertionError('no network in mock')):
            result = cc.structured_call(SYSTEM, 'synthetic sentence', SCHEMA)
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, result['data'])
        self.assertEqual({'input': 0, 'cacheRead': 0, 'cacheWrite': 0, 'output': 0}, result['usage'])
        self.assertEqual('claude-opus-5-5', result['model'])

    def test_mock_batch_round_trip_is_keyed_by_custom_id(self):
        params = cc.build_message_params(SYSTEM, 'synthetic', SCHEMA)
        with patch('claude_client._get_client', side_effect=AssertionError('no SDK in mock')):
            batch_id = cc.submit_batch([('p2', params), ('p1', params)])
            self.assertEqual('ended', cc.batch_status(batch_id))
            results = cc.batch_results(batch_id)
        self.assertEqual({'p1', 'p2'}, set(results))
        self.assertEqual('succeeded', results['p1']['status'])
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, results['p2']['data'])

    def test_unknown_mode_fails_at_call_time(self):
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'live'
        with self.assertRaises(cc.ClaudeNotConfigured):
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA)

    def test_real_mode_without_key_is_not_configured_at_call_time_and_sdk_not_imported(self):
        self.real_mode(key=False)
        with patch.dict(sys.modules, {'anthropic': None}):
            with self.assertRaises(cc.ClaudeNotConfigured) as error:
                cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
        self.assertEqual('CLAUDE_NOT_CONFIGURED', error.exception.code)

    def test_real_mode_without_sdk_is_not_configured(self):
        self.real_mode()
        with patch.dict(sys.modules, {'anthropic': None}):
            with self.assertRaises(cc.ClaudeNotConfigured):
                cc.structured_call(SYSTEM, 'synthetic', SCHEMA)

    def test_importing_module_does_not_load_sdk(self):
        code = ('import sys, claude_client; assert "anthropic" not in sys.modules; '
                'assert claude_client.defect_criteria()["version"] == "v2"')
        completed = subprocess.run([sys.executable, '-c', code], cwd=str(HERE), capture_output=True, text=True)
        self.assertEqual(0, completed.returncode, completed.stderr)

    def test_criteria_version_and_sha_match_file_bytes(self):
        criteria = cc.defect_criteria()
        raw = (HERE / 'defect-criteria.md').read_bytes()
        self.assertEqual('v2', criteria['version'])
        self.assertEqual(hashlib.sha256(raw).hexdigest(), criteria['sha256'])
        self.assertIn('결함 후보 선정 기준', criteria['text'])

    def test_fingerprint_follows_model_and_mode_but_not_unrelated_env(self):
        base = cc.claude_fingerprint()
        os.environ['CLAUDE_USE_MANUAL_REVIEW'] = 'sonnet'
        self.assertNotEqual(base, cc.claude_fingerprint())
        os.environ.pop('CLAUDE_USE_MANUAL_REVIEW')
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        self.assertNotEqual(base, cc.claude_fingerprint())

    # request construction

    def test_request_has_cache_control_only_on_last_block_and_no_sampling_keys(self):
        client = fake_client()
        self.real_mode()
        with patch('claude_client._get_client', return_value=client), \
                patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            result = cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
        kwargs = client.beta.messages.calls[0]
        system = kwargs['system']
        self.assertNotIn('cache_control', system[0])
        self.assertEqual({'type': 'ephemeral', 'ttl': '1h'}, system[-1]['cache_control'])
        self.assertEqual({'type': 'json_schema', 'schema': SCHEMA}, kwargs['output_config']['format'])
        self.assertEqual('medium', kwargs['output_config']['effort'])
        self.assertEqual(['server-side-fallback-2026-07-01'], kwargs['betas'])
        self.assertEqual('default', kwargs['fallbacks'])
        self.assertEqual(16000, kwargs['max_tokens'])
        for forbidden in ('temperature', 'thinking', 'top_p', 'top_k'):
            self.assertNotIn(forbidden, kwargs)
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, result['data'])
        self.assertEqual({'input': 11, 'cacheRead': 7, 'cacheWrite': 3, 'output': 5}, result['usage'])

    def test_batch_params_never_contain_fallbacks_or_sampling(self):
        params = cc.build_message_params(SYSTEM, 'synthetic', SCHEMA)
        self.assertNotIn('fallbacks', params)
        self.assertNotIn('betas', params)
        batches = FakeBatches()
        self.real_mode()
        with patch('claude_client._get_client', return_value=fake_client(batches=batches)), \
                patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            cc.submit_batch([('a', params)])
        sent = batches.created[0][0]
        self.assertEqual('a', sent['custom_id'])
        self.assertNotIn('fallbacks', sent['params'])
        self.assertEqual({'type': 'ephemeral', 'ttl': '1h'}, sent['params']['system'][-1]['cache_control'])

    def test_batch_submit_rejects_fallbacks_and_sampling_keys(self):
        params = cc.build_message_params(SYSTEM, 'synthetic', SCHEMA)
        for extra in ({'fallbacks': 'default'}, {'temperature': 0.2}, {'thinking': {'type': 'enabled'}}):
            with self.subTest(extra=extra):
                with self.assertRaises(ValueError):
                    cc.submit_batch([('a', dict(params, **extra))])

    def test_schema_must_be_closed_object(self):
        open_schema = dict(SCHEMA, additionalProperties=True)
        with self.assertRaises(ValueError):
            cc.build_message_params(SYSTEM, 'synthetic', open_schema)
        with self.assertRaises(ValueError):
            cc.build_message_params(SYSTEM, 'synthetic', {'type': 'string'})

    def test_system_blocks_must_be_non_empty_text(self):
        with self.assertRaises(ValueError):
            cc.build_message_params([], 'synthetic', SCHEMA)
        with self.assertRaises(ValueError):
            cc.build_message_params(['ok', ''], 'synthetic', SCHEMA)

    # response handling

    def call_with(self, response):
        self.real_mode()
        with patch('claude_client._get_client', return_value=fake_client(beta=Recorder(response))), \
                patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            return cc.structured_call(SYSTEM, 'synthetic', SCHEMA)

    def test_refusal_raises_with_category_and_no_explanation(self):
        with self.assertRaises(cc.ClaudeRefused) as error:
            self.call_with(message(text='', stop='refusal',
                                   stop_details={'category': 'cyber', 'explanation': 'echo of document text'}))
        self.assertEqual('CLAUDE_REFUSED', error.exception.code)
        self.assertEqual('cyber', error.exception.category)
        self.assertNotIn('echo', str(error.exception))

    def test_refusal_without_details_has_no_category(self):
        with self.assertRaises(cc.ClaudeRefused) as error:
            self.call_with(message(text='', stop='refusal', stop_details=None))
        self.assertIsNone(error.exception.category)

    def test_max_tokens_raises_truncated(self):
        with self.assertRaises(cc.ClaudeTruncated) as error:
            self.call_with(message(text='{"verdict":"NO', stop='max_tokens'))
        self.assertEqual('CLAUDE_TRUNCATED', error.exception.code)

    def test_invalid_json_or_missing_required_is_bad_output(self):
        with self.assertRaises(cc.ClaudeBadOutput):
            self.call_with(message(text='not json'))
        with self.assertRaises(cc.ClaudeBadOutput):
            self.call_with(message(text='{"verdict":"NONE"}'))

    def test_sdk_errors_map_to_codes_without_retry_loop(self):
        sdk = fake_sdk()
        cases = [
            (sdk.AuthenticationError(401), cc.ClaudeAuthError),
            (sdk.PermissionDeniedError(403), cc.ClaudeAuthError),
            (sdk.RateLimitError(429), cc.ClaudeRateLimit),
            (sdk.APIStatusError(503), cc.ClaudeUnavailable),
            (sdk.APIStatusError(500), cc.ClaudeUnavailable),
            (sdk.APIConnectionError(), cc.ClaudeUnavailable),
            (sdk.BadRequestError(400), cc.ClaudeBadRequest),
            (sdk.BadRequestError(400, 'Your credit balance is too low to access the Anthropic API.'), cc.ClaudeCreditExhausted),
        ]
        self.real_mode()
        for error, expected in cases:
            with self.subTest(error=type(error).__name__):
                recorder = Recorder(error=error)
                with patch('claude_client._get_client', return_value=fake_client(beta=recorder)), \
                        patch.dict(sys.modules, {'anthropic': sdk}):
                    with self.assertRaises(expected):
                        cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
                self.assertEqual(1, len(recorder.calls))

    # batches

    def test_batch_results_keyed_by_custom_id_regardless_of_order(self):
        rows = [
            {'custom_id': 'c', 'result': {'type': 'canceled'}},
            {'custom_id': 'b', 'result': {'type': 'errored', 'error': {'type': 'rate_limit_error'}}},
            {'custom_id': 'd', 'result': {'type': 'expired'}},
            {'custom_id': 'a', 'result': {'type': 'succeeded', 'message': message()}},
            {'custom_id': 'e', 'result': {'type': 'succeeded', 'message': message(text='', stop='refusal')}},
        ]
        self.real_mode()
        params = cc.build_message_params(SYSTEM, 'synthetic', SCHEMA)
        with patch('claude_client._get_client', return_value=fake_client(batches=FakeBatches(rows))), \
                patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            batch_id = cc.submit_batch([(key, params) for key in 'abcde'])
            self.assertEqual('ended', cc.batch_status(batch_id))
            results = cc.batch_results(batch_id, schemas={'a': SCHEMA})
        self.assertEqual({'a', 'b', 'c', 'd', 'e'}, set(results))
        self.assertEqual('succeeded', results['a']['status'])
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, results['a']['data'])
        self.assertEqual({'custom_id': 'b', 'status': 'errored', 'code': 'CLAUDE_RATE_LIMIT'}, results['b'])
        self.assertEqual('canceled', results['c']['status'])
        self.assertEqual('expired', results['d']['status'])
        self.assertEqual({'custom_id': 'e', 'status': 'errored', 'code': 'CLAUDE_REFUSED'}, results['e'])


if __name__ == '__main__':
    unittest.main()
