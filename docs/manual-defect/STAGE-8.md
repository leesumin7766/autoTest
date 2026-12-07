# 8단계 — 1-2-6 경로 (01·02만으로 06 검토)

## 목표

사용자가 직접 입력하는 단계는 01 자료 등록과 02 화면 수집의 로그인 정보뿐이다. 03~05는 시스템이 만든 결과를 시험자가 검토하는 단계다. 그래서 01·02가 끝나면 03·04·05 없이 06을 돌릴 수 있게 한다.

```
1-2-3-4-5-6   (전체 경로: 화면·동작 비교까지)
1-2-6         (바로 가는 경로: 화면 비교까지, 동작 비교는 없음)
```

07·08은 이번 범위가 아니다.

## 결정 (2026-12-07 사용자)

1. 로그인 정보만 기억한다. 사용자가 다시 입력하면 그 값으로 바꾼다. 문서가 바뀌어도 로그인 정보는 그대로 유효하다.
2. 06의 문서 ↔ 화면 비교는 02 수집 결과를 기본 근거로 쓴다. 03 승인 메뉴트리는 있으면 메뉴 위치를 덧붙이는 선택 사항이다.
3. 06의 문서 ↔ 실행 비교는 05 결과가 있을 때만 고를 수 있다.
4. 시험 세트 요약은 06을 시작할 때 없거나 오래됐으면 자동으로 만든다. 사용자가 따로 누르지 않아도 된다.
5. 06 화면에 경로 상태(무엇이 준비됐고 무엇을 고를 수 있는지)를 보여 준다.

## A. 로그인 정보와 문서 지문 분리 (test-management-service)

현재 `PlaywrightSetupService.get`은 저장된 `document_digest`가 현재 문서 지문과 다르면 `stale=true`를 돌려준다. 그러면 화면 수집(`SETUP_REQUIRED`), 05 실행(`EXECUTION_LOGIN_SETUP_MISMATCH`), 메뉴 인증 TC 문맥이 모두 막힌다.

1. `get`이 돌려주는 `stale`을 문서 지문과 무관하게 항상 `false`로 한다. `SetupView`의 필드와 API 응답 모양은 그대로 둔다(화면 호환).
2. `document_digest` 열은 저장만 계속 하고 판단에 쓰지 않는다. 마이그레이션은 하지 않는다.
3. `SETUP_REQUIRED` 문구에서 "현재 문서 기준의" 표현을 뺀다: "접속 설정을 먼저 저장해 주세요." (`RemoteCrawlService`의 직접 문구와 `TestManagementErrorCode` 둘 다)
4. 비밀번호 유지 규칙(빈 칸이면 기존 암호문 유지, 로그인 주소가 같을 때만)은 바꾸지 않는다.
5. 바꾸지 않는 것: 03 메뉴트리 생성의 `CRAWL_STALE`(문서 변경 뒤 수집 결과 재선택)과 `MENU_STALE` 규칙. 이번 단계는 06 경로만 다룬다.
6. 프론트엔드: 02 화면 수집 패널에서 `stale` 때문에 뜨던 "문서가 바뀌어 접속 설정을 다시 저장" 류의 안내가 있으면, 위 변경으로 더는 뜨지 않는지 확인만 한다(코드가 `stale`을 그대로 읽으면 손댈 필요 없음).
7. Java 테스트: 설정 저장 → 문서 변경 → `get().stale()==false`이고 화면 수집 시작이 `SETUP_REQUIRED`로 막히지 않음. 기존에 stale 을 기대하던 테스트는 새 규칙으로 고친다.

## B. 06 문서 ↔ 화면 비교의 근거를 02로 (test-management-service)

`ManualReviewService.options()`의 `DOC_MENU` 처리와 `screens()`를 바꾼다.

1. 수집 고르기: 이 제출·이 사용자의 `playwright_crawl_jobs` 중 `purpose='CRAWL' AND status='COMPLETED'`이고 수집 페이지(`playwright_crawl_pages`)가 1건 이상인 가장 최근 작업. 문서 지문은 보지 않는다(화면은 프로그램 쪽 사실이므로).
   - 없으면 새 오류 `DEFECT_REVIEW_CRAWL_REQUIRED`(409, "02 화면 수집을 완료해야 문서 ↔ 화면 비교를 할 수 있습니다.").
   - `options.crawlJobId`에 저장한다.
