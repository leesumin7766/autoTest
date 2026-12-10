import os
import unittest
from unittest import mock

from fastapi.testclient import TestClient

import app
import regression as rg

REPORT = """2차 결함리포트
D-001 [매뉴얼] 3.2 로그인: "비밀번호를 입려하세요" 오탈자. 업체 응답: 수정 완료
D-002 [프로그램] 저장 버튼을 눌러도 저장되지 않음. 업체 응답: 다음 패치에 수정
D-003 [매뉴얼] 4.1 내보내기 절차에 파일 형식 설명 누락. 업체 응답: 수정 완료
D-004 [불일치] 매뉴얼은 '저장 후 목록으로 이동'이라 하나 화면은 그대로 머무름. 업체 응답: 매뉴얼 수정
"""
OLD = [{'blockId': '1', 'text': '3.2 로그인'}, {'blockId': '2', 'text': '비밀번호를 입려하세요.'},
       {'blockId': '3', 'text': '4.1 내보내기: 내보내기 버튼을 누릅니다.'}, {'blockId': '4', 'text': '저장 후 목록으로 이동합니다.'}]
NEW = [{'blockId': 'a', 'text': '3.2 로그인'}, {'blockId': 'b', 'text': '비밀번호를 입려하세요.'},
       {'blockId': 'c', 'text': '4.1 내보내기: 내보내기 버튼을 누르면 CSV 또는 XLSX 파일로 저장됩니다.'},
       {'blockId': 'd', 'text': '저장 후 같은 화면에 머무릅니다.'}, {'blockId': 'e', 'text': '5. 문의처: 고객센타'}]
DEFECTS = [
    {'defectId': 'D-001', 'target': 'MANUAL', 'documentQuote': '비밀번호를 입려하세요', 'vendorStatus': 'FIXED'},
    {'defectId': 'D-002', 'target': 'PROGRAM', 'description': '저장 안 됨', 'vendorStatus': 'WILL_FIX'},
    {'defectId': 'D-003', 'target': 'MANUAL', 'description': '파일 형식 설명 누락', 'vendorStatus': 'FIXED'},
    {'defectId': 'D-004', 'target': 'MISMATCH', 'documentQuote': '저장 후 목록으로 이동', 'vendorStatus': 'FIXED'}]


def claude(data):
    return mock.patch('regression.cc.structured_call', return_value={'data': data, 'usage': {'input': 1}, 'model': 'claude-opus-5-5'})


class ReportTest(unittest.TestCase):
    def test_report_split_keeps_only_report_facts(self):
        out = {'defects': [
            {'defectId': 'D-001', 'target': 'MANUAL', 'location': '3.2', 'title': '오탈자', 'description': '', 'expected': '입력하세요',
             'steps': [], 'severity': '', 'documentQuote': '비밀번호를 입려하세요', 'reportQuote': 'D-001 [매뉴얼] 3.2 로그인',
             'vendorStatus': 'FIXED', 'vendorResponse': '수정 완료'},
            {'defectId': 'D-001', 'target': 'MANUAL', 'location': '', 'title': '중복', 'description': '', 'expected': '', 'steps': [],
             'severity': '', 'documentQuote': '', 'reportQuote': '', 'vendorStatus': 'FIXED', 'vendorResponse': ''},
            {'defectId': '', 'target': 'WEIRD', 'location': '', 'title': '번호 없음', 'description': '', 'expected': '', 'steps': [' '],
             'severity': '', 'documentQuote': '', 'reportQuote': '리포트에 없는 문장', 'vendorStatus': 'MAYBE', 'vendorResponse': ''}]}
        with claude(out) as call:
            result = rg.parse_report({'text': REPORT, 'round': 2, 'filename': '2차.docx'})
        self.assertEqual(call.call_args.kwargs['use'], 'regression')
        self.assertEqual([d['defectId'] for d in result['defects']], ['D-001', 'NO-3'])
        self.assertEqual(result['droppedCount'], 1)
        first, second = result['defects']
        self.assertEqual((first['round'], first['reportQuote']), (2, 'D-001 [매뉴얼] 3.2 로그인'))
        self.assertEqual((second['target'], second['vendorStatus'], second['reportQuote'], second['steps']), ('UNKNOWN', 'NO_RESPONSE', '', []))

    def test_report_input_is_checked_before_any_call(self):
        with claude({}) as call:
            for body in ({}, {'text': ' '}, {'text': 'x', 'round': 0}, {'text': 'x' * (rg.MAX_REPORT_CHARS + 1)}):
                with self.assertRaises(rg.RegressionInputError):
                    rg.parse_report(body)
        call.assert_not_called()


