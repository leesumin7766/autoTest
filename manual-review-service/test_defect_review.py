"""Defect review tests (stage 9): references in system blocks, block chunking, grounding, batch failures, HTTP contract.

No network and no real SDK: real-mode paths patch claude_client functions; mock mode runs end to end.
"""
import json
import os
import unittest
from unittest.mock import patch
from uuid import uuid4

from fastapi.testclient import TestClient

import app
import claude_client as cc
import defect_review as dr

TOKEN = 'test-token'
M1 = 'Windows 10 Pro 지원 안내입니다. 설치 파일을 실행하세요.'
M2 = 'PrintChaser 설명서 본문입니다.'
AGREEMENT_TEXT = '시험합의서: 제품명 PrintChaser 2.1, 운영체제 Windows 11 지원.'
MANUAL_REFERENCE_TEXT = M1 + '\n\n' + M2
REFERENCES = [
    {'role': 'AGREEMENT', 'filename': 'agreement.docx', 'text': AGREEMENT_TEXT},
    {'role': 'MANUAL', 'filename': 'manual.pdf', 'text': MANUAL_REFERENCE_TEXT},
]
TARGETS = [{'role': 'MANUAL', 'filename': 'manual.pdf',
            'blocks': [{'blockId': 'M-1', 'text': M1}, {'blockId': 'M-2', 'text': M2}]}]
CONTEXT = {
    'screens': {'menuJobId': 'menu-1', 'menuRevision': 2, 'crawlJobId': 'crawl-1',
                'nodes': [{'id': 'n1', 'kind': 'MENU', 'location': '설정 > 로그인', 'path': '설정>로그인'}],
                'pages': [{'id': 'pg1', 'url': 'https://example.test/login', 'title': '로그인 화면',
                           'text': '아이디 비밀번호 로그인'}],
                'rows': [{'rowId': 'r1', 'functionName': '로그인 기능', 'location': '설정', 'nodeIds': ['n1']}]},
    'execution': {'runId': 'run-1', 'items': [{'caseId': 'TC-1', 'featureId': 'F1', 'title': '로그인 시험',
                                              'steps': '로그인 버튼 클릭', 'expected': '성공', 'result': 'F',
                                              'actualResult': '실패 메시지', 'reason': ''}]},
}
# The prepared chunk and the references as verification sees them (as plan() produces them).
CHUNK = {'customId': 'MANUAL-001', 'role': 'MANUAL', 'filename': 'manual.pdf',
         'blocks': [{'blockId': 'M-1', 'text': M1}, {'blockId': 'M-2', 'text': M2}], 'blockIds': ['M-1', 'M-2']}
REFS = {'AGREEMENT': AGREEMENT_TEXT, 'MANUAL': MANUAL_REFERENCE_TEXT}
ZERO = {'input': 0, 'cacheRead': 0, 'cacheWrite': 0, 'output': 0}


def body(checks=('TYPO',), references=None, targets=None, context=None):
    return {'jobId': str(uuid4()), 'attempt': 1, 'checks': list(checks),
            'references': REFERENCES if references is None else references,
            'targets': TARGETS if targets is None else targets,
            'context': CONTEXT if context is None else context}


def request(**changes):
    return app.DefectReviewRequest.model_validate(body(**changes))


def candidate(**changes):
    value = {'criterionId': 'D-DOC-03', 'targets': ['[사용자취급설명서 M-1]'], 'title': '목차 미제공',
             'description': '설명', 'documentEvidence': [{'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'}],
             'screenEvidence': [], 'executionEvidence': [], 'typo': None, 'coverage': 'M-1 확인',
             'uncertainty': ''}
    value.update(changes)
    return value


def verify(raw_candidates, checks=('DOC_CONTENT', 'DOC_MENU', 'DOC_EXECUTION', 'TYPO', 'DOC_REFERENCE'), context=CONTEXT):
    return dr.verify_chunk({'candidates': raw_candidates}, CHUNK, REFS, context, dr.criteria_scope(checks))