2. 메뉴 위치(선택): 시작 본문에 `menuJobId`가 있거나 최신 승인 메뉴가 있고, 그 메뉴가 기존 조건(APPROVED, stale 아님, MOCK 아님, PARTIAL 아님)을 모두 만족하며 **`crawlJobId`가 1에서 고른 수집과 같으면** `options.menuJobId`·`menuRevision`을 넣는다. 조건이 하나라도 안 맞으면 오류 없이 메뉴 없이 진행한다.
   - 시작 본문에 `menuJobId`를 명시했는데 조건이 안 맞으면 기존처럼 `DEFECT_REVIEW_MENU_NOT_APPROVED`(명시 선택은 존중). 명시하지 않았으면 조용히 생략.
   - `MENU_NOT_OBSERVED`는 더 쓰지 않는다. 오류 코드와 프론트 문구에서 지운다.
3. `screens(review)`:
   - 항상: `crawlJobId`의 수집 페이지 → `pages`(지금과 같은 `page:{index}` id, 주소·제목·본문 1500자).
   - 메뉴가 있으면: 지금처럼 `nodes`·`rows`를 채우고 `menuJobId`·`menuRevision`을 넣는다.
   - 메뉴가 없으면: `nodes`·`rows`는 빈 배열, `menuJobId`·`menuRevision`은 넣지 않는다(null).
   - 이어하기·배치 결과 처리 때 원본 확인: 수집 작업이 여전히 `COMPLETED`로 있어야 한다. 메뉴를 썼다면 지금 규칙(승인·stale·revision·같은 crawlJobId) 그대로. 어긋나면 `CONTEXT_CHANGED`.
4. 입력 지문과 맥락 JSON은 `screens` 내용이 들어가므로 그대로 두면 된다. 메뉴가 없는 경우와 있는 경우가 다른 지문이 되는지만 테스트로 확인한다.
5. 후보 화면 근거 검증(Python 쪽)은 `nodes`·`pages`의 id 만 받으므로, 메뉴가 없으면 `PAGE` 근거만 남는다. 그 자체로 정상이다.

## C. 06 문서 ↔ 실행 비교 (test-management-service, 프론트)

- 서버 규칙(05 실행이 COMPLETED/PARTIAL 이고 판정 1건 이상, 아니면 `EXECUTION_NOT_AVAILABLE`)은 그대로 둔다.
- 화면은 이미 사용 불가 시 체크를 막는다. 안내 문구를 "05 시험 실행 후 사용할 수 있습니다"로 맞춘다.

## D. 시험 세트 요약 자동 생성 (test-management-service, 프론트)

요약은 Claude 검사(TYPO, DOC_CONTENT, DOC_MENU, DOC_EXECUTION)의 맥락과 DOC_DOC 후보에 쓰인다. EOL 은 쓰지 않는다.

1. 요약이 필요한 검사: `TYPO, DOC_CONTENT, DOC_DOC, DOC_MENU, DOC_EXECUTION` 중 하나라도 고른 경우. EOL 만 고르면 요약을 확인하지도 만들지도 않는다(`options.summaryId` 없음).
2. 시작 때(`options()`):
   - 최신 요약(`summaries.fresh(id)`)이 있으면 지금처럼 `options.summaryId`에 넣는다.
   - 없으면 `TEST_SET_SUMMARY_REQUIRED`를 던지지 않고 `summaries.start(id, member)`를 부른다(이미 진행 중이면 그것을 돌려주고, 같은 지문의 완료본이 있으면 그것을 돌려주는 기존 동작). 응답이 완료본이면 그 `summaryId`를 넣고, 아니면 `options.summaryPending=true`로 둔다.
   - `summaries.start`가 오류를 던지면(읽을 문서 없음 등) 그 오류를 그대로 돌려준다.
