# 9단계 — 참고 자료(메모리)와 검토 대상 분리, 형식 무관 검토

## 왜 다시 만드는가

8단계까지는 (1) 6종 자료를 한 번 요약해 "메모리"로 쓰고, (2) 06은 PDF 매뉴얼만 페이지별로 OCR 해서 검토했다. 운영 실제 호출에서 요약 단계가 Claude API 의 답변 형식 크기 제한(`compiled grammar is too large`)에 걸려 06 전체가 실패했다. 또 요약·문서 간 비교는 사용자가 원한 구조가 아니었다.

## 사용자 결정 (2026-12-07, 이 단계의 기준)

1. **01에 올리는 6종 문서는 Claude 가 시험 세트를 알기 위한 참고 자료(메모리)다.** 상담서·시험합의서·기능리스트·사용자 매뉴얼·제품 정보 기재사항·제품설명서.
2. **결함 후보로 내보낼 문서(검토 대상)는 사용자 매뉴얼과 제품설명서뿐이다.**
3. **시험합의서는 절대 변경되지 않는다.** 기능리스트는 시험자가 직접 쓴다. 둘 다(그리고 나머지 참고 자료도) 결함 대상이 되지 않는다.
4. **Claude 는 6종을 참고해서, 매뉴얼·제품설명서의 오탈자와 프로그램(02 화면, 05 실행)과 다른 내용을 찾는다.** 참고 자료와 다르게 적힌 내용도 매뉴얼·제품설명서 쪽 후보로 낸다.
5. **파일 형식에 묶이지 않는다.** 모든 문서는 docx·pdf·txt·xlsx 등일 수 있다. 업로드 때 추출한 글자(`submission_files.extracted_text`)를 공통 입력으로 쓴다. 업로드는 PDF·Word(doc/docx)·Excel(xls/xlsx)·HWP(hwp/hwpx)·**TXT** 를 받는다(TXT 는 9단계에서 추가: BOM 이 있으면 따르고, 없으면 UTF-8 → 깨지면 MS949 로 읽는다).

## 바뀌는 구조

```
[참고 자료 — 캐시]  6종 문서의 추출 글자 전체 (형식 무관)
        │
[검토 대상]        사용자 매뉴얼, 제품설명서 (등록된 것만, 형식 무관) → 문단 블록으로 나눔
        │  ↔ 비교
[프로그램]         02 수집 화면(필수 아님), 05 실행 결과(있을 때만)
        ▼
후보: 오탈자·필수 내용 누락·지원 종료 SW(코드)·참고 자료와 다름·화면과 다름·실행과 다름
결함 대상: [사용자취급설명서] / [제품설명서] / [프로그램…] 만
```

없애는 것: 시험 세트 요약(서버·화면·Python 전부), DOC_DOC(문서 간 차이) 검사, 06 의 PDF 전용 페이지 추출·OCR 경로 호출.

## A. 결함 기준 (`manual-review-service/defect-criteria.md` → v2)

이미 검토 담당이 고쳐 둔다(구현자는 읽기만). 요점:
- 참고 자료와 검토 대상 구분, 결함 대상은 매뉴얼·제품설명서·프로그램만.
- 시험합의서·기능리스트 등 참고 자료는 고칠 대상이 아니다. 검토 대상이 참고 자료와 다르면 검토 대상 쪽 후보(참고 자료 인용을 근거로).
- 검토 대상 ↔ 프로그램이 다르면 지금처럼 어느 쪽이 틀렸는지 단정하지 않는다.
- 위치 표기: 문서 종류 + 블록 번호(+ 원문 인용). 페이지는 원문에서 확인될 때만.
- D-CON-05 를 "검토 대상과 참고 자료 불일치"로 바꾼다.

## B. test-management-service

