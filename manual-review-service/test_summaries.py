"""Test-set summary tests: quote verification, unreadable documents, input limit, mock output, HTTP contract.

No network and no real SDK: real-mode paths use fake clients and a fake SDK module.
"""
import json
import os
import socket
import sys
import types
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from fastapi.testclient import TestClient

import app
import claude_client as cc
import summaries as sm

TOKEN = 'test-token'
AGREEMENT_TEXT = '시험 합의서 본문입니다.\n  제품명은 PrintChaser이며   버전은 2.1입니다.'
MANUAL_TEXT = '관리자 매뉴얼. Windows 10 Pro 이상에서 실행합니다. 지원 DB는 PostgreSQL 16입니다.'
LONG_TEXT = 'a' * 250


def parsed(role, text, filename=None):
    return {'role': role, 'filename': filename or f'{role}.pdf', 'status': 'PARSED', 'text': text}


def unreadable(role, reason='PARSE_FAILED', filename=None):
    return {'role': role, 'filename': filename or f'{role}.pdf', 'status': 'UNREADABLE', 'reason': reason}


def empty_output(**changes):
    value = {'product': None, 'documents': [], 'environment': [], 'features': [], 'terminology': [],
             'scope': {'included': [], 'excluded': []}, 'crossDocumentDifferences': [], 'requests': [],
             'uncertainties': []}
    value.update(changes)
    return value


def quote(role, text):
    return {'role': role, 'quote': text}


def verify(output, documents=None):
    documents = documents if documents is not None else [parsed('AGREEMENT', AGREEMENT_TEXT), parsed('MANUAL', MANUAL_TEXT)]
    texts = {item['role']: item['text'] for item in documents if item['status'] == 'PARSED'}
    return sm.verify_summary(output, texts, documents)


def fake_sdk():
    module = types.ModuleType('anthropic')

    class APIStatusError(Exception):
        def __init__(self, status_code):
            super().__init__('status')
            self.status_code = status_code

    for name in ('AuthenticationError', 'PermissionDeniedError', 'RateLimitError', 'BadRequestError'):
        setattr(module, name, type(name, (APIStatusError,), {}))
    module.APIStatusError = APIStatusError
    module.APIConnectionError = type('APIConnectionError', (Exception,), {})
    return module


class FakeStream:
    def __init__(self, message):
        self.message = message
        self.entered = False

    def __enter__(self):
        self.entered = True
        return self

    def __exit__(self, *exc):
        return False

    def get_final_message(self):
        return self.message


