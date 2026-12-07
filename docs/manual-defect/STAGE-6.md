# 6단계 — 06 매뉴얼 검토 화면

## 목표

5단계 백엔드에 맞춰 `frontend/src/ManualReviewPanel.tsx`를 고친다. 시험자는 검사 항목을 고르고, 근거 자료 준비 상태를 보고, 결과 후보를 **문서 근거 ↔ 프로그램 근거**로 나란히 보며, 결함 대상·품질 특성·결함 정도를 정해 판정한다. Claude는 어느 쪽이 틀렸는지 정하지 않는다는 점을 화면 문구로도 지킨다.

백엔드 계약은 [STAGE-5.md](STAGE-5.md)의 "후보 형식", 시작 본문 `{checks, menuJobId?, executionRunId?}`, 판정 본문 `{decision, note?, targets?, qualityCharacteristic?, severity?}`를 그대로 쓴다. 백엔드는 바꾸지 않는다.

## 1. 시작 영역

1. **근거 자료 준비 상태** (패널이 보일 때 한 번, 그리고 "새로고침"에서 다시 조회):
   - 시험 세트 요약: `GET /api/submissions/{id}/test-set-summary` → 최신이 COMPLETED이고 `stale === false`면 "준비됨", 아니면 "필요 — 01 자료 등록에서 시험 세트 요약을 만들어 주세요"(01로 이동 버튼, 기존 `onDocuments`). 요약이 준비되지 않으면 시작 버튼 비활성.
   - 화면 수집 결과(승인 메뉴트리): `GET /api/submissions/{id}/functional-menu`(작업 id 없이). 응답에서 현재 작업이 APPROVED이고 stale 아님이며 `crawlJobId`가 있으면 "사용 가능 (revision n)". 아니면 이유(미승인 / 업로드 메뉴라 화면 수집 없음 / 없음).
   - 05 시험 실행 결과: `GET /api/submissions/{id}/executions`(run 없이). 최신 실행이 COMPLETED/PARTIAL이고 판정된 항목(P/F/N/A)이 있으면 "사용 가능 (판정 n건)".
   - 응답 필드 이름은 실제 응답을 확인해서 쓴다(메뉴: `FunctionalMenuService.status`, 실행: `TestExecutionService.status`). 조회 실패는 "확인하지 못함"으로 두고 시작은 막지 않는다(서버가 최종 판단).
2. **검사 항목 선택** (체크박스, 설명 한 줄씩):
   | 값 | 이름 | 설명 | 기본 |
   |---|---|---|---|
   | TYPO | 오탈자·용어 표기 | 철자·띄어쓰기·같은 대상의 다른 표기 | 켬 |
   | EOL | 지원 종료 SW 표기 | 기준표(lifecycle.json)로 코드 판단 | 켬 |
   | DOC_CONTENT | 설명서 필수 내용 | 목차·공급자·지원·설치·문제해결 정보 등 누락 | 켬 |
   | DOC_DOC | 문서 간 차이 | 시험 세트 요약의 문서 간 차이·업체 요청 후보 | 켬 |
   | DOC_MENU | 설명서 ↔ 실제 화면 | 메뉴 경로·버튼명·화면 구성 차이 | 사용 가능할 때만 선택 가능, 기본 끔 |
   | DOC_EXECUTION | 설명서 ↔ 시험 실행 결과 | 설명서 동작과 05 실행 결과 차이 | 사용 가능할 때만 선택 가능, 기본 끔 |
   - 하나도 고르지 않으면 시작 비활성. 시작 시 본문 `{checks}`로 POST(메뉴·실행 id는 보내지 않는다 — 서버가 최신을 쓴다).
3. 비용 안내 한 줄: "Claude 검사는 배치로 처리해 비용을 줄입니다. 결과까지 수 분~수 시간 걸릴 수 있으며, 화면을 닫아도 서버에서 계속 진행됩니다."
4. 기존 문구 중 사실과 달라진 것을 고친다: "화면 수집이나 05 시험 실행 없이…", "로컬 OCR·Qwen", "오탈자 검토는 로컬…" 등. 오탈자는 Claude가 한다. PDF 추출·OCR은 여전히 로컬.
5. 시작 오류 코드별 안내(기존 `failures` 맵처럼): `TEST_SET_SUMMARY_REQUIRED`, `DEFECT_REVIEW_MENU_NOT_APPROVED`, `MENU_NOT_OBSERVED`, `EXECUTION_NOT_AVAILABLE`, `MANUAL_REVIEW_CHECKS_INVALID`. 서버 메시지가 있으면 그것을 쓴다(현재 `ApiError` 처리 방식 확인).

