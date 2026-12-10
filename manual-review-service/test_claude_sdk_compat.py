"""Offline check that the pinned anthropic SDK builds the request shapes claude_client.py relies on.

Runs only in a throwaway container with requirements-claude-check.txt installed (the SDK is required here on purpose).
A local fake HTTP server stands in for the API. Nothing is sent to Anthropic.
"""
import json
import os
import socket
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch
from urllib.parse import urlsplit

import anthropic

import claude_client as cc

PINNED = '1.17.0'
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
SYSTEM = ['criteria block (synthetic)', 'summary block (synthetic)']
OK_TEXT = '{"verdict":"NONE","candidates":[]}'


def message_body(text=OK_TEXT, stop='end_turn', stop_details=None):
    return {'id': 'msg_fake', 'type': 'message', 'role': 'assistant', 'model': 'claude-opus-5-5',
            'content': [{'type': 'text', 'text': text, 'citations': None}],
            'stop_reason': stop, 'stop_sequence': None, 'stop_details': stop_details,
            'usage': {'input_tokens': 11, 'output_tokens': 5,
                      'cache_creation_input_tokens': 3, 'cache_read_input_tokens': 7}}


def error_body(kind, text):
    return {'type': 'error', 'error': {'type': kind, 'message': text}}


class FakeApi:
    """Records every request and replies from a queue (messages) or fixed routes (batches)."""

    def __init__(self):
        self.requests = []
        self.message_replies = []
        self.batch_rows = []
        self.httpd = ThreadingHTTPServer(('127.0.0.1', 0), _Handler)
        self.httpd.api = self
        self.base_url = f'http://127.0.0.1:{self.httpd.server_address[1]}'
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()

    def count(self, path):
        return sum(1 for item in self.requests if item['path'] == path)

    def handle(self, method, path, query, headers, body):
        try:
            parsed = json.loads(body) if body else None
        except ValueError:
            parsed = None
        self.requests.append({'method': method, 'path': path, 'query': query, 'headers': headers, 'body': parsed})
        as_json = 'application/json'
        if method == 'POST' and path == '/v1/messages':
            status, payload = self.message_replies.pop(0) if self.message_replies else (200, message_body())
            return status, as_json, json.dumps(payload).encode()
        if method == 'POST' and path == '/v1/messages/batches':
            return 200, as_json, json.dumps(batch_object('in_progress')).encode()
        if method == 'GET' and path == '/v1/messages/batches/msgbatch_fake':
            ended = batch_object('ended')
            ended['results_url'] = f'{self.base_url}/v1/messages/batches/msgbatch_fake/results'
            return 200, as_json, json.dumps(ended).encode()
        if method == 'GET' and path == '/v1/messages/batches/msgbatch_fake/results':
            lines = '\n'.join(json.dumps(row) for row in self.batch_rows) + '\n'
            return 200, 'application/x-jsonl', lines.encode()
        return 404, as_json, json.dumps(error_body('not_found_error', 'no route')).encode()


def batch_object(status):
    return {'id': 'msgbatch_fake', 'type': 'message_batch', 'processing_status': status,
            'request_counts': {'processing': 0, 'succeeded': 0, 'errored': 0, 'canceled': 0, 'expired': 0},
            'created_at': '2026-12-07T00:00:00Z', 'ended_at': None, 'expires_at': '2026-12-08T00:00:00Z',
            'cancel_initiated_at': None, 'archived_at': None, 'results_url': None}


class _Handler(BaseHTTPRequestHandler):
    def _serve(self, method):
        length = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(length) if length else b''
        parts = urlsplit(self.path)
        headers = {key.lower(): value for key, value in self.headers.items()}
        status, ctype, payload = self.server.api.handle(method, parts.path, parts.query, headers, body)
        self.send_response(status)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        self._serve('GET')

    def do_POST(self):
        self._serve('POST')

    def log_message(self, *args):
        return


def closed_port_url():
    probe = socket.socket()
    probe.bind(('127.0.0.1', 0))
    port = probe.getsockname()[1]
    probe.close()
    return f'http://127.0.0.1:{port}'


class SdkCompatTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.api = FakeApi()

    @classmethod
    def tearDownClass(cls):
        cls.api.close()

    def setUp(self):
        self.api.requests.clear()
        self.api.message_replies.clear()
        self.api.batch_rows = []
        self.env = patch.dict(os.environ, {'MANUAL_REVIEW_CLAUDE_MODE': 'real', 'NO_PROXY': '127.0.0.1,localhost',
                                           'no_proxy': '127.0.0.1,localhost',
                                           'ANTHROPIC_API_KEY': 'test-only-local-fake'})
        self.env.start()
        self.client = anthropic.Anthropic(api_key='test-only-local-fake', base_url=self.api.base_url)
        self.patch = patch('claude_client._get_client', return_value=self.client)
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.env.stop()

    def test_pinned_sdk_version(self):
        self.assertEqual(PINNED, anthropic.__version__)

    def test_structured_call_sends_expected_beta_request_and_parses_response(self):
        result = cc.structured_call(SYSTEM, 'synthetic sentence', SCHEMA)
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, result['data'])
        self.assertEqual({'input': 11, 'cacheRead': 7, 'cacheWrite': 3, 'output': 5}, result['usage'])
        self.assertEqual('claude-opus-5-5', result['model'])

        sent = self.api.requests[0]
        self.assertEqual('/v1/messages', sent['path'])
        self.assertIn('beta=true', sent['query'])
        self.assertIn('server-side-fallback-2026-07-01', sent['headers'].get('anthropic-beta', ''))
        body = sent['body']
        self.assertEqual('claude-opus-5-5', body['model'])
        self.assertEqual(16000, body['max_tokens'])
        self.assertEqual('default', body['fallbacks'])
        self.assertNotIn('betas', body)
        self.assertEqual({'format': {'type': 'json_schema', 'schema': SCHEMA}, 'effort': 'medium'},
                         body['output_config'])
        self.assertNotIn('cache_control', body['system'][0])
        self.assertEqual({'type': 'ephemeral', 'ttl': '1h'}, body['system'][-1]['cache_control'])
        for forbidden in ('temperature', 'thinking', 'top_p', 'top_k'):
            self.assertNotIn(forbidden, body)

    def test_refusal_and_truncation_from_sdk_parsed_messages(self):
        self.api.message_replies.append((200, message_body(text='', stop='refusal',
                                                          stop_details={'type': 'refusal', 'category': 'cyber',
                                                                        'explanation': 'synthetic'})))
        with self.assertRaises(cc.ClaudeRefused) as refused:
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
        self.assertEqual('cyber', refused.exception.category)
        self.api.message_replies.append((200, message_body(text='{"verdict"', stop='max_tokens')))
        with self.assertRaises(cc.ClaudeTruncated):
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA)

    def test_error_mapping_with_sdk_default_retries_and_no_extra_loop(self):
        cases = [
            (401, error_body('authentication_error', 'synthetic'), cc.ClaudeAuthError, 1),
            (400, error_body('invalid_request_error', 'synthetic'), cc.ClaudeBadRequest, 1),
            (429, error_body('rate_limit_error', 'synthetic'), cc.ClaudeRateLimit, 3),
            (500, error_body('api_error', 'synthetic'), cc.ClaudeUnavailable, 3),
        ]
        for status, payload, expected, attempts in cases:
            with self.subTest(status=status):
                self.api.requests.clear()
                self.api.message_replies.extend([(status, payload)] * 3)
                with self.assertRaises(expected):
                    cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
                self.assertEqual(attempts, self.api.count('/v1/messages'))
                self.api.message_replies.clear()

    def test_connection_failure_maps_to_unavailable(self):
        dead = anthropic.Anthropic(api_key='test-only-local-fake', base_url=closed_port_url(), max_retries=0)
        with patch('claude_client._get_client', return_value=dead):
            with self.assertRaises(cc.ClaudeUnavailable):
                cc.structured_call(SYSTEM, 'synthetic', SCHEMA)

    def test_batch_create_status_and_results_round_trip(self):
        params_a = cc.build_message_params(SYSTEM, 'synthetic a', SCHEMA)
        params_b = cc.build_message_params(SYSTEM, 'synthetic b', SCHEMA)
        self.api.batch_rows = [
            {'custom_id': 'item-3', 'result': {'type': 'expired'}},
            {'custom_id': 'item-2', 'result': {'type': 'errored', 'error': {'type': 'overloaded_error'}}},
            {'custom_id': 'item-1', 'result': {'type': 'succeeded', 'message': message_body()}},
            {'custom_id': 'item-4', 'result': {'type': 'canceled'}},
        ]
        batch_id = cc.submit_batch([('item-1', params_a), ('item-2', params_b), ('item-3', params_a),
                                    ('item-4', params_b)])
        self.assertEqual('msgbatch_fake', batch_id)
        sent = next(item for item in self.api.requests if item['path'] == '/v1/messages/batches')
        self.assertEqual('', sent['query'])
        self.assertNotIn('fallbacks', json.dumps(sent['body']))
        self.assertNotIn('betas', json.dumps(sent['body']))
        self.assertEqual(['item-1', 'item-2', 'item-3', 'item-4'],
                         [request['custom_id'] for request in sent['body']['requests']])

        self.assertEqual('ended', cc.batch_status(batch_id))
        results = cc.batch_results(batch_id, schemas={'item-1': SCHEMA})
        self.assertEqual({'item-1', 'item-2', 'item-3', 'item-4'}, set(results))
        self.assertEqual('succeeded', results['item-1']['status'])
        self.assertEqual({'verdict': 'NONE', 'candidates': []}, results['item-1']['data'])
        self.assertEqual({'custom_id': 'item-2', 'status': 'errored', 'code': 'CLAUDE_UNAVAILABLE'},
                         results['item-2'])
        self.assertEqual('expired', results['item-3']['status'])
        self.assertEqual('canceled', results['item-4']['status'])


if __name__ == '__main__':
    unittest.main()