3. 작업 진행(`analyze`): 요약이 실제로 필요한 지점(Claude 맥락 만들기, DOC_DOC 후보 합치기) **앞**, 페이지 추출이 끝난 뒤에 기다린다.
   - `options.summaryId`가 없으면 stage `SUMMARY_WAITING`으로 바꾸고 10초 간격으로 `summaries.fresh(id)`를 본다.
   - 생기면 `options.summaryId`를 DB 의 `options`에 저장하고 `summaryPending`을 지운 뒤 계속한다.
   - 이 제출의 가장 최근 요약이 `FAILED`이면 작업을 실패로 끝낸다. 오류 코드 `TEST_SET_SUMMARY_FAILED`(새 코드, 문구: "시험 세트 요약을 만들지 못했습니다. 01 자료 등록에서 요약 상태를 확인하세요.").
   - 기다리는 상한 60분. 넘으면 `TEST_SET_SUMMARY_FAILED`.
   - 일시정지 요청이 오면 기존 일시정지 경로를 따른다. 이어하기 때 `summaryId`가 아직 없으면 다시 기다린다.
4. `TEST_SET_SUMMARY_REQUIRED` 오류 코드는 더 이상 시작에서 던지지 않는다. 코드는 지우고 프론트 문구도 지운다(다른 곳에서 쓰면 남긴다 — 구현자가 확인).
5. 진행 화면 문구: stage `SUMMARY_WAITING` → "시험 세트 요약을 만드는 중".

## E. manual-review-service (Python)

1. `Screens.menuJobId`·`menuRevision`을 선택(기본 None)으로 바꾼다. `nodes`·`rows`는 빈 목록 허용(이미 허용이면 그대로).
2. 지시문의 화면 근거 줄에 한 문장 추가: "screens.nodes 와 rows 가 비어 있으면 메뉴 위치 정보 없이 수집 페이지만 있는 것이다. 이때는 pages 의 문구만 근거로 쓰고 메뉴 위치를 추정하지 않는다."
3. 지시문이 바뀌므로 `DEFECT_PROMPT_VERSION`을 `defect-review-v3`로 올린다.
4. 테스트: 메뉴 없는 screens(빈 nodes·rows, menuJobId 없음) 요청이 검증을 통과하고 PAGE 근거 후보가 남는다. 프롬프트 버전.

## F. 06 화면 (frontend `ManualReviewPanel.tsx`)

1. 준비 상태 조회의 메뉴 항목을 수집 항목으로 바꾼다: `GET /api/submissions/{id}/playwright-crawls`에서 완료된 CRAWL 수집이 있는지로 `crawl` 사용 가능 여부를 정한다. 03 승인 메뉴트리 조회는 "메뉴 위치 포함 여부" 표시에만 쓴다.
2. 준비 상태 목록(경로 상태):
   - "01 자료 등록": 매뉴얼 등록됨(이 화면에 들어왔으면 충족).
   - "시험 세트 요약": 있음 / 생성 중 / **없음 — 검토를 시작하면 자동으로 만듭니다**. "01 자료 등록으로 이동" 버튼은 없앤다.
   - "02 화면 수집": 완료(수집 시각) / 없음 — "02 화면 수집으로 이동" 버튼. 03 승인 메뉴트리가 같은 수집으로 있으면 "03 승인 메뉴트리의 메뉴 위치 포함" 한 줄.
   - "05 시험 실행": 지금과 같음, 없으면 "05 시험 실행 후 사용할 수 있습니다".
3. 시작 막힘 조건에서 요약 상태(required/running)를 뺀다. 요약은 서버가 기다린다.
4. `DOC_MENU` 체크의 조건을 `crawl`로 바꾸고, 이름은 "설명서 ↔ 실제 화면(02 수집)"으로.
5. 02 이동 버튼에 쓸 콜백이 패널에 없으면 `App.tsx`에서 `onCrawl` 같은 이름으로 넘긴다(기존 `onDocuments`와 같은 방식).
6. `serviceErrorMessages.ts`: `DEFECT_REVIEW_CRAWL_REQUIRED`, `TEST_SET_SUMMARY_FAILED` 추가. `MENU_NOT_OBSERVED`, `TEST_SET_SUMMARY_REQUIRED` 제거(쓰는 곳이 없을 때). 패널의 `readinessErrors`도 맞춘다.
7. 진행 stage 문구에 `SUMMARY_WAITING` 추가.

## 테스트 실행

