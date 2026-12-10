"""08 회귀 시험: 결함리포트 분해와 문서 패치 대조.

흐름
1. 시험원이 걸러 쓴 결함리포트(1차·2차·3차, 업체 응답 포함)를 올리면 Claude가 결함 단위로 나눈다(parse_report).
   결과는 결함 대장으로 저장된다(저장은 TMS 몫. 이 서비스는 상태를 갖지 않는다).
2. 업체가 매뉴얼·제품설명서 패치를 주면 이전 판과 새 판을 문단 단위로 맞대고(diff_blocks),
   결함마다 코드로 먼저 판정한 뒤 남은 것만 Claude에 보낸다(check_document).
   - 지적한 문장이 새 판에 그대로 있다 → 미수정(코드 확정, Claude 호출 없음)
   - 결함 대상이 이번에 받은 산출물이 아니다 → 패치 대기
   - 그 밖(문장이 바뀜·인용 없음·불일치 결함) → Claude가 수정됨/미수정/부분 수정/확인 불가를 근거 인용과 함께 제안
3. 바뀐 문단에서 패치로 생긴 새 결함 후보도 함께 찾는다.

수정 여부는 제안일 뿐이며 다음 차수 리포트를 쓰는 사람이 확정한다. Claude가 인용한 근거는 코드가 원문과 대조해
맞지 않으면 버린다(근거 없는 '수정됨'은 확인 불가로 바뀐다). 로그에는 문서·리포트 내용을 남기지 않는다.
프로그램 패치 대조는 아직 없다(docs/manual-defect/REGRESSION.md).
"""
import difflib
import logging
import unicodedata

import claude_client as cc

log = logging.getLogger(__name__)

USE = 'regression'
REPORT_PROMPT_VERSION = 'regression-report-v1'
CHECK_PROMPT_VERSION = 'regression-check-v1'
EFFORT = 'high'
MAX_TOKENS = 32000
MAX_REPORT_CHARS = 400_000
MAX_DOC_CHARS = 1_500_000
MAX_DEFECTS = 300
MAX_QUOTE_CHARS = 300
TARGETS = ('PROGRAM', 'MANUAL', 'PRODUCT_DESCRIPTION', 'MISMATCH', 'UNKNOWN')
DOC_ROLES = ('MANUAL', 'PRODUCT_DESCRIPTION')
VENDOR_STATUSES = ('FIXED', 'WILL_FIX', 'WONT_FIX', 'DISPUTED', 'NO_RESPONSE')
VERDICTS = ('FIXED', 'NOT_FIXED', 'PARTIAL', 'UNSURE')
ROLE_LABELS = {'MANUAL': '사용자취급설명서(매뉴얼)', 'PRODUCT_DESCRIPTION': '제품설명서'}


class RegressionInputError(ValueError):
    pass


def _normal(text):
    return ' '.join(unicodedata.normalize('NFC', text or '').split())


def _text(value, limit):
    return value.strip()[:limit] if isinstance(value, str) else ''


def _schema(properties):
    return {'type': 'object', 'properties': properties, 'required': list(properties), 'additionalProperties': False}


def _str_list(item):
    return {'type': 'array', 'items': item}


# ---------------------------------------------------------------- 1. 결함리포트 분해

REPORT_SYSTEM = """당신은 소프트웨어 시험원이 작성한 결함리포트를 결함 단위 표로 옮기는 도우미다.
리포트에는 결함 번호, 대상(프로그램·매뉴얼·제품설명서), 위치, 내용, 재현 절차, 심각도와 업체 응답이 섞여 있다.
규칙
- 리포트에 적힌 결함만 옮긴다. 새 결함을 만들거나 내용을 보태지 않는다. 리포트에 없는 칸은 빈 문자열로 둔다.
- defectId: 리포트의 결함 번호를 그대로. 번호가 없으면 리포트에 나온 순서로 'NO-1', 'NO-2'.
- target: PROGRAM(프로그램 동작), MANUAL(사용자취급설명서·매뉴얼), PRODUCT_DESCRIPTION(제품설명서),
  MISMATCH(프로그램과 문서가 서로 맞지 않음), 판단할 수 없으면 UNKNOWN.
- documentQuote: 결함이 문서의 특정 문장을 지적하면, 리포트에 인용된 그 문서 문장(틀린 표기 포함)을 글자 그대로. 없으면 빈 문자열.
- reportQuote: 이 결함을 설명하는 리포트 원문 한 줄(글자 그대로, 300자 이내). 근거 확인에 쓴다.
- vendorStatus: 업체 응답이 수정 완료면 FIXED, 다음 패치에 수정이면 WILL_FIX, 수정하지 않겠다면 WONT_FIX,
  결함이 아니라는 이견이면 DISPUTED, 응답이 없으면 NO_RESPONSE. vendorResponse 에는 응답 원문 요약.
"""