### B1. 입력 문서
- 참고 자료: 이 제출의 `submission_files` 중 6개 역할(`AGREEMENT, FUNCTION_LIST, MANUAL, CONSULTATION, PRODUCT_INFO, PRODUCT_DESCRIPTION`)이고 `status=PARSED`, `extracted_text`가 비어 있지 않은 것. 역할마다 최신 1건(기존 조회 규칙 재사용).
- 검토 대상: 그중 `MANUAL`, `PRODUCT_DESCRIPTION`.
- 검토 대상이 하나도 없으면 시작 거절: 새 오류 `MANUAL_REVIEW_TARGET_REQUIRED`(409) "사용자 매뉴얼 또는 제품설명서를 01 자료 등록에서 등록·처리해 주세요."
- PDF 전용 검사(`MANUAL_REVIEW_PDF_REQUIRED`), 50 MiB 제한, PDF 바이트 읽기는 06 에서 없앤다. 쓰는 곳이 없어진 오류 코드는 지운다(`MANUAL_REVIEW_DOCUMENT_REQUIRED`는 다른 곳에서 쓰면 남긴다).
- 참고 자료 글자 합계 상한: 환경변수 `MANUAL_REVIEW_REFERENCE_MAX_CHARS`(기본 300000). 넘으면 시작 거절 `MANUAL_REVIEW_REFERENCE_TOO_LARGE`(409) "참고 자료 글자 수가 너무 많습니다(최대 N자). 문서를 나눠 등록하거나 관리자에게 문의해 주세요." 자르지 않는다(잘린 자료로 판단하면 결과가 조용히 바뀌므로).

### B2. 작업 기록
- `manual_review_jobs`의 기존 열을 이렇게 쓴다(마이그레이션 없음): `manual_file_id` = 검토 대상 중 MANUAL 우선, 없으면 PRODUCT_DESCRIPTION 의 file id. `filename` = 검토 대상 파일명들을 " · "로 이은 것. `hash` = 입력 지문(참고 자료·검토 대상 각각의 역할·file id·글자 SHA-256 을 역할 순으로 이은 것의 SHA-256).
- `options`에 `targets`([{role,fileId,filename}])와 `references`([{role,fileId,filename,chars}])를 남긴다(글자 본문은 저장하지 않는다).
- 화면의 "오래됨(stale)" 판단: 현재 입력 지문 ≠ 작업 `hash`. (기존 manualFileId 비교를 바꾼다)
- 이어하기 때 입력 지문이 다르면 `MANUAL_REVIEW_INPUT_CHANGED`(기존 코드).

### B3. 진행 흐름 (`analyze`)
1. stage `PREPARING`: 검토 대상 글자를 블록으로 나눈다.
   - 빈 줄로 문단을 구분하고, 한 문단의 줄들을 공백으로 이어 최대 1000자 블록으로 채운다(넘으면 새 블록). 1000자보다 긴 줄은 문장 경계 근처에서 자른다. 표·엑셀처럼 줄이 많은 글자도 같은 규칙. (검토 서비스 블록 수 상한 5000 때문에 줄마다 블록을 만들지 않는다)
   - `blockId` = 역할 접두어 + 순번: 매뉴얼 `M-1, M-2…`, 제품설명서 `P-1…`.
   - 블록은 저장하지 않고 매번 같은 규칙으로 다시 만든다(같은 글자 → 같은 블록). 규칙 버전 `BLOCK_RULES_VERSION="text-blocks-v1"`을 입력 지문에 넣는다.
2. `EOL` 검사를 고르면 manual-review-service 의 새 글자 기반 지원 종료 검사(C3)를 부른다. 결과 후보에 블록 위치를 붙인다.
3. Claude 검사(`TYPO, DOC_CONTENT, DOC_REFERENCE, DOC_MENU, DOC_EXECUTION` 중 하나라도)를 고르면 기존 배치 흐름(제출 1회, batchId 저장, 30초 조회, 이어하기는 같은 배치, `CONTEXT_CHANGED`/`FINGERPRINT_CHANGED`, previousDecisions, matchKey)을 그대로 쓰되 본문이 바뀐다(C1).
4. 끝나면 지금처럼 후보를 합쳐 저장한다. 진행률은 페이지 대신 단계로 보여 준다(`currentPage/totalPages`는 0 으로 둔다).
- 페이지 단위 처리(`/prepare`, `/page` 호출, `manual_review_pages`, `document_page_extractions` 캐시 사용, OCR 바쁨 처리)는 06 에서 호출하지 않는다. 그 때문에 쓰이지 않게 된 TMS 코드는 지운다.

