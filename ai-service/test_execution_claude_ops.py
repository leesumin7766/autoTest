"""Claude operations for TC execution: model tiers, SDK error codes, fatal stop and usage records."""
import json
import os
import unittest
from types import SimpleNamespace
from unittest import mock

import anthropic
import httpx2

import execution_llm
import test_execution
from test_execution import Execute, execute_feature, plan_with_qwen, pending

CLAUDE_ENV = {'EXECUTION_PLANNER_PROVIDER': 'claude', 'ANTHROPIC_API_KEY': 'test-key'}
PLAN = {'actions': [{'action': 'click', 'elementId': '0'}], 'decision': 'EXECUTE', 'phase': 'TEST',
        'missingInputs': [], 'explanation': '저장 클릭', 'conditions': []}
NEEDS = {**PLAN, 'actions': [], 'decision': 'NEEDS_INPUT', 'missingInputs': ['파일']}


def reply(body, model='claude-opus-5-5', usage=(1000, 200, 0, 0)):
    return SimpleNamespace(stop_reason='end_turn', model=model,
                           content=[SimpleNamespace(type='text', text=json.dumps(body, ensure_ascii=False))],
                           usage=SimpleNamespace(input_tokens=usage[0], output_tokens=usage[1],
                                                 cache_read_input_tokens=usage[2], cache_creation_input_tokens=usage[3]))


class Scripted:
    """Answers by model name; records every request."""
    def __init__(self, answers):
        self.answers, self.calls = answers, []

    async def create(self, **kwargs):
        self.calls.append(kwargs)
        answer = self.answers[kwargs['model']]
        if isinstance(answer, Exception):
            raise answer
        return reply(answer, kwargs['model'])


class FakeClient:
    def __init__(self, answers):
        self.messages = Scripted(answers)
        self.beta = SimpleNamespace(messages=self.messages)


def payload(steps=('저장 버튼을 누른다',), feedback=''):
    case = {'id': 'c1', 'expectedResult': '저장 완료가 표시된다', 'inputs': ''}
    if steps:
        case['executionPlan'] = {'testPlan': {'steps': list(steps), 'check': '저장 완료 문구'}}
    return {'featurePath': ['제품', '저장'], 'cases': [case], 'requirements': ['저장 완료가 표시된다'],
            'executionProgress': {'feedback': feedback}, 'observation': {'elements': [{'id': '0', 'name': '저장'}]}}


def api_error(cls, status, message):
    request = httpx2.Request('POST', 'https://api.anthropic.com/v1/messages')
    return cls(message, response=httpx2.Response(status, request=request), body={'error': {'message': message}})