class SummaryVerificationTest(unittest.TestCase):
    def test_quote_with_different_whitespace_is_kept(self):
        output = empty_output(product={'name': 'PrintChaser', 'version': '2.1', 'supplier': None,
                                       'evidence': [quote('AGREEMENT', '제품명은 PrintChaser이며 버전은 2.1입니다.')]})
        summary, stats = verify(output)
        self.assertEqual('PrintChaser', summary['product']['name'])
        self.assertEqual({'quotes': 1, 'passed': 1, 'removed': 0, 'unverifiedItems': 0}, stats)

    def test_quote_missing_from_its_role_is_removed_and_fact_moves_to_unverified(self):
        output = empty_output(features=[{'name': '로그인', 'description': '설명', 'sources': ['MANUAL'],
                                         'evidence': [quote('MANUAL', '문서에 없는 문장입니다.')]}])
        summary, stats = verify(output)
        self.assertEqual([], summary['features'])
        self.assertEqual(1, len(summary['unverified']))
        self.assertEqual('features', summary['unverified'][0]['section'])
        self.assertEqual('로그인', summary['unverified'][0]['value']['name'])
        self.assertEqual({'quotes': 1, 'passed': 0, 'removed': 1, 'unverifiedItems': 1}, stats)

    def test_partly_verified_item_keeps_only_the_good_quote(self):
        output = empty_output(environment=[{'item': 'PostgreSQL', 'evidence': [
            quote('MANUAL', 'PostgreSQL 16입니다.'), quote('MANUAL', '지어낸 문장')]}])
        summary, stats = verify(output)
        self.assertEqual([quote('MANUAL', 'PostgreSQL 16입니다.')], summary['environment'][0]['evidence'])
        self.assertEqual([], summary['unverified'])
        self.assertEqual({'quotes': 2, 'passed': 1, 'removed': 1, 'unverifiedItems': 0}, stats)

    def test_quote_over_200_characters_is_removed_even_if_it_is_in_the_text(self):
        documents = [parsed('MANUAL', LONG_TEXT)]
        output = empty_output(environment=[{'item': '긴 문장', 'evidence': [quote('MANUAL', 'a' * 201)]}])
        summary, stats = verify(output, documents)
        self.assertEqual([], summary['environment'])
        self.assertEqual(1, stats['removed'])

    def test_quote_attributed_to_another_role_is_removed(self):
        output = empty_output(environment=[{'item': 'DB', 'evidence': [quote('AGREEMENT', 'PostgreSQL 16입니다.')]}])
        summary, stats = verify(output)
        self.assertEqual([], summary['environment'])
        self.assertEqual(0, stats['passed'])

    def test_item_without_any_evidence_is_unverified(self):
        output = empty_output(terminology=[{'term': 'DB', 'variants': ['데이터베이스'], 'evidence': []}])
        summary, stats = verify(output)
        self.assertEqual([], summary['terminology'])
        self.assertEqual('terminology', summary['unverified'][0]['section'])
        self.assertEqual(0, stats['quotes'])

    def test_product_without_verified_quote_becomes_null(self):
        output = empty_output(product={'name': '가짜 제품', 'version': None, 'supplier': None,
                                       'evidence': [quote('AGREEMENT', '없는 문장')]})
        summary, _ = verify(output)
        self.assertIsNone(summary['product'])
        self.assertEqual('product', summary['unverified'][0]['section'])

    def test_scope_and_differences_are_filtered_the_same_way(self):
        output = empty_output(
            scope={'included': [{'item': '로그인', 'evidence': [quote('AGREEMENT', '제품명은 PrintChaser이며 버전은 2.1입니다.')]}],
                   'excluded': [{'item': '없음', 'evidence': [quote('AGREEMENT', '없는 문장')]}]},
            crossDocumentDifferences=[
                {'topic': '버전', 'statements': [quote('AGREEMENT', '버전은 2.1입니다.'), quote('MANUAL', '없는 문장')], 'note': ''},
                {'topic': '전부 없음', 'statements': [quote('MANUAL', '없는 문장')], 'note': ''}])
        summary, stats = verify(output)
        self.assertEqual(1, len(summary['scope']['included']))
        self.assertEqual([], summary['scope']['excluded'])
        # '버전' keeps only one verified side, so it is not a difference any more.
        self.assertEqual([], summary['crossDocumentDifferences'])
        sections = sorted(item['section'] for item in summary['unverified'])
        self.assertEqual(['crossDocumentDifferences', 'crossDocumentDifferences', 'scope.excluded'], sections)
        self.assertIn('버전', [item['value']['topic'] for item in summary['unverified']
                              if item['section'] == 'crossDocumentDifferences'])
        self.assertEqual(5, stats['quotes'])

    def test_difference_with_two_verified_documents_is_kept(self):
        output = empty_output(crossDocumentDifferences=[
            {'topic': '버전', 'statements': [quote('AGREEMENT', '버전은 2.1입니다.'),
                                            quote('AGREEMENT', '제품명은 PrintChaser이며')], 'note': ''},
            {'topic': '환경', 'statements': [quote('AGREEMENT', '버전은 2.1입니다.'),
                                            quote('MANUAL', 'Windows 10 Pro 이상에서 실행합니다.')], 'note': ''}])
        summary, _ = verify(output)
        # Two quotes from the same document are still one side; two documents make a difference.
        self.assertEqual(['환경'], [item['topic'] for item in summary['crossDocumentDifferences']])
        self.assertEqual(2, len(summary['crossDocumentDifferences'][0]['statements']))

    def test_document_table_comes_from_the_request_not_from_the_model(self):
        documents = [parsed('AGREEMENT', AGREEMENT_TEXT), unreadable('MANUAL', 'EMPTY_TEXT')]
        output = empty_output(documents=[{'role': 'AGREEMENT', 'present': False, 'readable': False, 'note': '모델 주장'}])
        summary, _ = verify(output, documents)
        rows = {row['role']: row for row in summary['documents']}
        self.assertEqual(6, len(rows))
        self.assertEqual({'present': True, 'readable': True, 'note': ''}, {k: rows['AGREEMENT'][k] for k in ('present', 'readable', 'note')})
        self.assertEqual({'present': True, 'readable': False, 'note': 'EMPTY_TEXT'}, {k: rows['MANUAL'][k] for k in ('present', 'readable', 'note')})
        self.assertFalse(rows['PRODUCT_INFO']['present'])

    def test_quote_matching_is_unicode_normalised(self):
        import unicodedata
        decomposed = unicodedata.normalize('NFD', '한글 문장입니다.')
        documents = [parsed('MANUAL', '한글 문장입니다.')]
        output = empty_output(environment=[{'item': 'x', 'evidence': [quote('MANUAL', decomposed)]}])
        summary, _ = verify(output, documents)
        self.assertEqual(1, len(summary['environment']))


