import json
import os
import unittest
from types import SimpleNamespace
from unittest import mock

import httpx
import execution_judge
import execution_llm
from execution_judge import CLAUDE_JUDGE_INSTRUCTIONS, judge_questions, judge_with_claude, judge_with_jev, verified_answers
from test_execution import Execute, Plan, execute_feature, judgments, resolve_judges

CASE = {'id': 'tc', 'scenario': '저장', 'expectedResult': '저장 완료 표시',
        'conditionAssessments': [{'conditionId': 'C1', 'requirementQuote': '저장 완료 표시', 'method': 'SEMANTIC', 'expected': '저장 완료 표시'}]}
EVIDENCE = [{'id': 'observation-0', 'kind': 'BROWSER_OBSERVATION', 'text': '저장 전'},
            {'id': 'actions-0', 'kind': 'BROWSER_ACTIONS', 'records': [{'action': 'click', 'status': 'COMPLETED'}]},
            {'id': 'final', 'kind': 'BROWSER_OBSERVATION', 'text': '저장 완료'}]


def answer(choice, confidence=.97, ids=('final',)):
    return {'choice': choice, 'confidence': confidence, 'evidenceIds': list(ids), 'reason': '근거'}


class FakeSyncMessages:
    def __init__(self, text):
        self.text, self.calls = text, []

    def create(self, **kwargs):
        self.calls.append(kwargs)
        return SimpleNamespace(stop_reason='end_turn', model=kwargs['model'], usage=None,
                               content=[SimpleNamespace(type='text', text=self.text)])


class ClaudeJudgeTests(unittest.TestCase):
    def tearDown(self):
        execution_llm.set_claude_client(None, None)

    def test_uncited_unknown_or_invalid_affirmative_answers_fail_closed(self):
        questions = judge_questions([CASE], ['기능'])
        raw = {'case_0': answer('P', ids=()), 'scope_0': answer('YES', ids=('invented',)),
               'coverage_0': answer('COMPLETE', confidence=1.4), 'condition_0_0': answer('MAYBE')}
        result = verified_answers(raw, questions, {e['id'] for e in EVIDENCE})
        self.assertEqual({'case_0': 'INSUFFICIENT', 'scope_0': 'UNKNOWN', 'coverage_0': 'PARTIAL', 'condition_0_0': 'UNKNOWN'},
                         {key: value['choice'] for key, value in result.items()})
        self.assertTrue(all(value['confidence'] == 0 for value in result.values()))
        self.assertEqual('UNSUPPORTED_CITATION', result['case_0']['downgradeReason'])
        self.assertEqual('INVALID_ANSWER', result['coverage_0']['downgradeReason'])

    def test_cited_answers_and_uncertain_answers_are_kept(self):
        questions = judge_questions([CASE], ['기능'])
        raw = {'case_0': answer('F'), 'scope_0': answer('YES', ids=('observation-0', 'final')),
               'coverage_0': answer('PARTIAL', ids=()), 'condition_0_0': answer('FAIL')}
        result = verified_answers(raw, questions, {e['id'] for e in EVIDENCE})
        self.assertEqual(('F', .97), (result['case_0']['choice'], result['case_0']['confidence']))
        self.assertEqual('PARTIAL', result['coverage_0']['choice'])
        self.assertNotIn('downgradeReason', result['scope_0'])

    def test_claude_judge_request_uses_same_questions_fresh_context_and_high_effort(self):
        reply = {'case_0': answer('P'), 'scope_0': answer('YES'), 'coverage_0': answer('COMPLETE'), 'condition_0_0': answer('PASS')}
        fake = SimpleNamespace(messages=FakeSyncMessages(json.dumps(reply)), beta=SimpleNamespace(messages=FakeSyncMessages(json.dumps(reply))))
        execution_llm.set_claude_client(None, fake)
        with mock.patch.dict(os.environ, {'EXECUTION_CLAUDE_FALLBACKS': 'off'}):
            result = judge_with_claude([CASE], EVIDENCE, ['기능'])
        call = fake.messages.calls[0]
        self.assertEqual((CLAUDE_JUDGE_INSTRUCTIONS, 'claude-opus-5-5', 'high'), (call['system'], call['model'], call['output_config']['effort']))
        schema = call['output_config']['format']['schema']
        self.assertEqual({'case_0', 'scope_0', 'coverage_0', 'condition_0_0'}, set(schema['required']))
        self.assertEqual(['P', 'F', 'N_A', 'INSUFFICIENT'], schema['properties']['case_0']['properties']['choice']['enum'])
        payload = json.loads(call['messages'][0]['content'])
        self.assertEqual({'featurePath', 'cases', 'evidence', 'questions'}, set(payload))
        self.assertEqual('P', result['case_0']['choice'])

    def test_missing_key_and_refusal_fail_closed(self):
        with mock.patch.dict(os.environ, {'ANTHROPIC_API_KEY': '', 'ANTHROPIC_AUTH_TOKEN': ''}), self.assertRaisesRegex(RuntimeError, 'EXECUTION_JUDGE_NOT_CONFIGURED'):
            judge_with_claude([CASE], EVIDENCE, ['기능'])
        refusing = SimpleNamespace(create=lambda **_: SimpleNamespace(stop_reason='refusal', content=[], usage=None))
        execution_llm.set_claude_client(None, SimpleNamespace(messages=refusing, beta=SimpleNamespace(messages=refusing)))
        with self.assertRaisesRegex(RuntimeError, 'EXECUTION_JUDGE_REFUSED'):
            judge_with_claude([CASE], EVIDENCE, ['기능'])

    def test_judge_selection_and_labels(self):
        with mock.patch.dict(os.environ, {'EXECUTION_JUDGE_PROVIDER': '', 'EXECUTION_JUDGE_SHADOW': ''}):
            self.assertEqual((judge_with_jev, 'JEV', None, None), resolve_judges())
        with mock.patch.dict(os.environ, {'EXECUTION_JUDGE_PROVIDER': 'claude', 'EXECUTION_JUDGE_SHADOW': 'jev'}):
            self.assertEqual((judge_with_claude, 'CLAUDE', judge_with_jev, 'JEV'), resolve_judges())
        with mock.patch.dict(os.environ, {'EXECUTION_JUDGE_PROVIDER': 'jev', 'EXECUTION_JUDGE_SHADOW': 'jev'}):
            self.assertIsNone(resolve_judges()[2])
        custom = lambda *_: {}
        with mock.patch.dict(os.environ, {'EXECUTION_JUDGE_PROVIDER': 'claude', 'EXECUTION_JUDGE_SHADOW': 'claude'}):
            self.assertEqual((custom, 'JEV', None, None), resolve_judges(custom))
        custom.judge_name = 'CLAUDE'
        self.assertEqual('CLAUDE', resolve_judges(custom)[1])
        item = judgments([CASE], {'case_0': {'choice': 'INSUFFICIENT', 'confidence': 1}}, ['final'], judge_name='CLAUDE')[0]
        self.assertEqual('CLAUDE', item['judgedBy']); self.assertIn('Claude', item['reason'])