def _report_schema():
    defect = _schema({
        'defectId': {'type': 'string'}, 'target': {'type': 'string', 'enum': list(TARGETS)},
        'location': {'type': 'string'}, 'title': {'type': 'string'}, 'description': {'type': 'string'},
        'expected': {'type': 'string'}, 'steps': _str_list({'type': 'string'}), 'severity': {'type': 'string'},
        'documentQuote': {'type': 'string'}, 'reportQuote': {'type': 'string'},
        'vendorStatus': {'type': 'string', 'enum': list(VENDOR_STATUSES)}, 'vendorResponse': {'type': 'string'}})
    return _schema({'defects': _str_list(defect)})


REPORT_SCHEMA = _report_schema()


def clean_report(body):
    if not isinstance(body, dict):
        raise RegressionInputError('body must be an object')
    text = body.get('text')
    if not isinstance(text, str) or not text.strip():
        raise RegressionInputError('text is required')
    if len(text) > MAX_REPORT_CHARS:
        raise RegressionInputError('REPORT_TOO_LARGE')
    round_no = body.get('round', 1)
    if not isinstance(round_no, int) or not 1 <= round_no <= 20:
        raise RegressionInputError('round must be 1..20')
    return {'filename': _text(body.get('filename'), 255) or 'report', 'round': round_no, 'text': text}


def defects_from(request, data):
    """Claude 출력 → 결함 목록. 리포트 원문과 맞지 않는 인용은 버리고, 번호가 겹치면 앞의 것만 둔다."""
    seen, out, dropped = set(), [], 0
    for index, raw in enumerate((data or {}).get('defects') or []):
        if not isinstance(raw, dict) or len(out) >= MAX_DEFECTS:
            dropped += 1
            continue
        defect_id = _text(raw.get('defectId'), 64) or f'NO-{index + 1}'
        if defect_id in seen:
            dropped += 1
            continue
        seen.add(defect_id)
        report_quote = _text(raw.get('reportQuote'), MAX_QUOTE_CHARS)
        if report_quote and _normal(report_quote) not in _normal(request['text']):
            report_quote = ''
        target = raw.get('target') if raw.get('target') in TARGETS else 'UNKNOWN'
        status = raw.get('vendorStatus') if raw.get('vendorStatus') in VENDOR_STATUSES else 'NO_RESPONSE'
        out.append({'defectId': defect_id, 'round': request['round'], 'target': target,
                    'location': _text(raw.get('location'), 300), 'title': _text(raw.get('title'), 300),
                    'description': _text(raw.get('description'), 3000), 'expected': _text(raw.get('expected'), 2000),
                    'steps': [_text(s, 500) for s in (raw.get('steps') or [])[:30] if _text(s, 500)],
                    'severity': _text(raw.get('severity'), 40), 'documentQuote': _text(raw.get('documentQuote'), MAX_QUOTE_CHARS),
                    'reportQuote': report_quote, 'vendorStatus': status, 'vendorResponse': _text(raw.get('vendorResponse'), 2000)})
    return out, dropped


def parse_report(body):
    request = clean_report(body)
    content = [{'type': 'text', 'text': f"[{request['round']}차 결함리포트: {request['filename']}]\n{request['text']}"}]
    result = cc.structured_call([REPORT_SYSTEM], content, REPORT_SCHEMA, EFFORT, MAX_TOKENS, use=USE)
    defects, dropped = defects_from(request, result['data'])
    log.info('regression report parsed defects=%d dropped=%d', len(defects), dropped)
    return {'promptVersion': REPORT_PROMPT_VERSION, 'round': request['round'], 'defects': defects,
            'droppedCount': dropped, 'model': result.get('model'), 'usage': result.get('usage')}