### B4. 검사 항목
- `CHECKS = TYPO, EOL, DOC_CONTENT, DOC_REFERENCE, DOC_MENU, DOC_EXECUTION`. `DOC_DOC` 삭제(요청에 오면 `MANUAL_REVIEW_CHECKS_INVALID`).
- 기본값: `TYPO, EOL, DOC_CONTENT, DOC_REFERENCE`.
- `DOC_MENU`(02 수집, 03 메뉴 위치 선택)와 `DOC_EXECUTION`(05) 조건은 8단계 그대로.

### B5. 시험 세트 요약 삭제
- `TestSetSummaryService`, 그 컨트롤러·엔드포인트(`/test-set-summary`), 06 의 요약 대기(`SUMMARY_WAITING`, `awaitSummary`, `summaryPending`, `summaryId`), 요약 후보(`summaryCandidates`), 관련 오류 코드(`TEST_SET_SUMMARY_*`)와 테스트를 지운다.
- DB 표 `test_set_summaries`는 지우지 않는다(마이그레이션 없음, 남은 데이터는 쓰지 않음).

### B6. 후보
- Claude 후보의 문서 근거: `evidence.document = [{role, blockId, quote}]`. role 은 6종 중 하나(참고 자료 인용 허용). 검토 대상 블록 인용이면 blockId 필수.
- `targets` 표기는 `[사용자취급설명서 M-12]`, `[제품설명서 P-3]`, `[프로그램>…]` 형식. 참고 자료(시험합의서·기능리스트 등)를 가리키는 대상은 버린다(Python 검증에서, C2).
- matchKey 규칙은 그대로(기준 번호 + 첫 문서 인용).

## C. manual-review-service (Python)

### C1. 06 배치 요청 본문
```
{ jobId, attempt, checks,
  references: [{role, filename, text}],          # 6종 참고 자료 전체 글자
  targets:    [{role, filename, blocks:[{blockId, text}]}],
  context:    {screens|null, execution|null, previousDecisions} }
```
- 묶음: 검토 대상 블록을 순서대로 40,000자·묶음으로 나눈다(대상 문서가 바뀌면 새 묶음). customId 는 지금처럼.
- system 블록 순서: [결함 기준] → [참고 자료 `<reference role="…" filename="…">…</reference>`] → [`<test-set-context>` JSON(screens·execution·previousDecisions)]. 마지막 블록에만 cache_control(1시간). 참고 자료와 맥락은 모든 묶음에서 같으므로 캐시가 맞는다.
- user 내용: 이 묶음의 검토 대상 블록 `[M-12] 텍스트` 줄들과 문서 이름.
- 지시문 요점(새로 쓴다):
  - 참고 자료는 시험 세트를 이해하기 위한 자료다. 참고 자료 자체의 결함은 내지 않는다. 시험합의서는 변경되지 않는다.
  - 후보는 이 묶음의 검토 대상(매뉴얼 또는 제품설명서) 블록에 대한 것만 낸다. 결함 대상은 그 문서 또는 프로그램.
  - 검토 대상이 참고 자료와 다르면 D-CON-05 로, 검토 대상 인용과 참고 자료 인용을 둘 다 근거로 단다.
  - 검토 대상과 프로그램이 다르면 어느 쪽이 틀렸는지 단정하지 않는다(기존 문장 유지).
  - 근거 인용은 해당 블록·참고 자료 본문에 그대로 있는 200자 이하 구절.
- 출력 스키마는 지금 06 스키마를 바탕으로 문서 근거만 `{role, blockId|null, quote}`로 바꾼다. **스키마는 작게 유지한다**(enum 반복을 늘리지 않는다).
- `DEFECT_PROMPT_VERSION = 'defect-review-v4'`. 지문에 블록 규칙 버전과 참고 자료 SHA 가 들어가게 한다(TMS 입력 지문에 이미 있으면 중복 무방).

