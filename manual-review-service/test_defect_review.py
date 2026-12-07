"""Defect review tests (stage 5A): chunking, shared system blocks, grounding, batch failures, HTTP contract.

No network and no real SDK: real-mode paths patch claude_client functions; mock mode runs end to end.
"""
import json
import os
import subprocess
import tempfile
import unittest
from datetime import date
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from uuid import uuid4

from fastapi.testclient import TestClient

import app
import claude_client as cc
import defect_review as dr
import page_worker

TOKEN = 'test-token'
PAGE_TWO = 'Windows 10 Pro 지원 안내입니다. 설치 파일을 실행하세요.'
PAGE_THREE = 'PrintChaser 설명서 본문입니다.'
PAGES = [
    {'page': 2, 'blocks': [{'blockId': '2:0', 'text': PAGE_TWO, 'bbox': [1, 2, 3, 4]}]},
    {'page': 3, 'blocks': [{'blockId': '3:0', 'text': PAGE_THREE, 'bbox': None}]},
]
CONTEXT = {
    'summary': {'summaryId': 'sum-1', 'output': {'product': None}},
    'screens': {'menuJobId': 'menu-1', 'menuRevision': 2, 'crawlJobId': 'crawl-1',
                'nodes': [{'id': 'n1', 'kind': 'MENU', 'location': '설정 > 로그인', 'path': '설정>로그인'}],
                'pages': [{'id': 'pg1', 'url': 'https://example.test/login', 'title': '로그인 화면',
                           'text': '아이디 비밀번호 로그인'}],
                'rows': [{'rowId': 'r1', 'functionName': '로그인 기능', 'location': '설정', 'nodeIds': ['n1']}]},
    'execution': {'runId': 'run-1', 'items': [{'caseId': 'TC-1', 'featureId': 'F1', 'title': '로그인 시험',
                                              'steps': '로그인 버튼 클릭', 'expected': '성공', 'result': 'F',
                                              'actualResult': '실패 메시지', 'reason': ''}]},
}
ZERO = {'input': 0, 'cacheRead': 0, 'cacheWrite': 0, 'output': 0}


def body(checks=('TYPO',), pages=None, context=None):
    return {'jobId': str(uuid4()), 'attempt': 1, 'checks': list(checks),
            'pages': PAGES if pages is None else pages,
            'context': {'summary': {'summaryId': 'sum-1', 'output': {'product': None}}} if context is None else context}


def request(**changes):
    return app.DefectReviewRequest.model_validate(body(**changes))


def candidate(**changes):
    value = {'criterionId': 'D-DOC-03', 'targets': ['[사용자취급설명서 p.2]'], 'title': '목차 미제공',
             'description': '설명', 'documentEvidence': [{'page': 2, 'blockId': '2:0', 'quote': 'Windows 10 Pro 지원'}],
             'screenEvidence': [], 'executionEvidence': [], 'typo': None, 'coverage': '2쪽 확인',
             'uncertainty': ''}
    value.update(changes)
    return value


def verify(raw_candidates, checks=('DOC_CONTENT', 'DOC_MENU', 'DOC_EXECUTION', 'TYPO'), context=CONTEXT):
    return dr.verify_chunk({'candidates': raw_candidates}, PAGES, context, dr.criteria_scope(checks))