# ---------------------------------------------------------------- 2. 문서 판 비교

def _blocks(value, name):
    if not isinstance(value, list):
        raise RegressionInputError(f'{name} must be a list')
    blocks, ids, total = [], set(), 0
    for raw in value:
        if not isinstance(raw, dict):
            raise RegressionInputError(f'{name} item must be an object')
        block_id, text = raw.get('blockId'), raw.get('text')
        if not isinstance(block_id, str) or not block_id or len(block_id) > 64 or block_id in ids:
            raise RegressionInputError(f'{name} blockId must be unique text')
        if not isinstance(text, str):
            raise RegressionInputError(f'{name} text must be text')
        ids.add(block_id)
        total += len(text)
        blocks.append({'blockId': block_id, 'text': text})
    if total > MAX_DOC_CHARS:
        raise RegressionInputError('DOCUMENT_TOO_LARGE')
    return blocks


def diff_blocks(old, new):
    """이전 판·새 판 문단을 순서대로 맞춘다. 공백 차이는 같은 것으로 본다.

    돌려주는 항목: {'op': SAME|CHANGED|ADDED|REMOVED, 'old': [blockId], 'new': [blockId]}
    """
    a, b = [_normal(x['text']) for x in old], [_normal(x['text']) for x in new]
    ops = []
    for tag, i1, i2, j1, j2 in difflib.SequenceMatcher(None, a, b, autojunk=False).get_opcodes():
        old_ids, new_ids = [x['blockId'] for x in old[i1:i2]], [x['blockId'] for x in new[j1:j2]]
        op = {'equal': 'SAME', 'replace': 'CHANGED', 'insert': 'ADDED', 'delete': 'REMOVED'}[tag]
        ops.append({'op': op, 'old': old_ids, 'new': new_ids})
    return ops


def _changed_new_ids(ops):
    return [block_id for op in ops if op['op'] in ('CHANGED', 'ADDED') for block_id in op['new']]


# ---------------------------------------------------------------- 3. 결함 수정 여부 대조

CHECK_SYSTEM = """당신은 업체가 결함리포트를 받고 고친 문서(패치 후 판)를 검토하는 시험원 보조자다.
입력: 새 판 문서 전체(문단마다 [blockId]), 이번 판에서 바뀌거나 추가된 문단 목록, 확인할 결함 목록(리포트 내용·업체 응답).
할 일
1) checks: 결함마다 새 판에서 결함이 고쳐졌는지 판정한다.
   FIXED(지적한 문제가 새 판에서 해소됨), NOT_FIXED(그대로 남음), PARTIAL(일부만 고침·고치면서 다른 문제가 생김),
   UNSURE(새 판만으로 판단할 수 없음, 예: 프로그램 동작 확인이 필요).
   evidenceBlockId·evidenceQuote: 판정 근거가 된 새 판 문단의 id와 그 문단 원문 그대로의 인용(300자 이내).
   근거 문단을 찾지 못하면 둘 다 빈 문자열로 두고 UNSURE 로 한다.
   MISMATCH(프로그램과 문서 불일치) 결함은 문서 쪽이 리포트의 기대 내용과 맞게 바뀌었는지만 본다. 프로그램은 볼 수 없다.
   업체 응답(수정 완료·이견 등)을 근거로 삼지 않는다. 문서에 실제로 무엇이 적혔는지만 근거로 삼는다.
2) newCandidates: '바뀌거나 추가된 문단'에서만, 패치로 새로 생긴 문제(오탈자, 앞뒤가 맞지 않는 설명, 고치다 깨진 참조·번호 등)를 찾는다.
   기존 결함과 같은 문제는 넣지 않는다. 확실하지 않으면 넣지 않는다. blockId·quote 는 그 문단의 원문 그대로.
"""


def _check_schema():
    check = _schema({'defectId': {'type': 'string'}, 'verdict': {'type': 'string', 'enum': list(VERDICTS)},
                     'reason': {'type': 'string'}, 'evidenceBlockId': {'type': 'string'}, 'evidenceQuote': {'type': 'string'}})
    candidate = _schema({'blockId': {'type': 'string'}, 'quote': {'type': 'string'}, 'problem': {'type': 'string'},
                         'suggestion': {'type': 'string'}})
    return _schema({'checks': _str_list(check), 'newCandidates': _str_list(candidate)})


