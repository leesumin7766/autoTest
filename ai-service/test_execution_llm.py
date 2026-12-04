import json
import os
import unittest
from types import SimpleNamespace
from unittest import mock

import httpx
import execution_llm
from execution_selection import preflight, select_with_qwen
from initial_entry import plan_initial_entry
from login_execution import plan_saved_login
from test_execution import INSTRUCTIONS, Plan, capabilities, plan_with_qwen


def response(text, stop='end_turn'):
    return SimpleNamespace(stop_reason=stop, model='claude-opus-5-5', content=[
        SimpleNamespace(type='thinking', thinking=''), SimpleNamespace(type='text', text=text)],
        usage=SimpleNamespace(input_tokens=10, output_tokens=5, cache_read_input_tokens=0))


class FakeMessages:
    def __init__(self, reply):
        self.reply, self.calls = reply, []

    async def create(self, **kwargs):
        self.calls.append(kwargs)
        return self.reply


class FakeClient:
    def __init__(self, reply):
        self.messages = FakeMessages(reply)
        self.beta = SimpleNamespace(messages=FakeMessages(reply))


CLAUDE_ENV = {'EXECUTION_PLANNER_PROVIDER': 'claude', 'ANTHROPIC_API_KEY': 'test-key'}


def payload():
    return {'featurePath': ['제품', '저장'], 'cases': [{'id': 'c1', 'expectedResult': '저장 완료가 표시된다', 'inputs': ''}],
            'requirements': ['저장 완료가 표시된다'], 'observation': {'elements': [{'id': '0', 'name': '저장'}]}}


