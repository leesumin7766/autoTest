import unittest
from unittest import mock

import product_knowledge as pk

MANUAL = ('안개핀조경 운영자 매뉴얼\n시스템 관리 메뉴에서 사용자 관리를 선택하면 사용자 목록이 표시됩니다.\n'
          '통계 메뉴를 펼친 뒤 접속 통계를 누르면 기간별 접속 수를 볼 수 있습니다.\n쿨링포그는 미세 물안개를 분사하는 장비입니다.')
AGREEMENT = '시험 범위: 장비 원격 제어 기능은 시험 대상에 포함한다. 외부 기상청 연동은 시험 범위에서 제외한다.'


def body(**extra):
    return {'product': '안개핀조경', 'documents': [{'role': 'MANUAL', 'filename': 'manual.docx', 'text': MANUAL},
                                                {'role': 'AGREEMENT', 'filename': 'agreement.pdf', 'text': AGREEMENT}], **extra}


def answer(data):
    return {'data': data, 'usage': {'input': 100, 'output': 20, 'cacheRead': 0, 'cacheWrite': 0}, 'model': 'gemma4:test'}


EMPTY = {'menus': [], 'features': [], 'navigation': [], 'terms': [], 'scope': []}


class ProductKnowledgeTest(unittest.TestCase):
    def test_rejects_unusable_input(self):
        for value in ({}, {'documents': []}, {'documents': [{'role': 'MANUAL', 'text': '   '}]}, {'documents': [{'role': 'UNKNOWN', 'text': 'x'}]}):
            with self.assertRaises(pk.KnowledgeInputError):
                pk.clean(value)
        ordered = pk.clean(body())
        self.assertEqual([d['role'] for d in ordered['documents']], ['AGREEMENT', 'MANUAL'], 'scope documents first, fixed order')

    def test_chunks_follow_the_model_context_and_overlap(self):
        model = mock.Mock(context_tokens=32768)
        self.assertEqual(pk.chunk_chars(model), int((32768 - pk.OUTPUT_TOKENS - pk.PROMPT_OVERHEAD_TOKENS) * pk.CHARS_PER_TOKEN))
        self.assertEqual(pk.chunk_chars(mock.Mock(context_tokens=None)), pk.MAX_CHUNK_CHARS, 'a large hosted context is capped')
        text = '\n'.join(f'{i:04d} ' + '가' * 90 for i in range(300))
        parts = pk.chunks(text, 5000)
        self.assertGreater(len(parts), 1)
        self.assertTrue(all(len(part) <= 5000 for part in parts))
        for left, right in zip(parts, parts[1:]):
            self.assertEqual(left[-pk.CHUNK_OVERLAP_CHARS:], right[:pk.CHUNK_OVERLAP_CHARS], 'neighbouring chunks overlap')
        self.assertTrue(parts[-1].endswith(text[-50:]), 'nothing is lost at the end')

    def test_keeps_only_items_quoted_from_the_source_and_merges_duplicates(self):
        manual = {'menus': [{'path': ['시스템 관리', '사용자 관리'], 'purpose': '사용자 목록', 'quote': '시스템 관리 메뉴에서 사용자 관리를 선택하면'},
                            {'path': ['시스템 관리', '사용자 관리'], 'purpose': '중복', 'quote': '사용자 목록이 표시됩니다'},
                            {'path': ['결제 관리'], 'purpose': '지어낸 메뉴', 'quote': '결제 관리 메뉴'}],
                  'features': [{'name': '접속 통계', 'menuPath': ['통계', '접속 통계'], 'summary': '기간별 접속 수', 'quote': '기간별 접속 수를 볼 수 있습니다'}],
                  'navigation': [{'target': '접속 통계', 'steps': ['통계 메뉴를 펼친다', '접속 통계를 누른다'], 'quote': '통계 메뉴를 펼친 뒤 접속 통계를 누르면'}],
                  'terms': [{'term': '쿨링포그', 'meaning': '미세 물안개 분사 장비', 'quote': '쿨링포그는 미세 물안개를 분사하는 장비입니다.'}],
                  'scope': []}
        agreement = {**EMPTY, 'scope': [{'item': '장비 원격 제어', 'included': True, 'quote': '장비 원격 제어 기능은 시험 대상에 포함한다.'},
                                        {'item': '외부 기상청 연동', 'included': False, 'quote': '외부 기상청 연동은 시험 범위에서 제외한다.'}]}
        calls = []

        def call(system, user, schema, effort, max_tokens, use):
            calls.append((user, max_tokens, use))
            return answer(agreement if 'AGREEMENT' in user else manual)

        with mock.patch.object(pk.cc, 'structured_call', side_effect=call), mock.patch.object(pk, 'chunk_chars', return_value=40_000):
            result = pk.build(body())
        self.assertEqual(len(calls), 2, 'one call per chunk, merging is done in code')
        self.assertTrue(all(use == 'product-knowledge' and tokens == pk.OUTPUT_TOKENS for _, tokens, use in calls))
        knowledge = result['knowledge']
        self.assertEqual([m['path'] for m in knowledge['menus']], [['시스템 관리', '사용자 관리']], 'duplicate merged, invented menu dropped')
        self.assertEqual(result['droppedUngrounded'], 1)
        self.assertEqual(knowledge['navigation'][0]['steps'], ['통계 메뉴를 펼친다', '접속 통계를 누른다'])
        self.assertEqual([(s['item'], s['included']) for s in knowledge['scope']], [('장비 원격 제어', True), ('외부 기상청 연동', False)])
        self.assertEqual(knowledge['menus'][0]['role'], 'MANUAL')
        self.assertEqual([s['role'] for s in knowledge['sources']], ['AGREEMENT', 'MANUAL'])
        self.assertEqual((result['model'], result['usage']['input'], result['chunks']), ('gemma4:test', 200, 2))
        text = result['text']
        self.assertTrue(text.startswith('[제품 지식] 안개핀조경'))
        for line in ('- 시스템 관리 > 사용자 관리: 사용자 목록', '- 접속 통계: 통계 메뉴를 펼친다 → 접속 통계를 누른다', '- 제외: 외부 기상청 연동'):
            self.assertIn(line, text)
        self.assertNotIn('결제 관리', text)
        with mock.patch.object(pk.cc, 'structured_call', side_effect=call), mock.patch.object(pk, 'chunk_chars', return_value=40_000):
            self.assertEqual(pk.build(body())['text'], text, 'the same knowledge renders the same text (cache-friendly prefix)')

    def test_text_is_capped_for_use_as_a_prefix(self):
        many = {name: [] for name in pk.LIMITS}
        many['features'] = [{'name': f'기능 {i}', 'menuPath': [], 'summary': '설명 ' * 30, 'quote': 'q', 'role': 'MANUAL', 'filename': 'm'} for i in range(80)]
        text = pk.render('제품', many)
        self.assertLessEqual(len(text), pk.MAX_TEXT_CHARS + 60)
        self.assertTrue(text.endswith('앞부분만 넣었습니다)'))

    def test_model_failure_is_raised_for_the_caller(self):
        with mock.patch.object(pk.cc, 'structured_call', side_effect=pk.cc.ClaudeUnavailable('down')), mock.patch.object(pk, 'chunk_chars', return_value=40_000):
            with self.assertRaises(pk.cc.ClaudeError):
                pk.build(body())


if __name__ == '__main__':
    unittest.main()