- `COMPOSE_PROFILES=manual-review node scripts/run-all-tests.mjs manual java frontend`
- Java 새 테스트(최소):
  - 설정 저장 뒤 문서 변경해도 stale 아님, 수집 시작이 막히지 않음.
  - 03 없이 02 수집만 있을 때 DOC_MENU 시작 성공, 맥락 `screens`에 pages 있고 nodes·rows 비어 있고 menuJobId 없음.
  - 02 수집이 없으면 `DEFECT_REVIEW_CRAWL_REQUIRED`.
  - 승인 메뉴가 같은 수집이면 menuJobId 가 붙고, 다른 수집이면 조용히 빠짐.
  - 요약 없이 시작 → 작업 생성, 요약 완료 뒤 진행해 summaryId 저장. 요약 FAILED 면 `TEST_SET_SUMMARY_FAILED`.
  - EOL 만 고르면 요약 없이 끝까지 진행.
- 기존 알려진 실패(MenuTcGeneratorTest.fourProductSampleSheetsProduceIndependentTraceableTcWorkbooks, sample 파일 없음)는 그대로 둔다.

## 하지 않는 것

- 03 메뉴트리·04 TC·05 실행 흐름 변경, 03의 CRAWL_STALE/MENU_STALE 규칙 변경, 07·08, DB 마이그레이션, 운영 적용·재빌드, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku 2명 — 서버 A~E, 화면 F)

- A: 접속 설정 `stale`은 항상 false. `document_digest`는 저장만 한다. `SETUP_REQUIRED` 문구에서 "현재 문서 기준의"를 뺐다(서버·화면 문구 둘 다).
- B: DOC_MENU 는 이 사용자의 완료된 CRAWL 중 수집 페이지가 있는 가장 최근 것을 `options.crawlJobId`로 쓴다. 승인 메뉴는 조건을 모두 만족하고 같은 수집일 때만 붙인다. `menuJobId`를 직접 고른 경우에만 `DEFECT_REVIEW_MENU_NOT_APPROVED`. `MENU_NOT_OBSERVED` 삭제.
- D: 요약이 필요한 검사가 있을 때만 시작 시 `fresh` → 없으면 `summaries.start`. 미완료면 `summaryPending`. 페이지 추출 뒤 `SUMMARY_WAITING`에서 10초 간격·60분 상한으로 기다리고, 일시정지를 따른다. 최근 요약이 FAILED 이거나 상한을 넘으면 `TEST_SET_SUMMARY_FAILED`. `TEST_SET_SUMMARY_REQUIRED` 삭제.
- E: `Screens.menuJobId/menuRevision` 선택, 지시문 한 문장, `defect-review-v3`.
- F: 준비 상태를 01 / 요약 / 02 / (03 메뉴 위치) / 05 순으로 표시. 요약 상태로 시작을 막지 않는다. DOC_MENU 는 02 수집 기준.
- 스펙과 다른 점(승인):
  - `TestSetSummaryService.start`가 바깥 트랜잭션 안에서 불리면 커밋 뒤에 작업을 시작한다(06 시작 트랜잭션 안에서 만든 요약 행을 작업 스레드가 읽을 수 있게).
  - 화면의 요약 상태에 "문서가 바뀌어 오래됨"을 따로 둔다.
  - 검토 담당 수정: 화면이 02 수집 가능 여부를 최근 작업 1건으로만 보던 것을, 서버와 같은 기준(완료된 수집 목록 = functional-menu 의 `crawls`)으로 바꿨다. 최근 수집이 진행 중이거나 실패해도 이전 완료 수집으로 검토할 수 있고, 그 사실을 함께 표시한다.
- 남은 점: 요약 대기 중 일시정지했다가 그사이 요약이 실패하면, 이어하기는 바로 `TEST_SET_SUMMARY_FAILED`로 끝난다(요약을 다시 만들지 않음). 새로 시작하면 요약부터 다시 만든다.
- 테스트(검토 담당 재실행): manual 97/97, Java 238건 중 232 통과·1 실패(기존 sample 파일 없음)·5 건너뜀, frontend lint·build·오류 문구·오류 안내 4/4 통과.
- 화면은 재빌드 전이라 실제 응답으로 확인하지 못했다.