class SummaryInputTest(unittest.TestCase):
    def test_unreadable_documents_are_sent_without_body(self):
        documents = [parsed('AGREEMENT', 'BODY-MARKER-AGREEMENT'), unreadable('CONSULTATION', 'PARSE_FAILED', filename='상담 "메모".pdf')]
        content = sm.user_content(documents)
        self.assertIn('<document role="AGREEMENT" filename="AGREEMENT.pdf" status="PARSED">\nBODY-MARKER-AGREEMENT\n</document>', content)
        self.assertIn('<document role="CONSULTATION" filename="상담  메모 .pdf" status="UNREADABLE" reason="PARSE_FAILED"></document>', content)
        self.assertNotIn('"메모"', content)

    def test_documents_are_rendered_in_role_order(self):
        documents = [parsed('MANUAL', 'm'), parsed('AGREEMENT', 'a'), parsed('PRODUCT_DESCRIPTION', 'p')]
        content = sm.user_content(documents)
        self.assertLess(content.index('role="AGREEMENT"'), content.index('role="MANUAL"'))
        self.assertLess(content.index('role="MANUAL"'), content.index('role="PRODUCT_DESCRIPTION"'))

    def test_input_over_limit_is_refused_before_any_model_call(self):
        documents = [parsed('AGREEMENT', 'a' * (sm.MAX_INPUT_CHARS // 2 + 1)), parsed('MANUAL', 'b' * (sm.MAX_INPUT_CHARS // 2 + 1))]
        with patch.dict(os.environ, {'MANUAL_REVIEW_CLAUDE_MODE': 'mock'}), \
                patch('summaries.cc.structured_call', side_effect=AssertionError('no call over the limit')):
            with self.assertRaises(cc.ClaudeInputTooLarge) as error:
                sm.summarize(documents)
        self.assertEqual('INPUT_TOO_LARGE', error.exception.code)

    def test_schema_is_closed_and_nullable_fields_are_typed(self):
        def walk(node, path='schema'):
            if isinstance(node, dict):
                kind = node.get('type')
                if kind == 'object' or (isinstance(kind, list) and 'object' in kind):
                    self.assertIs(False, node.get('additionalProperties'), path)
                    self.assertEqual(sorted(node['properties']), sorted(node['required']), path)
                for key, value in node.items():
                    walk(value, f'{path}.{key}')
            elif isinstance(node, list):
                for index, value in enumerate(node):
                    walk(value, f'{path}[{index}]')
        walk(sm.SUMMARY_SCHEMA)
        self.assertEqual(['object', 'null'], sm.SUMMARY_SCHEMA['properties']['product']['type'])
        self.assertEqual(['string', 'null'], sm.SUMMARY_SCHEMA['properties']['product']['properties']['version']['type'])
        params = cc.build_message_params(['criteria'], 'user', sm.SUMMARY_SCHEMA, effort=sm.SUMMARY_EFFORT,
                                         max_tokens=sm.SUMMARY_MAX_TOKENS)
        self.assertEqual(64000, params['max_tokens'])
        self.assertEqual('high', params['output_config']['effort'])


class SummaryMockAndRealTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        for name in ('MANUAL_REVIEW_CLAUDE_MODE', 'MANUAL_REVIEW_CLAUDE_MODEL', 'ANTHROPIC_API_KEY'):
            os.environ.pop(name, None)

    def tearDown(self):
        self.env.stop()

    def test_mock_summary_is_deterministic_offline_and_verified(self):
        documents = [parsed('MANUAL', MANUAL_TEXT), unreadable('AGREEMENT', 'PARSE_FAILED')]
        with patch.object(socket, 'socket', side_effect=AssertionError('no network in mock')), \
                patch('claude_client._get_client', side_effect=AssertionError('no SDK in mock')):
            first = sm.summarize(documents)
            second = sm.summarize(documents)
        self.assertEqual(first, second)
        self.assertEqual({'input': 0, 'cacheRead': 0, 'cacheWrite': 0, 'output': 0}, first['usage'])
        self.assertEqual(1, first['verification']['passed'])
        self.assertEqual(0, first['verification']['removed'])
        self.assertEqual('MANUAL', first['summary']['features'][0]['sources'][0])
        self.assertTrue(any('MOCK' in text for text in first['summary']['uncertainties']))
        self.assertTrue(first['fingerprint'].startswith(sm.SUMMARY_PROMPT_VERSION + '|criteria:'))

    def test_real_mode_uses_streaming_for_the_summary_and_verifies_the_result(self):
        message = {'stop_reason': 'end_turn', 'model': 'claude-opus-5-5', 'content': [{'type': 'text', 'text': json.dumps(
            empty_output(environment=[{'item': 'DB', 'evidence': [quote('MANUAL', 'PostgreSQL 16입니다.')]},
                                      {'item': '지어냄', 'evidence': [quote('MANUAL', '없는 문장')]}]))}],
            'usage': {'input_tokens': 9, 'cache_read_input_tokens': 4, 'cache_creation_input_tokens': 2, 'output_tokens': 3}}
        streams = []
        create_calls = []

        def stream(**kwargs):
            streams.append(kwargs)
            return FakeStream(message)

        def create(**kwargs):
            create_calls.append(kwargs)
            raise AssertionError('summary must not use the non-streaming call')

        client = SimpleNamespace(beta=SimpleNamespace(messages=SimpleNamespace(stream=stream, create=create)))
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        with patch('claude_client._get_client', return_value=client), patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            result = sm.summarize([parsed('MANUAL', MANUAL_TEXT)])
        self.assertEqual([], create_calls)
        self.assertEqual(64000, streams[0]['max_tokens'])
        self.assertEqual(['server-side-fallback-2026-07-01'], streams[0]['betas'])
        self.assertEqual('default', streams[0]['fallbacks'])
        self.assertEqual([quote('MANUAL', 'PostgreSQL 16입니다.')], result['summary']['environment'][0]['evidence'])
        self.assertEqual(1, result['verification']['removed'])
        self.assertEqual(1, len(result['summary']['unverified']))
        self.assertEqual({'input': 9, 'cacheRead': 4, 'cacheWrite': 2, 'output': 3}, result['usage'])
        self.assertEqual('claude-opus-5-5', result['model'])

    def test_small_max_tokens_keeps_the_plain_call(self):
        message = {'stop_reason': 'end_turn', 'model': 'm', 'content': [{'type': 'text', 'text': '{"verdict":"NONE"}'}],
                   'usage': {}}
        plain = []

        def create(**kwargs):
            plain.append(kwargs)
            return message

        schema = {'type': 'object', 'properties': {'verdict': {'type': 'string'}}, 'required': ['verdict'], 'additionalProperties': False}
        client = SimpleNamespace(beta=SimpleNamespace(messages=SimpleNamespace(
            create=create, stream=lambda **kw: self.fail('stream must not be used below the threshold'))))
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        with patch('claude_client._get_client', return_value=client), patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            cc.structured_call(['criteria'], 'synthetic', schema, max_tokens=cc.DEFAULT_MAX_TOKENS)
        self.assertEqual(16000, plain[0]['max_tokens'])

    def test_prompt_too_long_is_input_too_large(self):
        sdk = fake_sdk()
        error = sdk.BadRequestError(400)

        def create(**kwargs):
            raise error

        def stream(**kwargs):
            raise error

        client = SimpleNamespace(beta=SimpleNamespace(messages=SimpleNamespace(create=create, stream=stream)))
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        # The SDK message is only inspected, never kept; this fake carries the marker the SDK uses for long prompts.
        with patch('claude_client._get_client', return_value=client), patch.dict(sys.modules, {'anthropic': sdk}), \
                patch.object(sdk.BadRequestError, '__str__', lambda self: 'prompt is too long: 300000 tokens'):
            with self.assertRaises(cc.ClaudeInputTooLarge) as caught:
                sm.summarize([parsed('MANUAL', MANUAL_TEXT)])
        self.assertEqual('INPUT_TOO_LARGE', caught.exception.code)


class SummaryApiTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {'PRODUCT_DESCRIPTION_INTERNAL_TOKEN': TOKEN}, clear=False)
        self.env.start()
        os.environ.pop('MANUAL_REVIEW_CLAUDE_MODE', None)
        self.client = TestClient(app.app)
        self.headers = {'X-Internal-Token': TOKEN}
        self.body = {'documents': [{'role': 'MANUAL', 'filename': 'manual.pdf', 'status': 'PARSED', 'text': MANUAL_TEXT}]}

    def tearDown(self):
        self.env.stop()

    def test_internal_token_is_required(self):
        self.assertEqual(403, self.client.post('/summaries', json=self.body).status_code)
        self.assertEqual(403, self.client.get('/summaries/fingerprint').status_code)

    def test_invalid_bodies_are_rejected_without_echoing_document_text(self):
        marker = 'private-document-marker'
        cases = [
            {'documents': [{'role': 'UNKNOWN', 'filename': 'x.pdf', 'status': 'PARSED', 'text': marker}]},
            {'documents': [{'role': 'MANUAL', 'filename': 'x.pdf', 'status': 'PARSED', 'text': '   '}]},
            {'documents': [{'role': 'MANUAL', 'filename': 'x.pdf', 'status': 'UNREADABLE', 'text': marker}]},
            {'documents': [{'role': 'MANUAL', 'filename': 'x.pdf', 'status': 'PARSED', 'text': marker},
                           {'role': 'MANUAL', 'filename': 'y.pdf', 'status': 'PARSED', 'text': marker}]},
            {'documents': []},
        ]
        for body in cases:
            with self.subTest(body=body['documents'][:1] if body['documents'] else body):
                response = self.client.post('/summaries', headers=self.headers, json=body)
                self.assertEqual(422, response.status_code)
                self.assertNotIn(marker, response.text)

    def test_summary_contract_in_mock_mode(self):
        response = self.client.post('/summaries', headers=self.headers, json=self.body)
        self.assertEqual(200, response.status_code)
        value = response.json()
        self.assertEqual({'summary', 'verification', 'usage', 'model', 'fingerprint'}, set(value))
        self.assertEqual({'quotes', 'passed', 'removed', 'unverifiedItems'}, set(value['verification']))
        self.assertEqual(value['fingerprint'], self.client.get('/summaries/fingerprint', headers=self.headers).json()['fingerprint'])

    def test_fingerprint_names_criteria_and_prompt_version(self):
        value = self.client.get('/summaries/fingerprint', headers=self.headers).json()['fingerprint']
        self.assertIn(sm.SUMMARY_PROMPT_VERSION, value)
        self.assertIn(cc.defect_criteria()['sha256'], value)

    def test_too_large_input_returns_only_the_code(self):
        big = {'documents': [
            {'role': 'AGREEMENT', 'filename': 'a.pdf', 'status': 'PARSED', 'text': 'a' * 1_500_000},
            {'role': 'MANUAL', 'filename': 'm.pdf', 'status': 'PARSED', 'text': 'b' * 1_500_000}]}
        response = self.client.post('/summaries', headers=self.headers, json=big)
        self.assertEqual(413, response.status_code)
        self.assertEqual({'detail': 'INPUT_TOO_LARGE'}, response.json())

    def test_claude_refusal_returns_code_without_explanation(self):
        error = cc.ClaudeRefused(category='cyber')
        with patch('summaries.cc.structured_call', side_effect=error), \
                patch.dict(os.environ, {'MANUAL_REVIEW_CLAUDE_MODE': 'mock'}):
            response = self.client.post('/summaries', headers=self.headers, json=self.body)
        self.assertEqual(422, response.status_code)
        self.assertEqual({'detail': 'CLAUDE_REFUSED'}, response.json())


if __name__ == '__main__':
    unittest.main()