class DocumentCheckTest(unittest.TestCase):
    def body(self, **extra):
        return {'role': 'MANUAL', 'oldBlocks': OLD, 'newBlocks': NEW, 'defects': DEFECTS, **extra}

    def test_diff_matches_paragraphs_ignoring_spaces(self):
        ops = rg.diff_blocks(OLD, [dict(NEW[0], text=' 3.2   로그인 ')] + NEW[1:])
        self.assertEqual(ops[0], {'op': 'SAME', 'old': ['1', '2'], 'new': ['a', 'b']})
        self.assertEqual(rg._changed_new_ids(ops), ['c', 'd', 'e'])

    def test_code_settles_untouched_and_other_artifact_defects(self):
        settled, ask = rg.triage(rg.clean_check(self.body()))
        self.assertEqual({s['defectId']: (s['verdict'], s['source']) for s in settled},
                         {'D-001': ('NOT_FIXED', 'CODE'), 'D-002': ('PENDING_PATCH', 'CODE')})
        self.assertEqual(settled[0]['evidenceBlockId'], 'b')
        self.assertEqual([d['defectId'] for d in ask], ['D-003', 'D-004'])

    def test_claude_gets_only_open_defects_and_unverified_evidence_becomes_unsure(self):
        out = {'checks': [
            {'defectId': 'D-003', 'verdict': 'FIXED', 'reason': '형식 추가', 'evidenceBlockId': 'c', 'evidenceQuote': 'CSV 또는 XLSX 파일로 저장됩니다'},
            {'defectId': 'D-004', 'verdict': 'FIXED', 'reason': '바뀜', 'evidenceBlockId': 'd', 'evidenceQuote': '지어낸 문장'},
            {'defectId': 'D-001', 'verdict': 'FIXED', 'reason': '요청 안 한 결함', 'evidenceBlockId': 'b', 'evidenceQuote': '비밀번호'}],
            'newCandidates': [{'blockId': 'e', 'quote': '고객센타', 'problem': '오탈자(고객센터)', 'suggestion': '고객센터'},
                              {'blockId': 'a', 'quote': '3.2 로그인', 'problem': '바뀌지 않은 문단', 'suggestion': ''},
                              {'blockId': 'e', 'quote': '없는 인용', 'problem': 'x', 'suggestion': ''}]}
        with claude(out) as call:
            result = rg.check_document(self.body())
        sent = call.call_args.args[1][1]['text']
        self.assertIn('D-003', sent)
        self.assertIn('D-004', sent)
        self.assertNotIn('D-001', sent)
        self.assertNotIn('D-002', sent)
        self.assertIn('[a] 3.2 로그인', call.call_args.args[0][1])
        checks = {c['defectId']: c for c in result['checks']}
        self.assertEqual([c['defectId'] for c in result['checks']], ['D-001', 'D-002', 'D-003', 'D-004'])
        self.assertEqual((checks['D-001']['verdict'], checks['D-001']['source']), ('NOT_FIXED', 'CODE'))
        self.assertEqual((checks['D-003']['verdict'], checks['D-003']['evidenceBlockId']), ('FIXED', 'c'))
        self.assertEqual((checks['D-004']['verdict'], checks['D-004']['evidenceQuote']), ('UNSURE', ''))
        self.assertTrue(checks['D-004']['programCheckNeeded'])
        self.assertEqual([c['blockId'] for c in result['newCandidates']], ['e'])
        self.assertEqual(result['diff']['summary'], {'SAME': 2, 'CHANGED': 3, 'ADDED': 0, 'REMOVED': 0})

    def test_missing_answer_is_unsure_and_nothing_to_ask_skips_claude(self):
        with claude({'checks': [], 'newCandidates': []}):
            result = rg.check_document(self.body())
        self.assertEqual({c['defectId']: c['verdict'] for c in result['checks'] if c['source'] == 'CLAUDE'}, {'D-003': 'UNSURE', 'D-004': 'UNSURE'})
        with claude({}) as call:
            result = rg.check_document({'role': 'MANUAL', 'newBlocks': NEW, 'defects': DEFECTS[:2]})
        call.assert_not_called()
        self.assertEqual([c['verdict'] for c in result['checks']], ['NOT_FIXED', 'PENDING_PATCH'])
        self.assertIsNone(result['model'])

    def test_document_check_input_errors(self):
        for body in ({'role': 'PROGRAM', 'newBlocks': NEW}, {'role': 'MANUAL', 'newBlocks': []},
                     {'role': 'MANUAL', 'newBlocks': [NEW[0], NEW[0]]},
                     {'role': 'MANUAL', 'newBlocks': NEW, 'defects': [DEFECTS[0], DEFECTS[0]]}):
            with self.assertRaises(rg.RegressionInputError):
                rg.clean_check(body)


class RegressionApiTest(unittest.TestCase):
    def setUp(self):
        self.env = mock.patch.dict(os.environ, {'PRODUCT_DESCRIPTION_INTERNAL_TOKEN': 'test-token'})
        self.env.start()
        self.client = TestClient(app.app)
        self.headers = {'X-Internal-Token': 'test-token'}

    def tearDown(self):
        self.env.stop()

    def test_routes_need_token_and_map_errors(self):
        self.assertEqual(403, self.client.post('/regression/reports', json={'text': 'x'}).status_code)
        self.assertEqual(422, self.client.post('/regression/reports', headers=self.headers, json={}).status_code)
        with mock.patch('regression.cc.structured_call', side_effect=rg.cc.ClaudeRateLimit()):
            response = self.client.post('/regression/document-checks', headers=self.headers,
                                        json={'role': 'MANUAL', 'newBlocks': NEW, 'defects': DEFECTS[2:3]})
        self.assertEqual((429, 'CLAUDE_RATE_LIMIT'), (response.status_code, response.json()['detail']))
        with claude({'checks': [], 'newCandidates': []}):
            response = self.client.post('/regression/document-checks', headers=self.headers,
                                        json={'role': 'MANUAL', 'newBlocks': NEW, 'defects': DEFECTS[:1]})
        self.assertEqual((200, 'NOT_FIXED'), (response.status_code, response.json()['checks'][0]['verdict']))


if __name__ == '__main__':
    unittest.main()