class ChunkingTest(unittest.TestCase):
    @staticmethod
    def target(role, sizes, prefix='B'):
        return {'role': role, 'filename': 'x.docx',
                'blocks': [{'blockId': f'{prefix}-{number}', 'text': 'a' * size} for number, size in enumerate(sizes, 1)]}

    def test_blocks_split_at_forty_thousand_characters_in_order(self):
        chunks = dr.plan_chunks([self.target('MANUAL', [25_000, 25_000, 1_000])])
        self.assertEqual([['B-1'], ['B-2', 'B-3']],
                         [[block['blockId'] for block in chunk['blocks']] for chunk in chunks])

    def test_a_chunk_never_mixes_two_targets(self):
        chunks = dr.plan_chunks([self.target('MANUAL', [100], 'M'), self.target('PRODUCT_DESCRIPTION', [100], 'P')])
        self.assertEqual([('MANUAL', ['M-1']), ('PRODUCT_DESCRIPTION', ['P-1'])],
                         [(chunk['role'], [block['blockId'] for block in chunk['blocks']]) for chunk in chunks])

    def test_oversized_block_is_a_chunk_of_its_own(self):
        chunks = dr.plan_chunks([self.target('MANUAL', [100, 50_000, 100])])
        self.assertEqual([['B-1'], ['B-2'], ['B-3']], [[b['blockId'] for b in chunk['blocks']] for chunk in chunks])

    def test_custom_id_is_unique_and_block_ids_name_first_and_last(self):
        chunks = dr.plan_chunks([self.target('MANUAL', [25_000, 25_000]), self.target('PRODUCT_DESCRIPTION', [10], 'P')])
        self.assertEqual(['MANUAL-001', 'MANUAL-002', 'PRODUCT_DESCRIPTION-003'], [chunk['customId'] for chunk in chunks])
        self.assertEqual([['B-1', 'B-1'], ['B-2', 'B-2'], ['P-1', 'P-1']], [chunk['blockIds'] for chunk in chunks])


class RequestShapeTest(unittest.TestCase):
    def test_system_blocks_are_criteria_references_then_context_and_only_the_last_is_cached(self):
        prepared = dr.plan(request())
        system = prepared['requests'][0][1]['system']
        self.assertEqual(3, len(system))
        self.assertEqual(cc.defect_criteria()['text'], system[0]['text'])
        self.assertIn('<reference role="AGREEMENT" filename="agreement.docx">\n' + AGREEMENT_TEXT, system[1]['text'])
        self.assertIn('<reference role="MANUAL" filename="manual.pdf">', system[1]['text'])
        self.assertTrue(system[2]['text'].startswith('<test-set-context>\n{"execution"'))
        self.assertNotIn('cache_control', system[0])
        self.assertNotIn('cache_control', system[1])
        self.assertEqual(cc.CACHE_CONTROL, system[2]['cache_control'])

    def test_every_batch_request_shares_system_blocks(self):
        targets = [{'role': 'MANUAL', 'filename': 'manual.pdf',
                    'blocks': [{'blockId': f'M-{n}', 'text': 'a' * 9_000} for n in range(1, 6)]}]
        prepared = dr.plan(request(targets=targets))  # 5 x 9,000 > 40,000: two chunks
        self.assertEqual(2, len(prepared['requests']))
        systems = [params['system'] for _, params in prepared['requests']]
        self.assertEqual(systems[0], systems[1])
        for _, params in prepared['requests']:
            self.assertNotIn('fallbacks', params)
            self.assertNotIn('thinking', params)
            self.assertEqual('high', params['output_config']['effort'])
            self.assertEqual(32000, params['max_tokens'])

    def test_reference_block_is_a_placeholder_when_there_are_no_references(self):
        prepared = dr.plan(request(references=[]))
        self.assertIn('<references>\n없음\n</references>', prepared['requests'][0][1]['system'][1]['text'])

    def test_previous_decisions_sit_in_the_context_block(self):
        previous = [{'criterionId': 'D-DOC-16', 'decision': 'DISMISSED', 'title': '오탈자 후보', 'quote': 'Windows 10 Pro 지원'}]
        prepared = dr.plan(request(context=dict(CONTEXT, previousDecisions=previous)))
        systems = [params['system'] for _, params in prepared['requests']]
        self.assertIn('"previousDecisions": [{"criterionId": "D-DOC-16", "decision": "DISMISSED"', systems[0][-1]['text'])
        self.assertIn('previousDecisions', dr.INSTRUCTIONS)

    def test_missing_previous_decisions_default_to_an_empty_list(self):
        prepared = dr.plan(request(context={'screens': None, 'execution': None}))
        self.assertIn('"previousDecisions": []', prepared['requests'][0][1]['system'][-1]['text'])

    def test_previous_decision_must_be_confirmed_or_dismissed(self):
        bad = dict(CONTEXT, previousDecisions=[{'criterionId': 'D-DOC-16', 'decision': 'MAYBE'}])
        with self.assertRaises(ValueError):
            request(context=bad)

    def test_oversized_references_are_refused_before_any_call(self):
        huge = [{'role': 'MANUAL', 'filename': 'manual.pdf', 'text': 'x' * 600_001}]
        with self.assertRaises(cc.ClaudeInputTooLarge):
            dr.plan(request(references=huge))

    def test_user_text_names_the_target_document_and_lists_block_lines(self):
        prepared = dr.plan(request(checks=('TYPO',)))
        text = prepared['requests'][0][1]['messages'][0]['content']
        self.assertIn('이번 검토에서 쓸 기준 번호: D-DOC-16, D-CON-02, D-CON-03, D-CON-04, OTHER', text)
        self.assertIn('<target role="MANUAL" filename="manual.pdf">', text)
        self.assertIn('[M-1] Windows 10 Pro 지원 안내입니다.', text)

    def test_reference_only_roles_are_never_targets(self):
        with self.assertRaises(ValueError):
            request(targets=[{'role': 'AGREEMENT', 'filename': 'a.docx', 'blocks': [{'blockId': 'A-1', 'text': 'x'}]}])