### C2. 결과 검증
- 문서 근거: role 이 참고 자료면 그 참고 자료 글자에, 검토 대상이면 해당 blockId 블록 글자에 인용이 그대로(공백·NFC 정규화) 있어야 한다. 아니면 그 근거를 버린다.
- 검토 대상 블록 근거가 하나도 없는 후보는 `NO_DOCUMENT_EVIDENCE`로 미확인(지금 규칙 유지). 프로그램 근거가 필요한 기준(D-CON-01, D-UI-*, D-FN-01)은 지금처럼.
- `targets`에서 참고 자료(시험합의서·기능리스트·상담서·제품 정보 기재사항)를 가리키는 항목은 지운다. 남는 게 없으면 근거 블록의 문서로 `[사용자취급설명서 M-n]`/`[제품설명서 P-n]`을 넣는다.
- `TYPO_NOT_IN_QUOTE`, `OUT_OF_SCOPE` 등 기존 이유 유지.

### C3. 글자 기반 지원 종료 검사
- `POST /eol/check` `{asOf, blocks:[{role, blockId, text}]}` → `{candidates:[…]}`. 지금 페이지 검토 안의 `lifecycle.json` 판단 코드를 그대로 재사용하고, 위치는 `{role, blockId}`.

### C4. 요약 삭제
- `summaries.py`와 요약 엔드포인트·테스트를 지운다. `defect_review.py`가 쓰던 공용 함수(`_list, _normal, _obj`)는 `defect_review.py`나 작은 공용 모듈로 옮긴다.
- 페이지 OCR 엔드포인트(`/prepare`, `/page` 등)와 PaddleOCR 의존성은 이번 단계에서 **지우지 않는다**(06 이 더 이상 부르지 않음). 정리는 운영 확인 뒤 별도로 한다.

### C4-1. 문서 갱신
- `docs/MANUAL_REVIEW.md` 첫 부분과 `manual-review-service/README.md` 첫 부분(개요·06 흐름·엔드포인트 표)을 이 단계 구조로 고친다: 참고 자료 6종, 검토 대상 매뉴얼·제품설명서, 형식 무관, Claude 배치, `/eol/check`. 페이지 OCR 엔드포인트는 "06 에서 쓰지 않음(정리 예정)"으로 표시한다.

### C5. 실제 API 형식 검사
- `scripts/` 또는 `manual-review-service/`에 `check_schema_live.py`: real 모드 키가 있을 때만, 06 출력 스키마로 `max_tokens=30` 짧은 요청을 보내 400(`compiled grammar is too large` 등)이 나지 않는지 확인한다. 테스트 묶음에는 넣지 않고 배포 전 수동 실행용(키 없으면 건너뜀). 사용법을 파일 머리에 적는다.

## D. 화면 (frontend)

1. 01 자료 등록: 시험 세트 요약 패널(`TestSetSummaryPanel`)과 관련 코드 삭제. 6종 등록 안내에 "Claude 가 참고하는 자료이며, 결함 후보는 사용자 매뉴얼·제품설명서에만 냅니다" 한 줄.
2. 06 매뉴얼 검토:
   - 제목 "검토 대상": 사용자 매뉴얼·제품설명서 각각 등록·처리 상태(형식 표시만, 형식 제한 없음). 둘 다 없으면 지금의 "매뉴얼을 등록해 주세요" 화면을 "사용자 매뉴얼 또는 제품설명서를 등록해 주세요"로.
   - "참고 자료": 등록·처리된 역할 목록(예: 6종 중 5종).
   - 준비 상태: 01(검토 대상·참고 자료), 02, 05. 요약 줄 삭제.
   - 검사 항목: 오탈자·용어 / 지원 종료 SW / 필수 내용 / **참고 자료와 다른 내용**(DOC_REFERENCE) / 설명서 ↔ 실제 화면(02 수집) / 설명서 ↔ 시험 실행. "문서 간 차이" 삭제.
   - PDF 전용 안내("50 MiB 이하 PDF") 삭제.
   - 진행 표시: 페이지 진행률 대신 단계(준비 중 → Claude 요청 → 대기 → 근거 확인 → 완료).