class ChunkingTest(unittest.TestCase):
    @staticmethod
    def page(number, size=1):
        return {'page': number, 'blocks': [{'blockId': f'{number}:0', 'text': 'a' * size, 'bbox': None}]}

    def test_pages_split_by_character_count(self):
        chunks = dr.plan_chunks([self.page(1, 25_000), self.page(2, 25_000), self.page(3, 1_000)])
        self.assertEqual([[1], [2, 3]], [[page['page'] for page in chunk] for chunk in chunks])

    def test_pages_split_at_twenty_pages(self):
        chunks = dr.plan_chunks([self.page(number) for number in range(1, 22)])
        self.assertEqual([20, 1], [len(chunk) for chunk in chunks])

    def test_oversized_page_is_a_chunk_of_its_own(self):
        chunks = dr.plan_chunks([self.page(1, 100), self.page(2, 50_000), self.page(3, 100)])
        self.assertEqual([[1], [2], [3]], [[page['page'] for page in chunk] for chunk in chunks])

    def test_custom_id_names_first_and_last_page(self):
        prepared = dr.plan(request(pages=[{'page': 2, 'blocks': []}, {'page': 3, 'blocks': []}]))
        self.assertEqual(['p2-3'], [chunk['customId'] for chunk in prepared['chunks']])


class RequestShapeTest(unittest.TestCase):
    def test_every_batch_request_shares_system_blocks_and_only_the_last_is_cached(self):
        pages = [{'page': 2, 'blocks': [{'blockId': '2:0', 'text': 'a' * 25_000}]},
                 {'page': 3, 'blocks': [{'blockId': '3:0', 'text': 'b' * 25_000}]}]
        prepared = dr.plan(request(pages=pages))
        self.assertEqual(2, len(prepared['requests']))
        systems = [params['system'] for _, params in prepared['requests']]
        self.assertEqual(systems[0], systems[1])
        self.assertNotIn('cache_control', systems[0][0])
        self.assertEqual(cc.CACHE_CONTROL, systems[0][-1]['cache_control'])
        for _, params in prepared['requests']:
            self.assertNotIn('fallbacks', params)
            self.assertNotIn('thinking', params)
            self.assertEqual('high', params['output_config']['effort'])
            self.assertEqual(32000, params['max_tokens'])

    def test_context_is_sorted_json_inside_its_tag(self):
        prepared = dr.plan(request(context=CONTEXT))
        system = prepared['requests'][0][1]['system'][-1]['text']
        self.assertTrue(system.startswith('<test-set-context>\n{"execution"'))
        self.assertIn('"summaryId": "sum-1"', system)

    def test_previous_decisions_sit_in_the_shared_system_block(self):
        previous = [{'criterionId': 'D-DOC-16', 'decision': 'DISMISSED', 'title': '오탈자 후보', 'quote': 'Windows 10 Pro 지원'}]
        prepared = dr.plan(request(context=dict(CONTEXT, previousDecisions=previous)))
        systems = [params['system'] for _, params in prepared['requests']]
        self.assertEqual(systems[0], systems[-1])
        self.assertIn('"previousDecisions": [{"criterionId": "D-DOC-16", "decision": "DISMISSED"', systems[0][-1]['text'])
        self.assertIn('previousDecisions', dr.INSTRUCTIONS)

    def test_missing_previous_decisions_default_to_an_empty_list(self):
        prepared = dr.plan(request(context=CONTEXT))
        self.assertIn('"previousDecisions": []', prepared['requests'][0][1]['system'][-1]['text'])

    def test_previous_decision_must_be_confirmed_or_dismissed(self):
        bad = dict(CONTEXT, previousDecisions=[{'criterionId': 'D-DOC-16', 'decision': 'MAYBE'}])
        with self.assertRaises(ValueError):
            request(context=bad)

    def test_oversized_context_is_refused_before_any_call(self):
        huge = dict(CONTEXT, summary={'summaryId': 'sum-1', 'output': {'text': 'x' * 600_001}})
        with self.assertRaises(cc.ClaudeInputTooLarge):
            dr.plan(request(context=huge))

    def test_user_text_lists_only_scope_criteria_and_block_lines(self):
        prepared = dr.plan(request(checks=('TYPO',)))
        text = prepared['requests'][0][1]['messages'][0]['content']
        self.assertIn('이번 검토에서 쓸 기준 번호: D-DOC-16, D-CON-02, D-CON-03, D-CON-04, OTHER', text)
        self.assertIn('[2:0] Windows 10 Pro 지원 안내입니다.', text)
        self.assertIn('<page no="2">', text)