class SchemaTest(unittest.TestCase):
    def test_schema_serialises_within_the_size_cap(self):
        self.assertLessEqual(len(json.dumps(dr.SCHEMA)), 3000)

    def test_reference_roles_are_enumerated_once(self):
        self.assertEqual(1, json.dumps(dr.SCHEMA).count('"AGREEMENT"'))

    def test_eol_criterion_is_never_offered_to_claude(self):
        self.assertNotIn('D-DOC-19', dr._criteria_ids())
        enum = dr.SCHEMA['properties']['candidates']['items']['properties']['criterionId']['enum']
        self.assertNotIn('D-DOC-19', enum)
        self.assertEqual(36, len(dr._criteria_ids()))  # 35 criteria in sections 4.1~4.3 plus OTHER


class CriteriaTest(unittest.TestCase):
    def test_scope_follows_the_checks(self):
        self.assertEqual(['D-DOC-16', 'D-CON-02', 'D-CON-03', 'D-CON-04', 'OTHER'], dr.criteria_scope(['TYPO']))
        self.assertEqual(['D-UI-09', 'D-FN-01', 'OTHER'], dr.criteria_scope(['DOC_EXECUTION']))
        self.assertEqual(['D-CON-05', 'D-CON-07', 'OTHER'], dr.criteria_scope(['DOC_REFERENCE']))
        self.assertNotIn('D-CON-05', dr.criteria_scope(['DOC_CONTENT']))


