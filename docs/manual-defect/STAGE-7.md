# 7단계 — 판정 이력 반영

## 목표

같은 시험 세트에서 검토를 다시 돌려도 시험자가 이미 확인·기각한 후보를 처음 보는 것처럼 다시 판단하지 않게 한다.

1. **표시(결정적)**: 새 결과의 후보가 이 제출의 이전 판정과 같은 후보이면 `previousDecision`을 붙인다. 화면은 "이전 검토에서 확인됨/기각됨" 배지와 "새 후보만" 필터를 보여 준다. 판정을 자동으로 옮기지는 않는다(시험자가 다시 누른다 — 문서가 패치됐을 수 있으므로).
2. **Claude 맥락(비용 절감)**: 이전에 **기각한** 후보 요약을 시험 세트 맥락에 넣어, 같은 근거로 같은 후보를 다시 내지 않게 한다. 확인한 후보도 넣어 같은 결함을 중복 보고하지 않게 한다.

## 같은 후보 판단 키

- `matchKey` = SHA-256(`criterionId` + `|` + 정규화 대표 문구) 앞 24자.
  - 대표 문구: 첫 문서 근거 `quote`(공백 정리·NFC). 문서 근거가 없으면(SUMMARY·REQUEST) `title`.
  - 페이지 번호는 넣지 않는다(매뉴얼이 고쳐지면 페이지가 밀리므로).
- 키 계산은 TMS 한 곳(`ManualReviewService`)에서 한다. Python 은 키를 몰라도 된다.

## test-management-service

1. 후보 합치기(`claude()` 끝, 그리고 `options`가 있는 작업의 최종 output 저장 직전)에서 각 후보에 `matchKey`를 넣는다.
2. 이전 판정 찾기: 같은 `submission_id`의 다른 작업들의 `manual_review_decisions` + 그 작업 output 의 후보를 `matchKey`로 묶는다(예전 작업 후보에는 `matchKey`가 없으므로 그 자리에서 같은 규칙으로 계산). 같은 키가 여러 번이면 가장 최근 `decided_at`. 후보에 `previousDecision: {decision, jobId, decidedAt, qualityCharacteristic, severity}`를 붙인다.
   - 조회는 결과를 만들 때 한 번 한다(GET 마다 하지 않는다). 이후 이전 작업의 판정을 바꿔도 이미 끝난 결과는 바뀌지 않는다 — 화면에 "검토 당시 기준"이라고 적는다.
3. Claude 맥락: `context.previousDecisions = [{criterionId, decision, title, quote}]`(위와 같은 조회, 최근 순 최대 200건, quote 200자). 맥락 JSON 에 들어가므로 같은 작업의 모든 묶음에서 같다(캐시 유지). 입력 지문에도 들어간다.
4. Java 테스트: 키 계산(페이지가 달라도 같은 키, 공백 차이 무시), 이전 작업 판정이 새 결과에 `previousDecision`으로 붙음, 맥락에 `previousDecisions`가 들어감, 다른 제출의 판정은 섞이지 않음.

## manual-review-service

1. `Context` 모델에 `previousDecisions`(선택, 기본 빈 목록, 최대 200건, 각 문자열 길이 제한) 추가.
2. 지시문에 한 줄: "시험 세트 맥락의 previousDecisions 는 시험자가 이미 판정한 후보다. DISMISSED 와 같은 근거·같은 내용이면 다시 내지 않는다. CONFIRMED 와 같은 결함이면 다시 내지 않는다. 근거가 달라졌으면 낼 수 있고, 그 경우 uncertainty 에 이전 판정과 무엇이 다른지 적는다."
3. `DEFECT_PROMPT_VERSION`을 `defect-review-v2`로 올린다(지시문이 바뀌었으므로).
4. 테스트: 맥락에 previousDecisions 가 system 블록에 들어감, 프롬프트 버전.

## 프론트엔드

- 후보 카드: `previousDecision`이 있으면 배지 "이전 검토에서 확인됨"/"이전 검토에서 기각됨"과 그때의 품질 특성·정도(있으면). 툴팁·작은 글씨로 "검토 당시 기준".
- 필터에 "새 후보만"(previousDecision 없음) 추가.
- 판정을 자동으로 채우지 않는다. 다만 "결함으로 확인" 입력 영역을 열 때 현재 판정이 없고 `previousDecision`이 CONFIRMED 면 그때의 품질 특성·정도를 기본값으로 채운다(사용자가 바꿀 수 있음).

## 테스트 실행

- `COMPOSE_PROFILES=manual-review node scripts/run-all-tests.mjs manual java frontend`

## 하지 않는 것

- 판정 자동 복사, 다른 제출 간 이력 공유, 운영 적용·재빌드, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku)

- TMS: `matchKey`(기준 번호 + NFC·공백 정규화 첫 문서 인용, 없으면 제목; 페이지 제외) 를 모든 최종 후보에 저장. 같은 제출의 다른 작업 판정을 한 번에 조회해 키별 최근 판정을 `previousDecision`으로 붙임. Claude 맥락에 `previousDecisions`(최근 순 200건).
- Python: `previousDecisions` 입력(기본 빈 목록), 지시문 한 줄, `defect-review-v2`.
- 화면: "이전 검토에서 확인됨/기각됨 · 검토 당시 기준" 배지, "새 후보만" 필터, 현재 판정이 없고 이전이 CONFIRMED 일 때만 입력 기본값 채움(자동 저장 없음).
- 스펙과 다른 점(승인): `previousDecisions`는 배치 제출 때 한 번 찍어 `options`에 텍스트로 저장하고, 이어하기 때 다시 조회하지 않는다. 일시정지 중 시험자가 이전 판정을 바꿔도 입력 지문이 바뀌어 `CONTEXT_CHANGED`로 배치를 버리는 일이 없게 하기 위함. JSONB 로 저장하면 키 순서가 바뀌어 지문이 달라지는 문제를 테스트가 잡아 텍스트 저장으로 고침.
- 테스트(검토 담당 재실행): manual 93/93, Java 220건 중 218 통과·1 실패(기존 sample 파일 없음)·1 건너뜀, frontend lint·build·오류 문구 통과.
- 화면은 재빌드 전이라 실제 응답으로 확인하지 못했다.