## 2. 진행 표시

- 새 단계 문구: `CLAUDE_SUBMITTING` "Claude 검토 요청 중", `CLAUDE_WAITING` "Claude 검토 대기 중(배치 처리)", `CLAUDE_VERIFYING` "근거 확인·후보 정리 중". Claude 단계에서는 "현재 n / m페이지" 대신 단계 문구만.
- 새 실패 코드 문구: `FINGERPRINT_CHANGED`, `CLAUDE_BATCH_TIMEOUT`, `PAGE_TEXT_UNAVAILABLE`, `CLAUDE_AUTH`, `CLAUDE_RATE_LIMIT`, `CLAUDE_UNAVAILABLE`, `CLAUDE_NOT_CONFIGURED`, `INPUT_TOO_LARGE`, `CONTEXT_CHANGED`(근거 자료가 바뀜으로 문구 보강). 모르는 코드는 기존 기본 문구.

## 3. 결과 영역

1. 요약 줄: 페이지 수, 검사 항목(`output.options.checks` 이름), 후보 수, Claude 사용 모델·토큰(입력/캐시 읽기/출력), 근거 미확인으로 뺀 수(`output.claude.unverified.length`), 실패 묶음(`output.claude.failures` → "p3-8 페이지: 실패 코드"). `output.claude.fingerprint`에 `mode:mock`이 있으면 눈에 띄는 배지 "MOCK 결과 — 실제 분석 아님".
2. 경고: 기존 `warnings` 그대로. `PAGE_TEXT_UNAVAILABLE:pN`은 "N페이지 글자를 읽지 못해 Claude 검토에서 빠짐"으로 보여 준다.
3. 필터: 기준 묶음(전체 / 오탈자·표기 / 설명서 내용 / 화면 불일치 / 실행 불일치 / 문서 간 차이 / 업체 요청 / 지원 종료 / 기타), 판정 상태(전체 / 미판정 / 확인 / 기각). 묶음은 `criterionId`로 정한다(TYPO 범위 D-DOC-16·D-CON-02~04, CONTENT D-DOC-01~18 중 나머지, MENU D-CON-01·06·D-UI-*·D-DOC-17·18 등 — STAGE-5 표와 같게. 겹치면 앞의 것).
4. **후보 카드**:
   - 머리: 기준 번호 + 기준 이름(아래 4번 표), 제목, 출처 배지(Claude / 코드 / 시험 세트 요약), "확인 필요".
   - 결함 대상 제안: `targets`를 칩으로.
   - 설명(`description`), 오탈자면 `원문 → 제안`.
   - **근거 2열**: 왼쪽 "문서 근거"(설명서 p.N 인용들 + `evidence.documents`의 다른 상담자료 인용, 역할 이름 한글), 오른쪽 "프로그램 근거"(화면: 노드 위치·수집 페이지 제목 + 인용 / 실행: TC ID + 인용). 오른쪽이 비면 "프로그램 근거 없음(문서만으로 제시된 후보)". 두 열 위에 고정 문구: "서로 다르게 기재·관찰된 내용입니다. 어느 쪽을 고칠지는 시험자가 판단합니다."
   - `coverage`, `uncertainty`가 있으면 작은 글씨로.
   - 업체 요청(REQUEST) 카드는 근거 2열 대신 "자료에 없어 업체에 요청할 정보"와 이유.
   - 예전 형식 후보(`type` TYPO/EOL_SOFTWARE이고 `evidence` 없음)는 지금처럼 보여 준다(이전 검토 이력 호환).
   - 지원 종료 후보의 공식 기준 링크는 지금과 같게(허용 도메인 검사 유지).
5. **판정 입력** (카드 아래):
   - "결함으로 확인" / "결함 아님으로 기각" / "판정 취소". 기존 "문서 결함으로 확인" 문구는 바꾼다(문서·프로그램을 단정하지 않음).
   - "결함으로 확인"을 누르면 그 자리에서 입력 영역을 펼친다: 결함 대상(후보의 `targets`를 기본값으로 한 편집 가능한 목록, 추가·삭제, 각 200자, 최대 10개), 품질 특성(선택: 기능적합성 FUNCTIONAL_SUITABILITY, 성능효율성 PERFORMANCE_EFFICIENCY, 호환성 COMPATIBILITY, 사용성 USABILITY, 신뢰성 RELIABILITY, 보안성 SECURITY, 유지보수성 MAINTAINABILITY, 이식성 PORTABILITY, 일반적 요구사항 GENERAL_REQUIREMENTS), 결함 정도(H/M/L 라디오), 메모(500자). "저장"으로 PUT. 품질 특성·정도는 비워도 저장할 수 있지만, 비어 있으면 카드에 "품질 특성·정도 미정" 표시.
   - 저장된 판정은 카드에 요약 표시(대상 칩, 품질 특성 한글, 정도) + "수정" 버튼.
   - 품질 특성은 화면이 추천하지 않는다(사용자 결정).