3. 후보 카드 문서 근거: `PDF n페이지` 대신 `{역할 이름} {blockId}`(예: "사용자 매뉴얼 M-12", "시험합의서")와 인용. 예전 형식(page) 후보는 지금처럼 보여 준다.
4. `App.tsx`: 06 패널에 매뉴얼 대신 검토 대상 문서들(MANUAL, PRODUCT_DESCRIPTION)을 넘긴다. key 는 두 파일 id 로.
5. `serviceErrorMessages.ts`: 새 코드 추가, 지운 코드 삭제(오류 문구 검사 통과).

## 테스트

- `COMPOSE_PROFILES=manual-review node scripts/run-all-tests.mjs manual java frontend`
- Java(최소): docx·xlsx 처럼 PDF 가 아닌 매뉴얼로 시작·완료, 제품설명서만 있을 때 시작, 검토 대상이 없으면 `MANUAL_REVIEW_TARGET_REQUIRED`, 참고 자료 상한 초과 거절, 블록 규칙(같은 글자 → 같은 blockId), 입력 지문이 바뀌면 stale, 요약 없이 Claude 검사 진행, `DOC_DOC` 거절, EOL 후보에 blockId.
- Python(최소): 참고 자료가 system 블록에 들어가고 마지막 블록에만 cache_control, 참고 자료 인용 검증, 참고 자료를 가리키는 targets 제거, 블록 인용 검증, `/eol/check`, 프롬프트 버전 v4, 스키마 크기(직렬화 길이) 상한 테스트(지금 06 스키마보다 크게 늘지 않게, 예: 3000자 이하).
- 알려진 기존 실패(MenuTcGeneratorTest.fourProductSampleSheetsProduceIndependentTraceableTcWorkbooks)는 그대로.

## 하지 않는 것

- 페이지 OCR 코드·PaddleOCR 의존성 삭제(후속), DB 표 삭제, 03·04·05 흐름 변경, 운영 반영·커밋(검토 뒤 사용자 요청 시).

## 검토 기록

2026-12-07, Opus 검토.

- Python(검토 서비스): 구현 에이전트 결과에서 테스트 6건을 고쳤다(기준 버전 v2, 묶음 크기, 근거 없음 사유, D-CON-05 참고 자료 인용 필수). 95/95 통과.
- TMS: 구현 에이전트가 중간에 멈춰 남은 부분을 마무리했다.
  - 블록 규칙을 "줄마다 블록"에서 "문단을 1000자까지 채운 블록"으로 바꿨다. 엑셀처럼 줄이 많은 문서가 검토 서비스 블록 수 상한(5000)을 넘지 않게 하려는 것이다(3000줄 → 200블록 미만 테스트 추가).
  - 지원 종료(EOL) 후보 위치: Python 은 `location:{role,blockId}` 로 돌려주는데 TMS 는 최상위 필드만 읽고 있었다. 둘 다 읽게 고쳤다.
  - 비운 파일 5개(요약 서비스·컨트롤러, 페이지 단위 테스트) 삭제.
  - 테스트 데이터 수정: `file_type` 에 `DOCX` 를 넣어 엔티티 읽기가 실패했다(`WORD` 가 맞다). 이어하기 테스트 고정 데이터를 새 입력 지문·Claude 대기 상태에 맞췄다.
- 형식 무관 보강: TXT 는 업로드 자체가 거절되고 있었다. `FileFormat.TXT`·`SubmissionType.TEXT`·`TxtFileParser`(BOM → UTF-8 → MS949)·화면 허용 목록·ai-service 형식 검증·오류 문구를 추가했다.
- 화면: `TestSetSummaryPanel.tsx` 삭제, TMS 단계 `EOL` 이름표 추가, "저장된 페이지부터" 문구 정리, 쓰지 않는 `MANUAL_REVIEW_DOCUMENT_REQUIRED` 문구 삭제.
- 실제 API 형식 검사(`check_schema_live.py`, 새 이미지 + 운영 키): 스키마 2,020자, `claude-opus-5-5` 가 받아들였다(stop_reason=max_tokens, 400 없음).
- 테스트: manual 95/95, ai 147 통과, java 233건 중 227 통과(기존 실패 1, 건너뜀 5), frontend lint·build·오류 문구 일치.
- 남은 것: 운영 반영(사용자 요청 시), 페이지 OCR 코드 정리(후속).