CHECK_SCHEMA = _check_schema()


def _defects(value):
    if not isinstance(value, list) or len(value) > MAX_DEFECTS:
        raise RegressionInputError(f'defects must be a list of at most {MAX_DEFECTS}')
    out, seen = [], set()
    for raw in value:
        if not isinstance(raw, dict):
            raise RegressionInputError('defect must be an object')
        defect_id = _text(raw.get('defectId'), 64)
        if not defect_id or defect_id in seen:
            raise RegressionInputError('defectId must be unique text')
        seen.add(defect_id)
        out.append({'defectId': defect_id, 'target': raw.get('target') if raw.get('target') in TARGETS else 'UNKNOWN',
                    'location': _text(raw.get('location'), 300), 'title': _text(raw.get('title'), 300),
                    'description': _text(raw.get('description'), 3000), 'expected': _text(raw.get('expected'), 2000),
                    'documentQuote': _text(raw.get('documentQuote'), MAX_QUOTE_CHARS),
                    'vendorStatus': raw.get('vendorStatus') if raw.get('vendorStatus') in VENDOR_STATUSES else 'NO_RESPONSE',
                    'vendorResponse': _text(raw.get('vendorResponse'), 2000)})
    return out


def clean_check(body):
    if not isinstance(body, dict):
        raise RegressionInputError('body must be an object')
    role = body.get('role')
    if role not in DOC_ROLES:
        raise RegressionInputError('role must be MANUAL or PRODUCT_DESCRIPTION')
    new = _blocks(body.get('newBlocks'), 'newBlocks')
    if not new:
        raise RegressionInputError('newBlocks is required')
    old = _blocks(body.get('oldBlocks') or [], 'oldBlocks')
    return {'role': role, 'filename': _text(body.get('filename'), 255) or ROLE_LABELS[role], 'old': old, 'new': new,
            'defects': _defects(body.get('defects') or [])}


def _find(quote, blocks):
    needle = _normal(quote)
    if not needle:
        return None
    for block in blocks:
        if needle in _normal(block['text']):
            return block['blockId']
    return None


def triage(request):
    """코드로 먼저 판정한다. 돌려주기: (확정 결과 목록, Claude에 보낼 결함 목록)."""
    settled, ask = [], []
    for defect in request['defects']:
        base = {'defectId': defect['defectId'], 'target': defect['target']}
        if defect['target'] not in (request['role'], 'MISMATCH', 'UNKNOWN'):
            settled.append(dict(base, verdict='PENDING_PATCH', source='CODE', evidenceBlockId='', evidenceQuote='',
                                reason=f"이번 패치({ROLE_LABELS[request['role']]})의 대상이 아닌 결함입니다."))
            continue
        quote = defect['documentQuote']
        hit = _find(quote, request['new']) if quote else None
        if hit and defect['target'] == request['role']:
            settled.append(dict(base, verdict='NOT_FIXED', source='CODE', evidenceBlockId=hit, evidenceQuote=quote,
                                reason='리포트가 지적한 문장이 새 판에 글자 그대로 남아 있습니다.'))
            continue
        ask.append(defect)
    return settled, ask


def _doc_text(blocks):
    return '\n'.join(f"[{b['blockId']}] {b['text']}" for b in blocks)


def _defect_text(defect):
    lines = [f"- 결함 {defect['defectId']} (대상 {defect['target']})"]
    for key, label in (('location', '위치'), ('title', '제목'), ('description', '내용'), ('expected', '기대'),
                       ('documentQuote', '지적한 문서 문장'), ('vendorResponse', '업체 응답')):
        if defect[key]:
            lines.append(f'  {label}: {defect[key]}')
    return '\n'.join(lines)


def check_content(request, ask, changed_ids):
    by_id = {b['blockId']: b for b in request['new']}
    changed = [by_id[i] for i in changed_ids]
    changed_text = _doc_text(changed) if changed else '(이전 판이 없거나 바뀐 문단이 없습니다. newCandidates 는 빈 목록으로 둡니다.)'
    defects = '\n'.join(_defect_text(d) for d in ask) or '(확인할 결함 없음. checks 는 빈 목록.)'
    return [{'type': 'text', 'text': f"[바뀌거나 추가된 문단]\n{changed_text}"},
            {'type': 'text', 'text': f"[확인할 결함]\n{defects}"}]