class ClaudeProviderTests(unittest.IsolatedAsyncioTestCase):
    def tearDown(self):
        execution_llm.set_claude_client(None)

    def test_schema_drops_unsupported_constraints_and_closes_objects(self):
        schema = execution_llm.claude_schema(Plan.model_json_schema())
        text = json.dumps(schema)
        for key in ('"maxItems"', '"maxLength"', '"minimum"', '"maximum"', '"default"'):
            self.assertNotIn(key, text)
        self.assertFalse(schema['additionalProperties'])
        for definition in schema['$defs'].values():
            if definition.get('type') == 'object':
                self.assertFalse(definition['additionalProperties'])
        self.assertIn('enum', schema['properties']['decision'])

    async def test_plan_uses_claude_structured_output_with_fallback_and_validates(self):
        plan = {'actions': [{'action': 'click', 'elementId': '0'}], 'decision': 'EXECUTE', 'phase': 'TEST',
                'missingInputs': [], 'explanation': '저장 클릭', 'conditions': []}
        fake = FakeClient(response(json.dumps(plan, ensure_ascii=False)))
        execution_llm.set_claude_client(fake)
        with mock.patch.dict(os.environ, CLAUDE_ENV):
            result = await plan_with_qwen(payload())
        self.assertEqual('click', result.actions[0].action)
        self.assertEqual([], fake.messages.calls)
        call = fake.beta.messages.calls[0]
        self.assertEqual('claude-opus-5-5', call['model']); self.assertEqual(INSTRUCTIONS, call['system'])
        self.assertEqual(['server-side-fallback-2026-07-01'], call['betas']); self.assertEqual('default', call['fallbacks'])
        self.assertEqual('medium', call['output_config']['effort'])
        self.assertEqual('json_schema', call['output_config']['format']['type'])
        enum = call['output_config']['format']['schema']['$defs']['Condition']['properties']['requirementQuote']['enum']
        self.assertIn('저장 완료가 표시된다', enum)
        self.assertNotIn('temperature', call); self.assertNotIn('thinking', call)

    async def test_plan_schema_violation_is_rejected_by_code(self):
        too_many = {'actions': [{'action': 'click', 'elementId': '0'}, {'action': 'click', 'elementId': '1'}], 'decision': 'EXECUTE',
                    'phase': 'TEST', 'missingInputs': [], 'explanation': 'x', 'conditions': []}
        execution_llm.set_claude_client(FakeClient(response(json.dumps(too_many))))
        with mock.patch.dict(os.environ, CLAUDE_ENV), self.assertRaises(Exception):
            await plan_with_qwen(payload())

    async def test_refusal_truncation_and_missing_key_fail_closed(self):
        for stop, code in (('refusal', 'EXECUTION_PLANNER_REFUSED'), ('max_tokens', 'EXECUTION_PLANNER_TRUNCATED')):
            execution_llm.set_claude_client(FakeClient(response('{}', stop)))
            with mock.patch.dict(os.environ, CLAUDE_ENV), self.assertRaisesRegex(RuntimeError, code):
                await plan_initial_entry({'atInitialUrl': False})
        execution_llm.set_claude_client(None)
        env = {'EXECUTION_PLANNER_PROVIDER': 'claude', 'ANTHROPIC_API_KEY': '', 'ANTHROPIC_AUTH_TOKEN': ''}
        with mock.patch.dict(os.environ, env), self.assertRaisesRegex(RuntimeError, 'EXECUTION_PLANNER_NOT_CONFIGURED'):
            await plan_saved_login({'savedAccountAvailable': True})

    async def test_fallbacks_off_uses_plain_endpoint_and_small_planners_work(self):
        fake = FakeClient(response('{"action":"LOGIN_SAVED_ACCOUNT"}'))
        execution_llm.set_claude_client(fake)
        with mock.patch.dict(os.environ, {**CLAUDE_ENV, 'EXECUTION_CLAUDE_FALLBACKS': 'off', 'EXECUTION_CLAUDE_MODEL': 'claude-sonnet-5-5'}):
            self.assertEqual('LOGIN_SAVED_ACCOUNT', await plan_saved_login({'savedAccountAvailable': True}))
        self.assertEqual([], fake.beta.messages.calls)
        self.assertEqual('claude-sonnet-5-5', fake.messages.calls[0]['model'])
        self.assertNotIn('fallbacks', fake.messages.calls[0])

    async def test_selection_labels_and_model_follow_provider(self):
        tc = {'id': 'c', 'ruleId': 'CRUD-06', 'scenario': '등록', 'scopeDescription': '삭제 기능',
              'executionPlan': {'selection': {'exclusionCandidate': True, 'requiredOperation': 'CREATE', 'scopeOperation': 'DELETE', 'scopeName': '사용자 삭제'}}}
        reply = {'decision': 'NOT_APPLICABLE', 'confidence': .99, 'scopeQuote': '사용자 삭제', 'reason': '삭제 기능'}
        execution_llm.set_claude_client(FakeClient(response(json.dumps(reply, ensure_ascii=False))))
        with mock.patch.dict(os.environ, CLAUDE_ENV):
            result = await preflight(tc, select_with_qwen)
        self.assertEqual('EXCLUDED', result['items'][0]['executionStatus'])
        self.assertEqual('CLAUDE_SELECTION', result['plans'][0]['planner'])
        self.assertEqual('claude-opus-5-5', result['items'][0]['selection']['model'])

    async def test_capabilities_report_claude_as_external_without_network(self):
        with mock.patch.dict(os.environ, CLAUDE_ENV):
            caps = await capabilities()
        self.assertEqual(('claude', 'claude-opus-5-5', True, True), (caps['planner'], caps['model'], caps['plannerAvailable'], caps['externalLlm']))
        with mock.patch.dict(os.environ, {'EXECUTION_PLANNER_PROVIDER': 'claude', 'ANTHROPIC_API_KEY': '', 'ANTHROPIC_AUTH_TOKEN': ''}):
            self.assertFalse((await capabilities())['plannerAvailable'])


class OllamaProviderTests(unittest.IsolatedAsyncioTestCase):
    async def test_default_provider_keeps_ollama_request_shape(self):
        seen = []

        def handler(request):
            seen.append(json.loads(request.content))
            return httpx.Response(200, json={'message': {'content': '{"action":"STOP"}'}})

        real = httpx.AsyncClient
        env = {'EXECUTION_PLANNER_PROVIDER': '', 'EXECUTION_QWEN_MODEL': 'qwen-test'}
        with mock.patch.dict(os.environ, env), mock.patch.object(execution_llm.httpx, 'AsyncClient',
                lambda **kw: real(transport=httpx.MockTransport(handler), **kw)):
            self.assertEqual('STOP', await plan_initial_entry({'atInitialUrl': False}))
            self.assertEqual('QWEN_INITIAL_ENTRY', execution_llm.label('_INITIAL_ENTRY'))
        body = seen[0]
        self.assertEqual(('qwen-test', False, False, '15m'), (body['model'], body['stream'], body['think'], body['keep_alive']))
        self.assertEqual({'temperature': 0, 'num_ctx': 2048, 'num_predict': 40}, body['options'])
        self.assertEqual(['RESET_SESSION', 'STOP'], body['format']['properties']['action']['enum'])


if __name__ == '__main__':
    unittest.main()