class TierTests(unittest.IsolatedAsyncioTestCase):
    def tearDown(self):
        execution_llm.set_claude_client(None)

    async def run_plan(self, answers, env, **kwargs):
        fake = FakeClient(answers)
        execution_llm.set_claude_client(fake)
        with mock.patch.dict(os.environ, {**CLAUDE_ENV, **env}):
            plan = await plan_with_qwen(payload(**kwargs))
        return plan, [call['model'] for call in fake.messages.calls], fake.messages.calls

    async def test_without_step_model_every_round_uses_lead(self):
        _, models, _ = await self.run_plan({'claude-opus-5-5': PLAN}, {})
        self.assertEqual(['claude-opus-5-5'], models)

    async def test_step_model_follows_prepared_plan_without_fallbacks_for_haiku(self):
        plan, models, calls = await self.run_plan({'claude-haiku-5-5': PLAN}, {'EXECUTION_CLAUDE_STEP_MODEL': 'claude-haiku-5-5'})
        self.assertEqual('click', plan.actions[0].action)
        self.assertEqual(['claude-haiku-5-5'], models)
        self.assertNotIn('fallbacks', calls[0]); self.assertNotIn('betas', calls[0])
        self.assertEqual('medium', calls[0]['output_config']['effort'])

    async def test_lead_model_when_no_prepared_plan_or_after_rejection(self):
        env = {'EXECUTION_CLAUDE_STEP_MODEL': 'claude-haiku-5-5'}
        _, models, _ = await self.run_plan({'claude-opus-5-5': PLAN}, env, steps=())
        self.assertEqual(['claude-opus-5-5'], models)
        _, models, _ = await self.run_plan({'claude-opus-5-5': PLAN}, env, feedback='FINISH was rejected')
        self.assertEqual(['claude-opus-5-5'], models)

    async def test_step_model_needs_input_is_rechecked_by_lead(self):
        plan, models, calls = await self.run_plan({'claude-haiku-5-5': NEEDS, 'claude-opus-5-5': PLAN},
                                                  {'EXECUTION_CLAUDE_STEP_MODEL': 'claude-haiku-5-5'})
        self.assertEqual(['claude-haiku-5-5', 'claude-opus-5-5'], models)
        self.assertEqual('EXECUTE', plan.decision)
        self.assertEqual('default', calls[1]['fallbacks'])

    async def test_step_model_invalid_answer_goes_to_lead(self):
        broken = {**PLAN, 'actions': [{'action': 'click', 'elementId': '0'}] * 2}
        plan, models, _ = await self.run_plan({'claude-haiku-5-5': broken, 'claude-opus-5-5': PLAN},
                                              {'EXECUTION_CLAUDE_STEP_MODEL': 'claude-haiku-5-5'})
        self.assertEqual(['claude-haiku-5-5', 'claude-opus-5-5'], models)
        self.assertEqual(1, len(plan.actions))

    def test_step_model_is_off_for_ollama_or_same_as_lead(self):
        with mock.patch.dict(os.environ, {'EXECUTION_PLANNER_PROVIDER': 'ollama', 'EXECUTION_CLAUDE_STEP_MODEL': 'claude-haiku-5-5'}):
            self.assertEqual('', execution_llm.step_model())
        with mock.patch.dict(os.environ, {**CLAUDE_ENV, 'EXECUTION_CLAUDE_STEP_MODEL': 'claude-opus-5-5'}):
            self.assertEqual('', execution_llm.step_model())


class ErrorCodeTests(unittest.IsolatedAsyncioTestCase):
    def tearDown(self):
        execution_llm.set_claude_client(None)

    def test_sdk_errors_map_to_execution_codes(self):
        cases = [(api_error(anthropic.BadRequestError, 400, 'Your credit balance is too low to access the API'), 'EXECUTION_CLAUDE_CREDIT_EXHAUSTED'),
                 (api_error(anthropic.BadRequestError, 400, 'prompt is too long: 2000000 tokens'), 'EXECUTION_CLAUDE_INPUT_TOO_LARGE'),
                 (api_error(anthropic.BadRequestError, 400, 'invalid model'), 'EXECUTION_CLAUDE_BAD_REQUEST'),
                 (api_error(anthropic.AuthenticationError, 401, 'invalid x-api-key'), 'EXECUTION_CLAUDE_AUTH'),
                 (api_error(anthropic.PermissionDeniedError, 403, 'denied'), 'EXECUTION_CLAUDE_AUTH'),
                 (api_error(anthropic.RateLimitError, 429, 'slow down'), 'EXECUTION_CLAUDE_RATE_LIMIT'),
                 (api_error(anthropic.InternalServerError, 529, 'overloaded'), 'EXECUTION_CLAUDE_UNAVAILABLE'),
                 (anthropic.APIConnectionError(request=httpx2.Request('POST', 'https://api.anthropic.com')), 'EXECUTION_CLAUDE_UNAVAILABLE'),
                 (ValueError('x'), None)]
        for error, code in cases:
            self.assertEqual(code, execution_llm.claude_error_code(error), type(error).__name__)

    async def test_planner_raises_code_without_provider_text(self):
        execution_llm.set_claude_client(FakeClient({'claude-opus-5-5': api_error(anthropic.BadRequestError, 400, 'Your credit balance is too low')}))
        with mock.patch.dict(os.environ, CLAUDE_ENV):
            with self.assertRaises(RuntimeError) as raised:
                await plan_with_qwen(payload())
        self.assertEqual('EXECUTION_CLAUDE_CREDIT_EXHAUSTED', str(raised.exception))
        self.assertIn('크레딧', pending([{'id': 'c1'}], 'EXECUTION_CLAUDE_CREDIT_EXHAUSTED')[0]['reason'])