class CriteriaTest(unittest.TestCase):
    def test_eol_criterion_is_never_offered_to_claude(self):
        self.assertNotIn('D-DOC-19', dr._criteria_ids())
        self.assertNotIn('D-DOC-19', dr.SCHEMA['properties']['candidates']['items']['properties']['criterionId']['enum'])
        self.assertEqual(35, len(dr._criteria_ids()))  # 34 criteria in sections 4.1~4.3 plus OTHER

    def test_scope_follows_the_checks(self):
        self.assertEqual(['D-DOC-16', 'D-CON-02', 'D-CON-03', 'D-CON-04', 'OTHER'], dr.criteria_scope(['TYPO']))
        self.assertEqual(['D-UI-09', 'D-FN-01', 'OTHER'], dr.criteria_scope(['DOC_EXECUTION', 'DOC_DOC']))
        self.assertNotIn('D-CON-05', dr.criteria_scope(['DOC_DOC']))


class GroundingTest(unittest.TestCase):
    def test_grounded_document_candidate_gets_bbox_page_and_quote(self):
        candidates, unverified = verify([candidate()])
        self.assertEqual([], unverified)
        item = candidates[0]
        self.assertEqual('CLAUDE', item['type'])
        self.assertEqual('CLAUDE', item['source'])
        self.assertEqual('NEEDS_REVIEW', item['status'])
        self.assertEqual(2, item['page'])
        self.assertEqual('Windows 10 Pro 지원', item['quote'])
        self.assertEqual([{'page': 2, 'blockId': '2:0', 'bbox': [1, 2, 3, 4], 'quote': 'Windows 10 Pro 지원'}],
                         item['evidence']['document'])
        self.assertEqual('설명', item['reason'])
        self.assertTrue(item['id'].startswith('c-') and len(item['id']) == 22)

    def test_fabricated_or_misplaced_quotes_are_dropped_and_the_rest_kept(self):
        raw = candidate(documentEvidence=[
            {'page': 9, 'blockId': '2:0', 'quote': 'Windows 10 Pro'},   # page not in chunk
            {'page': 2, 'blockId': '9:9', 'quote': 'Windows 10 Pro'},   # block not on page
            {'page': 2, 'blockId': '2:0', 'quote': '없는 문장'},         # not verbatim
            {'page': 2, 'blockId': '2:0', 'quote': 'Windows 10 Pro'},   # kept
        ])
        candidates, _ = verify([raw])
        self.assertEqual([{'page': 2, 'blockId': '2:0', 'bbox': [1, 2, 3, 4], 'quote': 'Windows 10 Pro'}],
                         candidates[0]['evidence']['document'])

    def test_quote_over_200_characters_is_not_verified(self):
        long_page = [{'page': 2, 'blocks': [{'blockId': '2:0', 'text': 'a' * 300}]}]
        candidates, unverified = dr.verify_chunk({'candidates': [candidate(
            documentEvidence=[{'page': 2, 'blockId': '2:0', 'quote': 'a' * 201}])]}, long_page, CONTEXT,
            dr.criteria_scope(['DOC_CONTENT']))
        self.assertEqual([], candidates)
        self.assertEqual('NO_VERIFIED_EVIDENCE', unverified[0]['reason'])

    def test_candidate_without_any_verified_evidence_is_unverified_without_quote(self):
        candidates, unverified = verify([candidate(documentEvidence=[{'page': 2, 'blockId': '2:0', 'quote': '없음'}])])
        self.assertEqual([], candidates)
        self.assertEqual({'criterionId': 'D-DOC-03', 'title': '목차 미제공', 'reason': 'NO_VERIFIED_EVIDENCE'},
                         unverified[0])

    def test_screen_only_candidate_is_dropped_for_missing_document_evidence(self):
        raw = candidate(criterionId='D-CON-01', documentEvidence=[],
                        screenEvidence=[{'kind': 'NODE', 'id': 'n1', 'quote': '설정 > 로그인'}])
        candidates, unverified = verify([raw], checks=('DOC_MENU',))
        self.assertEqual([], candidates)
        self.assertEqual('NO_DOCUMENT_EVIDENCE', unverified[0]['reason'])

    def test_screen_evidence_accepts_nodes_and_pages_but_not_rows(self):
        raw = candidate(criterionId='D-CON-01', screenEvidence=[
            {'kind': 'NODE', 'id': 'n1', 'quote': '설정 > 로그인'},
            {'kind': 'PAGE', 'id': 'pg1', 'quote': '로그인 화면'},
        ])
        candidates, _ = verify([raw], checks=('DOC_MENU',))
        self.assertEqual([{'kind': 'NODE', 'id': 'n1', 'label': '설정 > 로그인', 'quote': '설정 > 로그인'},
                          {'kind': 'PAGE', 'id': 'pg1', 'label': '로그인 화면', 'quote': '로그인 화면'}],
                         candidates[0]['evidence']['screens'])
        rows_only = candidate(criterionId='D-CON-01', screenEvidence=[{'kind': 'NODE', 'id': 'r1', 'quote': '로그인 기능'}])
        candidates, unverified = verify([rows_only], checks=('DOC_MENU',))
        self.assertEqual([], candidates)
        self.assertEqual('PROGRAM_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_ui_criteria_need_verified_screen_evidence(self):
        candidates, unverified = verify([candidate(criterionId='D-UI-02')], checks=('DOC_MENU',))
        self.assertEqual([], candidates)
        self.assertEqual('PROGRAM_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_input_limit_defect_accepts_execution_evidence(self):
        grounded = candidate(criterionId='D-UI-09', executionEvidence=[{'caseId': 'TC-1', 'quote': '로그인 버튼 클릭'}])
        candidates, _ = verify([grounded], checks=('DOC_EXECUTION',))
        self.assertEqual(['D-UI-09'], [item['criterionId'] for item in candidates])
        candidates, unverified = verify([candidate(criterionId='D-UI-09')], checks=('DOC_EXECUTION',))
        self.assertEqual([], candidates)
        self.assertEqual('PROGRAM_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_function_defect_needs_verified_execution_evidence(self):
        execution = candidate(criterionId='D-FN-01', executionEvidence=[{'caseId': 'TC-1', 'quote': '로그인 버튼 클릭'}])
        candidates, _ = verify([execution], checks=('DOC_EXECUTION',))
        self.assertEqual([{'runId': 'run-1', 'caseId': 'TC-1', 'quote': '로그인 버튼 클릭'}],
                         candidates[0]['evidence']['execution'])
        missing = candidate(criterionId='D-FN-01')
        candidates, unverified = verify([missing], checks=('DOC_EXECUTION',))
        self.assertEqual([], candidates)
        self.assertEqual('PROGRAM_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_typo_original_must_be_inside_a_verified_quote(self):
        typo = {'original': '지원', 'suggestion': '지원됨'}
        candidates, _ = verify([candidate(criterionId='D-DOC-16', typo=typo)], checks=('TYPO',))
        self.assertEqual({'original': '지원', 'suggestion': '지원됨'}, candidates[0]['typo'])
        bad = {'original': '없는 말', 'suggestion': '고침'}
        candidates, unverified = verify([candidate(criterionId='D-DOC-16', typo=bad)], checks=('TYPO',))
        self.assertEqual([], candidates)
        self.assertEqual('TYPO_NOT_IN_QUOTE', unverified[0]['reason'])
        candidates, unverified = verify([candidate(criterionId='D-DOC-16', typo=None)], checks=('TYPO',))
        self.assertEqual('TYPO_NOT_IN_QUOTE', unverified[0]['reason'])

    def test_criterion_outside_the_requested_checks_is_out_of_scope(self):
        candidates, unverified = verify([candidate(criterionId='D-UI-01')], checks=('TYPO',))
        self.assertEqual([], candidates)
        self.assertEqual('OUT_OF_SCOPE', unverified[0]['reason'])

    def test_other_criterion_is_allowed_with_document_evidence(self):
        candidates, _ = verify([candidate(criterionId='OTHER')], checks=('TYPO',))
        self.assertEqual('OTHER', candidates[0]['criterionId'])



# 02 수집만 있고 03 승인 메뉴가 없는 맥락: 메뉴 위치(nodes·rows)는 비고, 수집 페이지(pages)만 화면 근거다
NO_MENU_CONTEXT = {
    'summary': {'summaryId': 'sum-1', 'output': {'product': None}},
    'screens': {'menuJobId': None, 'menuRevision': None, 'crawlJobId': 'crawl-1', 'nodes': [],
                'pages': [{'id': 'page:1', 'url': 'https://example.test/login', 'title': '로그인 화면',
                           'text': '아이디 비밀번호 로그인'}],
                'rows': []},
}


class PageOnlyScreensTest(unittest.TestCase):
    def test_screens_without_a_menu_are_valid_and_menu_fields_are_optional(self):
        request = app.DefectReviewRequest.model_validate(body(checks=('DOC_MENU',), context=NO_MENU_CONTEXT))
        self.assertIsNone(request.context.screens.menuJobId)
        self.assertIsNone(request.context.screens.menuRevision)
        self.assertEqual([], request.context.screens.rows)

    def test_page_only_screen_evidence_is_kept_for_a_screen_criterion(self):
        raw = candidate(criterionId='D-CON-01', screenEvidence=[{'kind': 'PAGE', 'id': 'page:1', 'quote': '로그인 화면'}])
        candidates, unverified = verify([raw], checks=('DOC_MENU',), context=NO_MENU_CONTEXT)
        self.assertEqual([], unverified)
        self.assertEqual([{'kind': 'PAGE', 'id': 'page:1', 'label': '로그인 화면', 'quote': '로그인 화면'}],
                         candidates[0]['evidence']['screens'])

    def test_document_only_candidate_without_a_menu_keeps_its_page_evidence(self):
        candidates, unverified = verify([candidate()], checks=('DOC_CONTENT',), context=NO_MENU_CONTEXT)
        self.assertEqual([], unverified)
        self.assertEqual(2, candidates[0]['page'])
        self.assertEqual([], candidates[0]['evidence']['screens'])

    def test_prompt_tells_the_model_to_use_pages_only_when_the_menu_is_missing(self):
        self.assertIn('screens.nodes 와 rows 가 비어 있으면 메뉴 위치 정보 없이 수집 페이지만 있는 것이다', dr.INSTRUCTIONS)
        self.assertIn('메뉴 위치를 추정하지 않는다', dr.INSTRUCTIONS)
        self.assertEqual('defect-review-v3', dr.DEFECT_PROMPT_VERSION)


class MockOutputTest(unittest.TestCase):
    def test_mock_candidate_passes_the_same_verification(self):
        data = dr._mock_output(PAGES[:1])
        candidates, unverified = dr.verify_chunk(data, PAGES[:1], CONTEXT, dr.criteria_scope(['TYPO']))
        self.assertEqual([], unverified)
        self.assertEqual('MOCK 후보', candidates[0]['title'])
        self.assertEqual(dr._normal(PAGE_TWO)[:20], candidates[0]['quote'])


class ResultsTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {'MANUAL_REVIEW_CLAUDE_MODE': 'real'})
        self.env.start()

    def tearDown(self):
        self.env.stop()

    def test_failures_by_kind_and_usage_sum_from_fake_batch_rows(self):
        pages = [{'page': number, 'blocks': [{'blockId': f'{number}:0', 'text': PAGE_TWO * 1000}]} for number in range(2, 9)]
        good = {'status': 'succeeded', 'usage': {'input': 10, 'cacheRead': 5, 'cacheWrite': 3, 'output': 2},
                'data': {'candidates': [candidate(documentEvidence=[{'page': 7, 'blockId': '7:0', 'quote': 'Windows 10 Pro'}])]}}
        rows = {
            'p2-2': {'status': 'errored', 'code': 'CLAUDE_REFUSED'},
            'p3-3': {'status': 'errored', 'code': 'CLAUDE_TRUNCATED'},
            'p4-4': {'status': 'errored', 'code': 'CLAUDE_BAD_OUTPUT'},
            'p5-5': {'status': 'canceled'},
            'p6-6': {'status': 'expired'},
            'p7-7': good,
            'p8-8': dict(good, data={'candidates': []}),
        }
        for row in rows.values():
            row.setdefault('usage', dict(ZERO))
        with patch('claude_client.current_mode', return_value='real'), \
                patch('claude_client.batch_results', return_value=rows) as results:
            out = dr.results(request(checks=('TYPO', 'DOC_CONTENT'), pages=pages), 'msgbatch_fake')
        self.assertEqual(['CLAUDE_REFUSED', 'CLAUDE_TRUNCATED', 'CLAUDE_ERRORED', 'CLAUDE_CANCELED', 'CLAUDE_EXPIRED'],
                         [failure['code'] for failure in out['failures']])
        self.assertEqual([2], out['failures'][0]['pages'])
        self.assertEqual(1, len(out['candidates']))
        self.assertEqual({'input': 20, 'cacheRead': 10, 'cacheWrite': 6, 'output': 4}, out['usage'])
        self.assertEqual({'p%d-%d' % (n, n) for n in range(2, 9)}, set(results.call_args[0][1]))
        self.assertEqual(dr.fingerprint(), out['fingerprint'])

    def test_fingerprint_names_prompt_criteria_model_and_mode(self):
        with patch('claude_client.current_mode', return_value='real'):
            value = dr.fingerprint()
        self.assertTrue(value.startswith('defect-review-v3|criteria:'))
        self.assertTrue(value.endswith('|mode:real'))


class PageTypoFlagTest(unittest.TestCase):
    EXTRACTION = {'blocks': [{'page': 2, 'blockId': '2:0', 'text': 'Windows 10 Pro 지원', 'bbox': None, 'source': 'PDF_TEXT'}],
                  'pageCount': 3, 'emptyPages': [], 'nativePages': [2], 'ocrPages': [], 'imagePages': []}

    def test_typo_off_runs_lifecycle_only_and_never_calls_qwen(self):
        with tempfile.TemporaryDirectory() as folder:
            target, progress = Path(folder, '2.json'), Path(folder, 'progress.json')

            def fake_ocr(command, **kwargs):
                Path(command[3]).write_text(json.dumps(self.EXTRACTION), encoding='utf-8')
                return subprocess.CompletedProcess(command, 0)

            with patch('page_worker.subprocess.run', side_effect=fake_ocr), \
                    patch('page_worker.qwen', side_effect=AssertionError('Qwen must not run')):
                page_worker.analyze_page('input.pdf', str(target), 2, date(2026, 11, 2), str(progress), typo=False)
            result = json.loads(target.read_text(encoding='utf-8'))
        self.assertEqual(0, result['reviewedChunks'])
        self.assertEqual(0, result['failedChunks'])
        self.assertEqual([], [item for item in result['candidates'] if item['type'] == 'TYPO'])

    def test_run_page_passes_no_typo_flag_and_dash_without_extraction(self):
        captured = []
        with tempfile.TemporaryDirectory() as folder:
            session = SimpleNamespace(total_pages=3, folder=SimpleNamespace(name=folder), source='input.pdf')

            def fake_run(key, command, timeout=21600):
                captured.append(command)
                Path(command[3]).write_text(json.dumps({'status': 'COMPLETED', 'candidates': []}), encoding='utf-8')
                return 0

            with patch.object(app.runtime, 'session', return_value=session), patch.object(app.runtime, 'run', side_effect=fake_run):
                app.run_page(uuid4(), 1, 2, date(2026, 11, 2), None, typo=False)
        self.assertEqual(['-', '--no-typo'], captured[0][-2:])


class DefectApiTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {'PRODUCT_DESCRIPTION_INTERNAL_TOKEN': TOKEN, 'MANUAL_REVIEW_CLAUDE_MODE': 'mock'})
        self.env.start()
        self.client = TestClient(app.app)
        self.headers = {'X-Internal-Token': TOKEN}

    def tearDown(self):
        self.env.stop()

    def test_internal_token_is_required(self):
        self.assertEqual(403, self.client.post('/defect-reviews/batches', json=body()).status_code)
        self.assertEqual(403, self.client.get('/defect-reviews/fingerprint').status_code)

    def test_invalid_input_is_422_with_defect_code(self):
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(checks=('BOGUS',)))
        self.assertEqual(422, response.status_code)
        self.assertEqual({'detail': 'INVALID_DEFECT_REVIEW_INPUT'}, response.json())

    def test_duplicate_pages_are_422(self):
        pages = PAGES + [PAGES[0]]
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(pages=pages))
        self.assertEqual(422, response.status_code)

    def test_no_claude_check_is_400(self):
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(checks=('EOL', 'DOC_DOC')))
        self.assertEqual(400, response.status_code)
        self.assertEqual('NO_CLAUDE_CHECKS', response.json()['detail'])

    def test_oversized_context_is_413(self):
        context = dict(CONTEXT, summary={'summaryId': 'sum-1', 'output': {'text': 'x' * 600_001}})
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(context=context))
        self.assertEqual(413, response.status_code)
        self.assertEqual('INPUT_TOO_LARGE', response.json()['detail'])

    def test_fingerprint_endpoint(self):
        response = self.client.get('/defect-reviews/fingerprint', headers=self.headers)
        self.assertEqual(200, response.status_code)
        self.assertIn('defect-review-v3|criteria:', response.json()['fingerprint'])

    def test_mock_flow_submit_status_results(self):
        payload = body(checks=('TYPO', 'DOC_DOC'))
        submitted = self.client.post('/defect-reviews/batches', headers=self.headers, json=payload)
        self.assertEqual(200, submitted.status_code)
        data = submitted.json()
        self.assertTrue(data['batchId'].startswith('mock-'))
        self.assertEqual(24, len(data['batchId']) - len('mock-'))
        self.assertEqual([{'customId': 'p2-3', 'pages': [2, 3]}], data['chunks'])
        self.assertEqual('mock', data['mode'])
        again = self.client.post('/defect-reviews/batches', headers=self.headers, json=payload).json()
        self.assertEqual(data['batchId'], again['batchId'])
        status = self.client.get(f"/defect-reviews/batches/{data['batchId']}", headers=self.headers)
        self.assertEqual('ended', status.json()['status'])
        results = self.client.post(f"/defect-reviews/batches/{data['batchId']}/results", headers=self.headers, json=payload)
        self.assertEqual(200, results.status_code)
        out = results.json()
        self.assertEqual(['MOCK 후보'], [item['title'] for item in out['candidates']])
        self.assertEqual('OTHER', out['candidates'][0]['criterionId'])
        self.assertEqual([], out['failures'])
        self.assertEqual(data['fingerprint'], out['fingerprint'])

    def test_results_before_the_batch_ends_is_409(self):
        with patch('claude_client.current_mode', return_value='real'), \
                patch('claude_client.batch_progress', return_value={'status': 'in_progress', 'counts': {}}):
            response = self.client.post('/defect-reviews/batches/msgbatch_x/results', headers=self.headers, json=body())
        self.assertEqual(409, response.status_code)
        self.assertEqual('BATCH_NOT_ENDED', response.json()['detail'])


if __name__ == '__main__':
    unittest.main()