class GroundingTest(unittest.TestCase):
    def test_grounded_target_candidate_gets_block_location_and_quote(self):
        candidates, unverified = verify([candidate()], checks=('DOC_CONTENT',))
        self.assertEqual([], unverified)
        item = candidates[0]
        self.assertEqual('CLAUDE', item['type'])
        self.assertEqual('NEEDS_REVIEW', item['status'])
        self.assertEqual({'role': 'MANUAL', 'blockId': 'M-1'}, item['location'])
        self.assertNotIn('page', item)
        self.assertEqual('Windows 10 Pro 지원', item['quote'])
        self.assertEqual([{'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'}],
                         item['evidence']['document'])
        self.assertEqual(['[사용자취급설명서 M-1]'], item['targets'])
        self.assertTrue(item['id'].startswith('c-') and len(item['id']) == 22)

    def test_reference_quote_is_verified_against_the_reference_text(self):
        raw = candidate(criterionId='D-CON-05', documentEvidence=[
            {'role': 'AGREEMENT', 'blockId': None, 'quote': '운영체제 Windows 11 지원'},
            {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'},
        ])
        candidates, unverified = verify([raw], checks=('DOC_REFERENCE',))
        self.assertEqual([], unverified)
        self.assertEqual([{'role': 'AGREEMENT', 'blockId': None, 'quote': '운영체제 Windows 11 지원'},
                          {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'}],
                         candidates[0]['evidence']['document'])

    def test_reference_quote_not_in_the_reference_is_dropped(self):
        raw = candidate(criterionId='D-CON-05', documentEvidence=[
            {'role': 'AGREEMENT', 'blockId': None, 'quote': '없는 문장'},
            {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'},
        ])
        candidates, unverified = verify([raw], checks=('DOC_REFERENCE',))
        # D-CON-05 는 참고 자료 인용과 검토 대상 인용이 둘 다 남아야 한다(기준 v2 "양쪽 인용 필수")
        self.assertEqual([], candidates)
        self.assertEqual('REFERENCE_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_two_manual_files_that_disagree_are_a_between_manuals_candidate(self):
        # 매뉴얼이 두 파일이면 참고 자료 본문에 [파일 i/n] 머리글이 있고, 다른 파일 인용이 반대쪽 근거가 된다
        other = '관리자 매뉴얼: 운영체제 Windows 11 지원'
        refs = dict(REFS, MANUAL='[파일 1/2: user.pdf]\n' + MANUAL_REFERENCE_TEXT + '\n\n[파일 2/2: admin.pdf]\n' + other)
        raw = candidate(criterionId='D-CON-07', documentEvidence=[
            {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'},
            {'role': 'MANUAL', 'blockId': None, 'quote': '운영체제 Windows 11 지원'},
        ])
        scope = dr.criteria_scope(('DOC_REFERENCE',))
        candidates, unverified = dr.verify_chunk({'candidates': [raw]}, CHUNK, refs, CONTEXT, scope)
        self.assertEqual([], unverified)
        self.assertEqual('D-CON-07', candidates[0]['criterionId'])
        # 같은 블록을 다시 인용한 것은 다른 파일 근거가 아니다
        same = candidate(criterionId='D-CON-07', documentEvidence=[
            {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro 지원'},
            {'role': 'MANUAL', 'blockId': None, 'quote': 'Windows 10 Pro 지원'},
        ])
        candidates, unverified = dr.verify_chunk({'candidates': [same]}, CHUNK, refs, CONTEXT, scope)
        self.assertEqual('REFERENCE_EVIDENCE_REQUIRED', unverified[0]['reason'])
        # 매뉴얼이 한 파일이면 매뉴얼 간 불일치는 낼 수 없다
        candidates, unverified = verify([raw], checks=('DOC_REFERENCE',))
        self.assertEqual([], candidates)

    def test_mismatch_needs_reference_and_target_evidence(self):
        only_target = candidate(criterionId='D-CON-05')
        candidates, unverified = verify([only_target], checks=('DOC_REFERENCE',))
        self.assertEqual([], candidates)
        self.assertEqual('REFERENCE_EVIDENCE_REQUIRED', unverified[0]['reason'])

    def test_block_quote_with_a_wrong_or_foreign_block_id_is_dropped(self):
        raw = candidate(documentEvidence=[
            {'role': 'MANUAL', 'blockId': 'M-9', 'quote': 'Windows 10 Pro'},     # block not sent
            {'role': 'AGREEMENT', 'blockId': 'M-1', 'quote': 'Windows 10 Pro'},  # reference-only role has no blocks
            {'role': 'MANUAL', 'blockId': 'M-2', 'quote': 'Windows 10 Pro'},     # quote not in that block
            {'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro'},     # kept
        ])
        candidates, _ = verify([raw], checks=('DOC_CONTENT',))
        self.assertEqual([{'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'Windows 10 Pro'}],
                         candidates[0]['evidence']['document'])

    def test_reference_only_candidate_is_dropped_for_missing_target_evidence(self):
        raw = candidate(documentEvidence=[{'role': 'AGREEMENT', 'blockId': None, 'quote': '운영체제 Windows 11 지원'}])
        candidates, unverified = verify([raw], checks=('DOC_CONTENT',))
        self.assertEqual([], candidates)
        self.assertEqual('NO_DOCUMENT_EVIDENCE', unverified[0]['reason'])

    def test_targets_naming_reference_documents_are_removed(self):
        raw = candidate(targets=['[시험합의서 2항]', '[기능리스트 F-1]', '[사용자취급설명서 M-1]'])
        candidates, _ = verify([raw], checks=('DOC_CONTENT',))
        self.assertEqual(['[사용자취급설명서 M-1]'], candidates[0]['targets'])

    def test_when_no_target_remains_the_evidence_block_document_is_used(self):
        raw = candidate(targets=['[시험합의서 2항]'], documentEvidence=[{'role': 'MANUAL', 'blockId': 'M-2', 'quote': 'PrintChaser 설명서'}])
        candidates, _ = verify([raw], checks=('DOC_CONTENT',))
        self.assertEqual(['[사용자취급설명서 M-2]'], candidates[0]['targets'])

    def test_quote_over_200_characters_is_not_verified(self):
        long_chunk = {'customId': 'MANUAL-001', 'role': 'MANUAL', 'filename': 'manual.pdf',
                      'blocks': [{'blockId': 'M-1', 'text': 'a' * 300}], 'blockIds': ['M-1', 'M-1']}
        candidates, unverified = dr.verify_chunk({'candidates': [candidate(
            documentEvidence=[{'role': 'MANUAL', 'blockId': 'M-1', 'quote': 'a' * 201}])]}, long_chunk, REFS, CONTEXT,
            dr.criteria_scope(['DOC_CONTENT']))
        self.assertEqual([], candidates)
        self.assertEqual('NO_VERIFIED_EVIDENCE', unverified[0]['reason'])

    def test_candidate_without_any_verified_evidence_is_unverified_without_quote(self):
        candidates, unverified = verify([candidate(documentEvidence=[{'role': 'MANUAL', 'blockId': 'M-1', 'quote': '없음'}])])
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

    def test_typo_original_must_be_inside_a_verified_target_quote(self):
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

    def test_other_criterion_is_allowed_with_target_evidence(self):
        candidates, _ = verify([candidate(criterionId='OTHER')], checks=('TYPO',))
        self.assertEqual('OTHER', candidates[0]['criterionId'])


# 02 수집만 있고 03 승인 메뉴가 없는 맥락: 메뉴 위치(nodes·rows)는 비고, 수집 페이지(pages)만 화면 근거다
NO_MENU_CONTEXT = {
    'screens': {'menuJobId': None, 'menuRevision': None, 'crawlJobId': 'crawl-1', 'nodes': [],
                'pages': [{'id': 'page:1', 'url': 'https://example.test/login', 'title': '로그인 화면',
                           'text': '아이디 비밀번호 로그인'}],
                'rows': []},
}


class PageOnlyScreensTest(unittest.TestCase):
    def test_screens_without_a_menu_are_valid_and_menu_fields_are_optional(self):
        parsed = app.DefectReviewRequest.model_validate(body(checks=('DOC_MENU',), context=NO_MENU_CONTEXT))
        self.assertIsNone(parsed.context.screens.menuJobId)
        self.assertIsNone(parsed.context.screens.menuRevision)
        self.assertEqual([], parsed.context.screens.rows)

    def test_page_only_screen_evidence_is_kept_for_a_screen_criterion(self):
        raw = candidate(criterionId='D-CON-01', screenEvidence=[{'kind': 'PAGE', 'id': 'page:1', 'quote': '로그인 화면'}])
        candidates, unverified = verify([raw], checks=('DOC_MENU',), context=NO_MENU_CONTEXT)
        self.assertEqual([], unverified)
        self.assertEqual([{'kind': 'PAGE', 'id': 'page:1', 'label': '로그인 화면', 'quote': '로그인 화면'}],
                         candidates[0]['evidence']['screens'])

    def test_document_only_candidate_without_a_menu_keeps_its_block_evidence(self):
        candidates, unverified = verify([candidate()], checks=('DOC_CONTENT',), context=NO_MENU_CONTEXT)
        self.assertEqual([], unverified)
        self.assertEqual({'role': 'MANUAL', 'blockId': 'M-1'}, candidates[0]['location'])
        self.assertEqual([], candidates[0]['evidence']['screens'])

    def test_prompt_tells_the_model_to_use_pages_only_when_the_menu_is_missing(self):
        self.assertIn('screens.nodes 와 rows 가 비어 있으면 메뉴 위치 정보 없이 수집 페이지만 있는 것이다', dr.INSTRUCTIONS)
        self.assertIn('메뉴 위치를 추정하지 않는다', dr.INSTRUCTIONS)

    def test_prompt_version_is_v5_and_reference_rule_is_in_the_instructions(self):
        self.assertEqual('defect-review-v5', dr.DEFECT_PROMPT_VERSION)
        self.assertIn('D-CON-05', dr.INSTRUCTIONS)
        self.assertIn('시험합의서는 변경되지 않는다', dr.INSTRUCTIONS)


class MockOutputTest(unittest.TestCase):
    def test_mock_candidate_passes_the_same_verification(self):
        data = dr._mock_output(CHUNK)
        candidates, unverified = dr.verify_chunk(data, CHUNK, REFS, CONTEXT, dr.criteria_scope(['TYPO']))
        self.assertEqual([], unverified)
        self.assertEqual('MOCK 후보', candidates[0]['title'])
        self.assertEqual({'role': 'MANUAL', 'blockId': 'M-1'}, candidates[0]['location'])
        self.assertEqual(dr._normal(M1)[:20], candidates[0]['quote'])


class ResultsTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {'MANUAL_REVIEW_CLAUDE_MODE': 'real'})
        self.env.start()

    def tearDown(self):
        self.env.stop()

    def test_failures_by_kind_and_usage_sum_from_fake_batch_rows(self):
        # Seven 9,000-character blocks with a 9,000 chunk limit: one chunk each, MANUAL-001 .. MANUAL-007.
        patcher = patch.object(dr, 'CHUNK_MAX_CHARS', 9_000); patcher.start(); self.addCleanup(patcher.stop)
        targets = [{'role': 'MANUAL', 'filename': 'manual.pdf',
                    'blocks': [{'blockId': f'M-{n}', 'text': 'Windows 10 Pro 지원 ' + 'a' * 8_900} for n in range(1, 8)]}]
        good = {'status': 'succeeded', 'usage': {'input': 10, 'cacheRead': 5, 'cacheWrite': 3, 'output': 2},
                'data': {'candidates': [candidate(documentEvidence=[{'role': 'MANUAL', 'blockId': 'M-6', 'quote': 'Windows 10 Pro'}])]}}
        rows = {
            'MANUAL-001': {'status': 'errored', 'code': 'CLAUDE_REFUSED'},
            'MANUAL-002': {'status': 'errored', 'code': 'CLAUDE_TRUNCATED'},
            'MANUAL-003': {'status': 'errored', 'code': 'CLAUDE_BAD_OUTPUT'},
            'MANUAL-004': {'status': 'canceled'},
            'MANUAL-005': {'status': 'expired'},
            'MANUAL-006': good,
            'MANUAL-007': dict(good, data={'candidates': []}),
        }
        for row in rows.values():
            row.setdefault('usage', dict(ZERO))
        with patch('claude_client.current_mode', return_value='real'), \
                patch('claude_client.batch_results', return_value=rows) as results:
            out = dr.results(request(checks=('TYPO', 'DOC_CONTENT'), targets=targets), 'msgbatch_fake')
        self.assertEqual(['CLAUDE_REFUSED', 'CLAUDE_TRUNCATED', 'CLAUDE_ERRORED', 'CLAUDE_CANCELED', 'CLAUDE_EXPIRED'],
                         [failure['code'] for failure in out['failures']])
        self.assertEqual(['M-1', 'M-1'], out['failures'][0]['blockIds'])
        self.assertEqual('MANUAL', out['failures'][0]['role'])
        self.assertEqual(1, len(out['candidates']))
        self.assertEqual({'role': 'MANUAL', 'blockId': 'M-6'}, out['candidates'][0]['location'])
        self.assertEqual({'input': 20, 'cacheRead': 10, 'cacheWrite': 6, 'output': 4}, out['usage'])
        self.assertEqual({f'MANUAL-{n:03d}' for n in range(1, 8)}, set(results.call_args[0][1]))
        self.assertEqual(dr.fingerprint(), out['fingerprint'])

    def test_fingerprint_names_prompt_criteria_model_and_mode(self):
        with patch('claude_client.current_mode', return_value='real'):
            value = dr.fingerprint()
        self.assertTrue(value.startswith('defect-review-v5|criteria:'))
        self.assertTrue(value.endswith('|mode:real'))


CHECKLIST = [
    {'id': 'USER_MANUAL-05', 'role': 'MANUAL', 'item': '제품의 공급자 정보(예: 회사이름, 주소)가 제공되는지 확인',
     'condition': '사용자취급설명서', 'expected': '공급자 정보가 제공됨', 'defectSummary': '제품 공급자 정보 미제공',
     'severity': 'M', 'defectContent': '[제품설명서]\n[사용자취급설명서]\n제품의 공급자 정보가 제공되지 않음',
     'qualityCharacteristic': '일반적 요구사항'},
    {'id': 'USER_MANUAL-10', 'role': 'MANUAL', 'item': '설치 방법 및 절차에 대한 정보가 제공되는지 확인',
     'condition': '', 'expected': '설치 절차가 제공됨', 'defectSummary': '이식성 정보 미제공', 'severity': 'M',
     'defectContent': '설치 방법 및 절차에 대한 정보가 제공되지 않음', 'qualityCharacteristic': '이식성'},
    {'id': 'USER_MANUAL-20', 'role': 'MANUAL', 'item': '설치 프로그램 제공하는 경우 설치 매뉴얼이 제공되는지 확인',
     'condition': '설치 프로그램 제공', 'expected': '설치 매뉴얼 제공', 'defectSummary': '설치 매뉴얼 미제공', 'severity': 'M',
     'defectContent': '프로그램 설치 메뉴얼이 제공되지 않음', 'qualityCharacteristic': '이식성'},
    {'id': 'USER_MANUAL-15', 'role': 'MANUAL', 'item': '필수입력값에 대한 정보가 제공되는지 확인', 'condition': '',
     'expected': '정보가 제공됨', 'defectSummary': '필수입력사항 미제공', 'severity': 'M',
     'defectContent': '[프로그램]\n[사용자취급설명서]\n필수입력값에 대한 정보가 제공되지 않음', 'qualityCharacteristic': '일반적 요구사항'},
]


class ChecklistTest(unittest.TestCase):
    def checklist_request(self, checks=('DOC_CONTENT', 'CHECKLIST')):
        value = body(checks=checks)
        value['checklist'] = CHECKLIST
        return app.DefectReviewRequest.model_validate(value)

    def test_one_whole_document_request_per_target_next_to_the_chunks(self):
        prepared = dr.plan(self.checklist_request())
        ids = [custom_id for custom_id, _ in prepared['requests']]
        self.assertEqual(['MANUAL-001', 'CHECKLIST-MANUAL'], ids)
        params = dict(prepared['requests'])['CHECKLIST-MANUAL']
        content = json.dumps(params, ensure_ascii=False)
        self.assertIn('id=USER_MANUAL-05', content)
        self.assertIn('[M-2] PrintChaser 설명서 본문입니다.', content)
        self.assertIn('적용 조건: 설치 프로그램 제공', content)
        self.assertNotIn('적용 조건: 사용자취급설명서', content)
        only = dr.plan(self.checklist_request(checks=('EOL', 'CHECKLIST')))
        self.assertEqual(['CHECKLIST-MANUAL'], [custom_id for custom_id, _ in only['requests']])

    def test_verdicts_are_grounded_and_only_not_provided_becomes_a_candidate(self):
        data = {'items': [
            {'id': 'USER_MANUAL-05', 'verdict': 'NOT_PROVIDED', 'evidence': [], 'reason': '', 'coverage': 'M-1~M-2 전체'},
            # PROVIDED with a quote that is not in the block: not trusted.
            {'id': 'USER_MANUAL-10', 'verdict': 'PROVIDED', 'evidence': [{'role': 'MANUAL', 'blockId': 'M-1', 'quote': '설치 마법사를 실행'}],
             'reason': '', 'coverage': ''},
            {'id': 'USER_MANUAL-20', 'verdict': 'NOT_APPLICABLE', 'evidence': [{'role': 'AGREEMENT', 'blockId': None, 'quote': '운영체제 Windows 11 지원'}],
             'reason': '설치 프로그램 없음', 'coverage': ''},
        ]}
        rows, candidates = dr.verify_checklist(data, TARGETS[0], CHECKLIST, REFS)
        self.assertEqual(['NOT_PROVIDED', 'UNSURE', 'NOT_APPLICABLE', 'UNSURE'], [row['verdict'] for row in rows])
        self.assertEqual(['', 'EVIDENCE_NOT_VERIFIED', '', 'NOT_ANSWERED'], [row['note'] for row in rows])
        self.assertEqual(1, len(candidates))
        found = candidates[0]
        self.assertEqual('CHECKLIST', found['criterionId'])
        self.assertEqual('제품 공급자 정보 미제공 (사용자취급설명서)', found['title'])
        self.assertEqual(['[사용자취급설명서]'], found['targets'])
        self.assertEqual('M', found['suggestedSeverity'])
        self.assertTrue(found['description'].startswith('제품의 공급자 정보가 제공되지 않음'))

    def test_program_items_name_the_program_and_quality_maps_from_the_template(self):
        data = {'items': [{'id': 'USER_MANUAL-15', 'verdict': 'NOT_PROVIDED', 'evidence': [], 'reason': '', 'coverage': '전체'},
                          {'id': 'USER_MANUAL-10', 'verdict': 'NOT_PROVIDED', 'evidence': [], 'reason': '', 'coverage': '전체'}]}
        _, candidates = dr.verify_checklist(data, TARGETS[0], CHECKLIST, REFS)
        by_id = {item['checklistId']: item for item in candidates}
        self.assertEqual(['[사용자취급설명서]', '[프로그램]'], by_id['USER_MANUAL-15']['targets'])
        self.assertEqual('PORTABILITY', by_id['USER_MANUAL-10']['suggestedQuality'])
        self.assertIsNone(by_id['USER_MANUAL-15']['suggestedQuality'])

    def test_results_merge_checklist_and_drop_chunk_guesses_it_replaces(self):
        supplier = candidate(criterionId='D-DOC-07', title='공급자 정보 미제공')
        toc = candidate(criterionId='D-DOC-03', title='목차 미제공',
                        documentEvidence=[{'role': 'MANUAL', 'blockId': 'M-2', 'quote': 'PrintChaser 설명서'}])
        rows = {
            'MANUAL-001': {'status': 'succeeded', 'usage': dict(ZERO), 'data': {'candidates': [supplier, toc]}},
            'CHECKLIST-MANUAL': {'status': 'succeeded', 'usage': {'input': 7, 'cacheRead': 0, 'cacheWrite': 0, 'output': 1},
                                 'data': {'items': [{'id': 'USER_MANUAL-05', 'verdict': 'NOT_PROVIDED', 'evidence': [],
                                                     'reason': '', 'coverage': '전체'}]}},
        }
        with patch('claude_client.current_mode', return_value='real'), \
                patch('claude_client.batch_results', return_value=rows) as results:
            out = dr.results(self.checklist_request(), 'msgbatch_fake')
        self.assertEqual(['D-DOC-03', 'CHECKLIST'], [item['criterionId'] for item in out['candidates']])
        self.assertEqual(4, len(out['checklist']))
        self.assertEqual(7, out['usage']['input'])
        self.assertIn('items', json.dumps(results.call_args[0][1]['CHECKLIST-MANUAL']))
        self.assertEqual([], out['failures'])

    def test_failed_checklist_request_is_reported_like_a_chunk(self):
        rows = {'MANUAL-001': {'status': 'succeeded', 'usage': dict(ZERO), 'data': {'candidates': []}},
                'CHECKLIST-MANUAL': {'status': 'expired', 'usage': dict(ZERO)}}
        with patch('claude_client.current_mode', return_value='real'), \
                patch('claude_client.batch_results', return_value=rows):
            out = dr.results(self.checklist_request(), 'msgbatch_fake')
        self.assertEqual([{'customId': 'CHECKLIST-MANUAL', 'role': 'MANUAL', 'blockIds': [], 'code': 'CLAUDE_EXPIRED'}], out['failures'])
        self.assertEqual([], out['checklist'])

    def test_mock_submit_lists_the_checklist_request_and_api_accepts_it(self):
        with patch('claude_client.current_mode', return_value='mock'):
            submitted = dr.submit(self.checklist_request())
        self.assertEqual(['MANUAL-001', 'CHECKLIST-MANUAL'], [item['customId'] for item in submitted['chunks']])
        duplicate = body(checks=('CHECKLIST',)); duplicate['checklist'] = CHECKLIST + CHECKLIST[:1]
        with self.assertRaises(Exception):
            app.DefectReviewRequest.model_validate(duplicate)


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

    def test_retired_doc_doc_check_is_422(self):
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(checks=('DOC_DOC',)))
        self.assertEqual(422, response.status_code)

    def test_duplicate_reference_roles_are_422(self):
        response = self.client.post('/defect-reviews/batches', headers=self.headers,
                                    json=body(references=REFERENCES + [REFERENCES[0]]))
        self.assertEqual(422, response.status_code)

    def test_duplicate_block_ids_are_422(self):
        targets = [{'role': 'MANUAL', 'filename': 'manual.pdf',
                    'blocks': [{'blockId': 'M-1', 'text': M1}, {'blockId': 'M-1', 'text': M2}]}]
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(targets=targets))
        self.assertEqual(422, response.status_code)

    def test_no_claude_check_is_400(self):
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(checks=('EOL',)))
        self.assertEqual(400, response.status_code)
        self.assertEqual('NO_CLAUDE_CHECKS', response.json()['detail'])

    def test_oversized_references_are_413(self):
        references = [{'role': 'MANUAL', 'filename': 'manual.pdf', 'text': 'x' * 600_001}]
        response = self.client.post('/defect-reviews/batches', headers=self.headers, json=body(references=references))
        self.assertEqual(413, response.status_code)
        self.assertEqual('INPUT_TOO_LARGE', response.json()['detail'])

    def test_fingerprint_endpoint(self):
        response = self.client.get('/defect-reviews/fingerprint', headers=self.headers)
        self.assertEqual(200, response.status_code)
        self.assertIn('defect-review-v5|criteria:', response.json()['fingerprint'])

    def test_mock_flow_submit_status_results(self):
        payload = body(checks=('TYPO', 'DOC_REFERENCE'))
        submitted = self.client.post('/defect-reviews/batches', headers=self.headers, json=payload)
        self.assertEqual(200, submitted.status_code)
        data = submitted.json()
        self.assertTrue(data['batchId'].startswith('mock-'))
        self.assertEqual(24, len(data['batchId']) - len('mock-'))
        self.assertEqual([{'customId': 'MANUAL-001', 'role': 'MANUAL', 'blockIds': ['M-1', 'M-2']}], data['chunks'])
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
        self.assertEqual({'role': 'MANUAL', 'blockId': 'M-1'}, out['candidates'][0]['location'])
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
