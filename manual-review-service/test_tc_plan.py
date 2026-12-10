import base64
import os
import unittest
from unittest import mock

import tc_plan as tp

JPEG = base64.b64encode(b'\xff\xd8' + b'0' * 100).decode()


def body(**extra):
    return {'product': 'TOXFENCE', 'feature': {'featurePath': ['TOXFENCE', 'Settings', '프로필 관리', '프로필 정보 수정'],
                                               'functionName': '프로필 정보 수정', 'description': '이름·부서를 수정', 'prerequisite': '선행 TC TC-040-001 통과'},
            'screen': {'url': 'https://gs.example.test/setting/profile', 'menuPath': ['Settings', '프로필 관리'], 'bodyText': '프로필 정보 이름 부서 수정', 'image': JPEG},
            'cases': [{'tcId': 'TC-041-001', 'ruleId': 'CRUD-01', 'scenario': '수정', 'inputs': '', 'expectedResult': '반영'},
                      {'tcId': 'TC-041-006', 'ruleId': 'CRUD-06', 'scenario': '업로드', 'inputs': '', 'expectedResult': ''}], **extra}


class TcPlanTest(unittest.TestCase):
    def test_input_is_trimmed_and_screen_goes_before_cases(self):
        request = tp.clean(body(feature={'functionName': 'x' * 500, 'featurePath': ['a'] * 9}))
        self.assertEqual(len(request['feature']['functionName']), 200)
        self.assertEqual(len(request['feature']['featurePath']), 6)
        self.assertEqual([b['type'] for b in tp.content(request)], ['text', 'text', 'image', 'text'])
        bad = tp.clean(body(screen={'image': 'bm90LWpwZWc='}))
        self.assertIsNone(bad['screen']['image'])
        self.assertIn('수집 화면을 찾지 못했습니다', tp.content(bad)[1]['text'])

    def test_rejects_unusable_input(self):
        for value in ({}, body(cases=[]), body(cases=[{'tcId': 'A'}, {'tcId': 'A'}]), body(cases=[{'tcId': ''}]), body(cases=[{'tcId': str(i)} for i in range(41)])):
            with self.assertRaises(tp.PlanInputError):
                tp.clean(value)

    def test_one_decision_per_tc_and_fields_only_where_they_belong(self):
        request = tp.clean(body())
        answers = tp.decisions(request, {'decisions': [
            {'tcId': 'TC-041-006', 'decision': 'NOT_APPLICABLE', 'reason': '업로드 칸 없음', 'evidence': '프로필 화면에 파일 칸이 없음',
             'steps': ['x'], 'check': 'y', 'missing': ['z']},
            {'tcId': 'TC-999', 'decision': 'MANUAL', 'reason': '', 'evidence': '', 'steps': [], 'check': '', 'missing': []},
            {'tcId': 'TC-041-001', 'decision': 'DEFECT', 'reason': '', 'evidence': '', 'steps': [], 'check': '', 'missing': []}]})
        self.assertEqual([a['tcId'] for a in answers], ['TC-041-001', 'TC-041-006'])
        self.assertEqual((answers[0]['decision'], answers[0]['answered']), ('EXECUTE', False), 'unanswered TC keeps the existing executor')
        self.assertEqual(answers[1]['decision'], 'NOT_APPLICABLE')
        self.assertEqual((answers[1]['steps'], answers[1]['check'], answers[1]['missing']), ([], '', []))

    def test_payment_and_other_irreversible_actions_are_manual_whatever_the_model_says(self):
        execute = {'decisions': [{'tcId': 'TC-041-001', 'decision': 'EXECUTE', 'reason': '화면에 있음', 'evidence': '', 'steps': ['결제'], 'check': 'c', 'missing': []}]}
        for name, scenario, expected in (('추가 이용 횟수 충전 결제', '결제 수행', 'MANUAL'), ('프로필 정보 수정', '회원 탈퇴', 'MANUAL'),
                                         ('결제 내역 조회', '결제 내역 조회', 'EXECUTE'), ('프로필 정보 수정', '수정', 'EXECUTE')):
            request = tp.clean(body())
            request['feature']['functionName'] = name
            request['cases'][0]['scenario'] = scenario
            answer = tp.decisions(request, execute)[0]
            with self.subTest(name=name, scenario=scenario):
                self.assertEqual(answer['decision'], expected)
                if expected == 'MANUAL':
                    self.assertEqual((answer['steps'], answer['guarded']), ([], True))

    def test_plan_uses_the_tc_plan_tier(self):
        for name in ('CLAUDE_USE_TC_PLAN', 'MANUAL_REVIEW_CLAUDE_MODE'):
            os.environ.pop(name, None)
        result = tp.plan(body())
        self.assertEqual(result['model'], 'claude-opus-5-5')
        self.assertEqual(len(result['decisions']), 2)
        self.assertEqual(result['promptVersion'], tp.PROMPT_VERSION)


if __name__ == '__main__':
    unittest.main()