def verify_check(data, request, ask, changed_ids):
    """Claude 출력 검증: 모르는 결함·근거가 원문과 맞지 않는 판정을 걸러낸다. 빠진 결함은 UNSURE."""
    by_id = {b['blockId']: b['text'] for b in request['new']}
    asked = {d['defectId']: d for d in ask}
    results = {}
    for raw in (data or {}).get('checks') or []:
        if not isinstance(raw, dict) or raw.get('defectId') not in asked or raw['defectId'] in results:
            continue
        verdict = raw.get('verdict') if raw.get('verdict') in VERDICTS else 'UNSURE'
        block_id, quote = _text(raw.get('evidenceBlockId'), 64), _text(raw.get('evidenceQuote'), MAX_QUOTE_CHARS)
        reason = _text(raw.get('reason'), 1000)
        if not (block_id in by_id and quote and _normal(quote) in _normal(by_id[block_id])):
            block_id, quote = '', ''
            if verdict != 'UNSURE':
                verdict, reason = 'UNSURE', f'근거 인용을 새 판에서 확인하지 못했습니다. (제안: {raw.get("verdict")}) {reason}'.strip()
        results[raw['defectId']] = {'defectId': raw['defectId'], 'target': asked[raw['defectId']]['target'],
                                    'verdict': verdict, 'source': 'CLAUDE', 'reason': reason,
                                    'evidenceBlockId': block_id, 'evidenceQuote': quote}
    for defect_id, defect in asked.items():
        results.setdefault(defect_id, {'defectId': defect_id, 'target': defect['target'], 'verdict': 'UNSURE',
                                       'source': 'CLAUDE', 'reason': '판정 결과가 없습니다.',
                                       'evidenceBlockId': '', 'evidenceQuote': ''})
    for result in results.values():
        result['programCheckNeeded'] = result['target'] in ('MISMATCH', 'UNKNOWN')
    allowed = set(changed_ids)
    candidates = []
    for raw in (data or {}).get('newCandidates') or []:
        if not isinstance(raw, dict):
            continue
        block_id, quote = _text(raw.get('blockId'), 64), _text(raw.get('quote'), MAX_QUOTE_CHARS)
        if block_id in allowed and quote and _normal(quote) in _normal(by_id[block_id]) and _text(raw.get('problem'), 1000):
            candidates.append({'blockId': block_id, 'quote': quote, 'problem': _text(raw.get('problem'), 1000),
                               'suggestion': _text(raw.get('suggestion'), 1000)})
    return [results[d['defectId']] for d in ask], candidates


def check_document(body):
    request = clean_check(body)
    ops = diff_blocks(request['old'], request['new']) if request['old'] else []
    changed_ids = _changed_new_ids(ops)
    settled, ask = triage(request)
    claude, candidates, model, usage = [], [], None, None
    if ask or changed_ids:
        system = [CHECK_SYSTEM, f"[새 판: {ROLE_LABELS[request['role']]} {request['filename']}]\n{_doc_text(request['new'])}"]
        result = cc.structured_call(system, check_content(request, ask, changed_ids), CHECK_SCHEMA, EFFORT, MAX_TOKENS, use=USE)
        claude, candidates = verify_check(result['data'], request, ask, changed_ids)
        model, usage = result.get('model'), result.get('usage')
    order = {d['defectId']: i for i, d in enumerate(request['defects'])}
    checks = sorted(settled + claude, key=lambda c: order[c['defectId']])
    # 문단 수: 남은·바뀐·추가된 것은 새 판 기준, 지워진 것은 이전 판 기준
    summary = {op: sum(len(o['old' if op == 'REMOVED' else 'new']) for o in ops if o['op'] == op)
               for op in ('SAME', 'CHANGED', 'ADDED', 'REMOVED')}
    log.info('regression check role=%s defects=%d code=%d claude=%d candidates=%d',
             request['role'], len(checks), len(settled), len(claude), len(candidates))
    return {'promptVersion': CHECK_PROMPT_VERSION, 'role': request['role'], 'diff': {'summary': summary, 'ops': ops},
            'checks': checks, 'newCandidates': candidates, 'model': model, 'usage': usage}