6. 근거 미확인 목록(접기): `output.claude.unverified`를 기준 번호·제목·이유 코드 한글(NO_VERIFIED_EVIDENCE 근거 인용 확인 실패, NO_DOCUMENT_EVIDENCE 설명서 근거 없음, PROGRAM_EVIDENCE_REQUIRED 프로그램 근거 필요, TYPO_NOT_IN_QUOTE 오탈자 원문이 인용에 없음, OUT_OF_SCOPE 선택하지 않은 검사 범위)로. 판정 버튼 없음.

## 4. 기준 이름 표

`frontend/src/defectCriteria.ts`에 `manual-review-service/defect-criteria.md` 4.1~4.3 표의 번호·결함 이름을 그대로 옮긴 상수(+ `OTHER` "기준 외 후보", `REQUEST` "업체 요청", 묶음 판정 함수). 파일 머리 주석에 원본 경로와 "기준 파일을 바꾸면 함께 고친다"를 적는다.

## 5. 기타

- 새 CSS는 `workspace.css`에 기존 `manual-review-*` 이름 규칙으로. 2열은 좁은 화면(<900px)에서 세로로.
- 접근성: 판정 그룹 `role="group"`·`aria-label`, 펼친 입력에 라벨, 상태 문구 `role="status"`.
- 기존 동작 유지: 일시정지·이어하기·이력 선택·다른 작업 실행 중 안내·폴링 간격.
- `ManualReviewPanel.tsx`가 너무 길어지면 후보 카드·판정 입력을 `ManualReviewCandidate.tsx`로 나눈다.

## 테스트

- `node scripts/run-all-tests.mjs frontend`(lint·build) 통과.
- 개발 화면 서버(포트 5175)는 운영 구성 API(5단계 반영 전 백엔드)에 붙어 있으므로 새 백엔드 응답을 실제로 볼 수 없다. 화면은 lint·build와 코드 검토로 확인하고, 실행 중 서버에서 06 탭이 예전 이력을 깨지지 않고 보여 주는지만 확인한다.

## 하지 않는 것

- 백엔드 변경, 7단계(판정 이력 반영), 보고서 내보내기, 운영 재빌드, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku)

- `ManualReviewPanel.tsx`(재작성): 근거 자료 준비 상태 3종, 검사 항목 선택(화면·실행 대조는 사용 가능할 때만), 시작 본문 `{checks}`, Claude 단계 문구, 새 실패 코드 문구, 결과 요약(모델·토큰·근거 미확인 수·실패 묶음·MOCK 배지), 기준 묶음·판정 상태 필터, 근거 미확인 목록. 일시정지·이어하기·이력·다른 작업 안내·폴링 유지.
- `ManualReviewCandidate.tsx`(신규): 기준 번호·이름, 출처, 대상 칩, 문서 근거 ↔ 프로그램 근거 2열, 업체 요청 카드, 예전 형식 후보 표시, 판정 입력(대상 편집·품질 특성·정도·메모, "결함으로 확인"은 입력 영역을 열고 "저장"에서 저장).
- `defectCriteria.ts`(신규), `serviceErrorMessages.ts`(5단계 오류 코드 7개 문구 추가 — 빠져 있어 오류 문구 일치 검사가 실패하던 것), `workspace.css`.
- 검토 중 수정 1건(검토 담당 직접): "서로 다르게 기재·관찰된 내용입니다…" 고정 문구가 오탈자·누락 후보에도 붙던 것을, 프로그램 근거가 있거나 서로 다른 문서 인용이 있는 후보에만 붙게 했다.
- 테스트: frontend lint(경고 56, 오류 0)·build·오류 문구 일치 통과. 개발 화면(5175)에서 06 탭이 오류 없이 열림(제출 미선택 상태). 새 백엔드 응답은 재빌드 전이라 화면에서 확인하지 못했다.