class FeatureTests(unittest.IsolatedAsyncioTestCase):
    def request(self, count=3):
        return Execute(runId='run', attempt='a', targetUrl='http://fixture.local', featureId='f', featurePath=['기능'],
                       cases=[{'id': f'c{i}', 'ruleId': 'FEATURE-01', 'expectedResult': '완료'} for i in range(count)])

    async def test_fatal_claude_error_stops_remaining_cases(self):
        seen = []

        async def fake_case(request, *args, **kwargs):
            seen.append(request.cases[0]['id'])
            return {'items': pending(request.cases, 'EXECUTION_CLAUDE_CREDIT_EXHAUSTED'), 'evidence': [], 'plans': []}

        async def no_preflight(tc, selector):
            return None
        with mock.patch.object(test_execution, '_execute_case', fake_case), mock.patch.object(test_execution, 'preflight', no_preflight):
            result = await execute_feature(self.request())
        self.assertEqual(['c0'], seen)
        self.assertEqual(['EXECUTION_CLAUDE_CREDIT_EXHAUSTED'] * 3, [item['reasonCode'] for item in result['items']])
        self.assertEqual({'ERROR'}, {item['executionStatus'] for item in result['items']})

    async def test_rate_limit_does_not_stop_remaining_cases(self):
        seen = []

        async def fake_case(request, *args, **kwargs):
            seen.append(request.cases[0]['id'])
            return {'items': pending(request.cases, 'EXECUTION_CLAUDE_RATE_LIMIT'), 'evidence': [], 'plans': []}

        async def no_preflight(tc, selector):
            return None
        with mock.patch.object(test_execution, '_execute_case', fake_case), mock.patch.object(test_execution, 'preflight', no_preflight):
            await execute_feature(self.request())
        self.assertEqual(['c0', 'c1', 'c2'], seen)

    async def test_usage_is_attached_per_case(self):
        async def fake_case(request, *args, **kwargs):
            execution_llm._record('planner', 'claude-opus-5-5', 'claude', 1000, 200)
            execution_llm._record('judge', 'claude-opus-5-5', 'claude', 2000, 100, 1000)
            return {'items': [{'caseId': request.cases[0]['id'], 'executionStatus': 'COMPLETED', 'evidenceIds': []}], 'evidence': [], 'plans': []}

        async def no_preflight(tc, selector):
            return None
        with mock.patch.object(test_execution, '_execute_case', fake_case), mock.patch.object(test_execution, 'preflight', no_preflight):
            result = await execute_feature(self.request(2))
        usage = result['items'][1]['llmUsage']
        self.assertEqual(2, usage['calls'])  # The second case does not inherit the first case's calls.
        self.assertEqual(4000, usage['inputTokens']); self.assertEqual(300, usage['outputTokens'])
        # (1000*4 + 2000*4 + 1000*0.2 + 300*20) / 1e6
        self.assertAlmostEqual(0.0182, usage['estimatedCostUsd'])


class UsageTests(unittest.TestCase):
    def test_unknown_model_has_no_cost_and_ollama_is_free(self):
        self.assertIsNone(execution_llm.usage_summary([]))
        calls = [{'purpose': 'planner', 'provider': 'ollama', 'model': 'qwen3:8b', 'input': 10, 'output': 5, 'cacheRead': 0, 'cacheWrite': 0}]
        self.assertEqual(0.0, execution_llm.usage_summary(calls)['estimatedCostUsd'])
        calls.append({**calls[0], 'provider': 'claude', 'model': 'claude-unknown'})
        self.assertIsNone(execution_llm.usage_summary(calls)['estimatedCostUsd'])


if __name__ == '__main__':
    unittest.main()