class ShadowJudgeTests(unittest.IsolatedAsyncioTestCase):
    def request(self):
        return Execute(runId='run', attempt='a', targetUrl='http://fixture.local', featureId='f', featurePath=['기능'],
                       cases=[{'id': 'tc', 'scenario': '저장', 'expectedResult': '저장 완료 표시'}])

    def transport(self):
        def handle(req):
            if req.url.path.endswith('/open'):
                return httpx.Response(200, json={'sessionId': 's', 'observation': {'text': '저장 화면', 'elements': [{'id': '0', 'name': '저장'}]}})
            if req.url.path.endswith('/step'):
                return httpx.Response(200, json={'records': [{'status': 'COMPLETED', 'action': 'click'}], 'observation': {'text': '처리됨', 'elements': []}})
            return httpx.Response(200, json={})
        return httpx.MockTransport(handle)

    async def planner(self, payload):
        done = bool(payload['previousActions'])
        return Plan(actions=[] if done else [{'action': 'click', 'elementId': '0'}], decision='FINISH' if done else 'EXECUTE', phase='TEST',
                    missingInputs=[], explanation='저장', conditions=[{'requirementQuote': '저장 완료 표시', 'method': 'SEMANTIC', 'expected': '저장 완료 표시'}])

    async def test_shadow_is_recorded_without_changing_the_decisive_verdict(self):
        decisive = lambda *_: {'case_0': {'choice': 'INSUFFICIENT', 'confidence': .99}}
        def shadow(cases, evidence, path):
            self.assertNotIn('plans', json.dumps(evidence, ensure_ascii=False))
            return {'case_0': {'choice': 'F', 'confidence': .99}, 'scope_0': {'choice': 'YES', 'confidence': .99}}
        result = await execute_feature(self.request(), self.planner, decisive, self.transport(), False, shadow_judge=shadow)
        item = result['items'][0]
        self.assertIsNone(item['result']); self.assertFalse(item['defectCandidate'])
        self.assertEqual(('F', 'JEV', True), (item['shadowJudgment']['result'], item['shadowJudgment']['judgedBy'], item['shadowJudgment']['defectCandidate']))

    async def test_shadow_failure_is_recorded_and_ignored(self):
        decisive = lambda *_: {'case_0': {'choice': 'F', 'confidence': .99}, 'scope_0': {'choice': 'YES', 'confidence': .99}}
        def broken(*_):
            raise RuntimeError('EXECUTION_JUDGE_REFUSED')
        result = await execute_feature(self.request(), self.planner, decisive, self.transport(), False, shadow_judge=broken)
        item = result['items'][0]
        self.assertEqual('F', item['result'])
        self.assertEqual({'judgedBy': 'JEV', 'error': 'EXECUTION_JUDGE_REFUSED'}, item['shadowJudgment'])


if __name__ == '__main__':
    unittest.main()
