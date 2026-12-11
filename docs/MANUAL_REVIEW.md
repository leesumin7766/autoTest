# 매뉴얼 검토 (dev-document)

06에서 시험 세트의 참고 자료와 검토 대상 문서를 Claude로 검토해 오탈자·참고 자료와 다른 내용·프로그램과 다른 내용·지원 종료 SW 표기 후보를 표시한다. 원문은 수정하지 않으며 **모든 후보는 확인 필요**다. 05 TC 시험·Jev에 의존하지 않는다.

9단계(2026-12-07)에서 구조를 바꿨다. 이전 PDF 페이지 OCR 경로는 06에서 더 이상 쓰지 않는다.

## 사용자 흐름

01에서 자료를 등록한다. 06의 검토 대상은 사용자 매뉴얼(MANUAL)과 제품설명서(PRODUCT_DESCRIPTION)이며, 둘 중 하나 이상이 필요하다(없으면 `MANUAL_REVIEW_TARGET_REQUIRED`). 형식(docx·pdf·txt·xlsx 등)에 제한은 없다. 업로드 때 추출한 글자를 쓴다. 06의 `매뉴얼 검토 시작`을 누르면 서버에서 처리하고, 탭이 활성일 때 상태를 3초 간격으로 조회한다. 탭 진입·새로고침·복원만으로 검사를 시작하지 않는다. 기능 설명 누락·프로그램 동작과의 불일치는 02 화면 수집·05 시험 실행 근거가 있을 때만 검사한다.

01에 올린 6종 문서(상담서·시험합의서·기능리스트·사용자 매뉴얼·제품 정보 기재사항·제품설명서)는 Claude가 시험 세트를 알기 위한 **참고 자료**다. 결함 후보는 검토 대상(사용자 매뉴얼·제품설명서)과 프로그램에 대해서만 낸다. 시험합의서는 변경되지 않으며 기능리스트는 시험자가 작성한다. 참고 자료의 합계가 `MANUAL_REVIEW_REFERENCE_MAX_CHARS`(기본 300,000자)를 넘으면 시작을 거절하며, 자르지 않는다.

## 구조

- TMS: 소유권 확인, 참고 자료·검토 대상 추출 글자 조회, 검토 대상을 문단 블록으로 나눔(`blockId` = `M-n`/`P-n`, 규칙 `text-blocks-v1`, 저장하지 않고 같은 글자에서 같은 블록을 다시 만든다), 입력 지문(참고 자료·검토 대상 역할·file id·글자 SHA-256)과 V28 `manual_review_jobs`에 작업·결과 저장.
- EOL: `POST /eol/check`가 블록별로 `lifecycle.json` 기준표만 비교한다. Claude를 부르지 않으며 인터넷을 조회하지 않는다.
- Claude 검사: 참고 자료 전체를 system 블록(`<reference role=".." filename="..">`)에 넣고, 검토 대상 블록은 40,000자 묶음으로 나눠 배치 요청한다. 한 묶음에는 한 문서만 들어간다. 마지막 system 블록에만 1시간 캐시를 건다. `defect-review-v4`.
- 검증: 참고 자료 인용은 참고 자료 글자에, 검토 대상 인용은 같은 `role`·`blockId` 블록 글자에 그대로(공백·NFC 정규화) 있어야 한다. 아니면 버린다. 검토 대상 블록 인용이 없는 후보는 미확인(`NO_DOCUMENT_EVIDENCE`)이다. D-CON-05(검토 대상과 참고 자료 불일치)는 참고 자료 인용과 검토 대상 인용을 둘 다 가져야 한다. 참고 자료만 가리키는 `targets`(시험합의서·기능리스트·상담서·제품 정보 기재사항)는 지운다.
- 후보 위치: 문서 종류 + 블록 번호(`[사용자취급설명서 M-12]`, `[제품설명서 P-3]`)와 원문 인용. 페이지는 원문에서 확인될 때만 적는다. 프로그램 근거는 수집 ID·시험 실행 ID.
- 진행률: 페이지 대신 단계(준비 중 → 지원 종료 검사 → Claude 요청 → 대기 → 근거 확인 → 완료)로 보여 준다.
- 이어하기는 같은 배치를 쓰고, 입력 지문이 바뀌면 `MANUAL_REVIEW_INPUT_CHANGED`로 거부한다.
- 이미지 안 글자·표 구조는 글자 추출에 의존한다. 추출되지 않은 내용을 결함 없음으로 처리하지 않는다.

### 페이지 OCR 경로 (06에서 쓰지 않음, 정리 예정)

`/tasks/*`(prepare·progress·pages·cancel·close)와 `/analyze`, `manual_review_pages`, `document_page_extractions` 캐시, PaddleOCR·Qwen 페이지 검사는 9단계에서 06이 호출하지 않는다. 운영 확인 뒤 별도 단계에서 정리한다. PaddleOCR 의존성도 이번 단계에서는 지우지 않는다. 이전 설명: 텍스트층이 있는 페이지는 직접 추출하고, 부족한 페이지에 PaddleOCR-VL 1.6을 적용한 뒤 Qwen 4B로 오탈자를 찾았다. 페이지 단위 중단·이어하기는 V29 `manual_review_pages`로 보존했다.

## 지원 종료 기준

`manual-review-service/lifecycle.json`에 공식 URL·지원 범위·일반 지원 종료일·확인일·버전을 저장하며 검사 중에는 인터넷을 조회하지 않는다. 초기 범위는 Windows 10 Home/Pro, Windows 8.1, Windows 7이다. 다른 SW까지 검사했다고 표시하지 않는다.
Windows 10 LTSC/LTSB/IoT/ESU나 에디션 미지정은 범위 확인 사유를 표시한다. 일반 지원 종료일만으로 동작 불가나 문서 결함을 확정하지 않는다. 명시적 미지원 문구는 제외한다. 기준 갱신은 공식 출처를 확인한 뒤 JSON·테스트를 함께 변경하며, 결과에는 당시 기준 버전과 출처를 보존한다. 자동 온라인 갱신은 미구현이다.

공식 출처:

- https://learn.microsoft.com/en-us/lifecycle/products/windows-10-home-and-pro
- https://learn.microsoft.com/en-us/lifecycle/products/windows-81
- https://learn.microsoft.com/en-us/lifecycle/products/windows-7
- https://www.paddleocr.ai/latest/en/version3.x/pipeline_usage/PaddleOCR-VL.html
- https://docs.ollama.com/capabilities/structured-outputs

## 배포·보안

```powershell
docker compose --profile manual-review build manual-review-service
.\gradlew.bat :test-management-service:bootJar
# 스키마 변경 전 AGENT.md의 custom-format pg_dump 백업·검증 필수
docker compose build test-management-service
docker compose --profile manual-review up -d test-management-service manual-review-service ollama
```

CPU 전용 Python 3.11 이미지에 PaddlePaddle 3.2.2·PaddleOCR 3.6.0을 설치하고 공식 모델을 빌드 때 받는다. 모델 준비 단계는 코드 변경과 분리해 캐시한다. 실행 시 호스트 포트 없이 internal 전용 Docker 망(`manual_review`)에서 TMS·Ollama와 통신한다. 2026-12-07 결정에 따라 Claude API 호출용으로 외부 통신이 가능한 `manual_review_egress` 망을 추가로 붙였다. 비루트 사용자·capability 제거를 적용했다. 모든 의존성의 보안 감사를 의미하지는 않는다.
`MANUAL_REVIEW_QWEN_MODEL` 기본값은 2026-12-11부터 `gemma4:26b-a4b-it-qat`다(예전 `qwen3:4b`). 05 실행 로컬 모델(`EXECUTION_LOCAL_MODEL`)과 같은 모델이라 Ollama 가 모델을 바꿔 올리지 않는다([폐쇄망 로컬 LLM 설정](LOCAL_LLM_CLOSED_NETWORK.md)).
2026-12-07 결정: 매뉴얼 결함 검토는 Claude Opus(모델 배정 `llm_models.py`의 `manual-review` → `opus`, 기본 `claude-opus-5-5`; `LLM_USE_MANUAL_REVIEW=qwen` 이면 로컬 Qwen)를 사용하며 외부 전송을 허용한다. 05 시험 실행·메뉴트리 흐름은 기존 정책을 유지한다. 이번 단계에서 실제로 된 것은 `claude_client.py`(설정·기준 지문·구조화 호출·배치 도구·mock 모드)와 외부망 연결뿐이다. 06 검토 로직은 아직 Claude를 호출하지 않는다. `MANUAL_REVIEW_CLAUDE_MODE` 기본값 `mock`은 네트워크를 쓰지 않는다. `real`은 `ANTHROPIC_API_KEY`가 있을 때만 호출하며, 없으면 호출 시 `CLAUDE_NOT_CONFIGURED`로 실패한다. 원문·추출문·프롬프트·응답 본문과 비밀 값은 로그에 출력하지 않는다. 입력 임시 파일은 종료 후 정리한다.
V28/V29를 추가하고 기존 마이그레이션은 수정하지 않는다. 모든 API에서 회원 소유권과 작업 ID 범위를 확인한다. 회원 헤더는 기존 프로젝트의 개발용 인증 정책을 따른다. 운영 V29 적용 전 custom-format 백업을 생성하고 pg_restore --list로 확인했다.

API:

- GET /api/submissions/{id}/manual-reviews?job={optionalJobId}: 최근 이력·선택 결과
- POST /api/submissions/{id}/manual-reviews: 명시적 새 검토 시작 (202)
- POST /api/submissions/{id}/manual-reviews/{job}/pause: 중단·종료 확인 (202)
- POST /api/submissions/{id}/manual-reviews/{job}/resume: 동일 작업 이어하기 (202)
- 내부 /tasks/{job}/{attempt}/prepare, /progress, /pages/{page}, /cancel, /close: 페이지 단위 실행·중단 프로토콜. 외부 다운로드 URL은 받지 않는다. /analyze는 기존 호환용이다.

이번 환경에서는 .env의 S3 변수 누락으로 Compose 보간이 실패해 기존 TMS 컨테이너의 동일한 키를 프로세스 메모리에서 재사용했다. .env와 비밀 값은 변경·출력하지 않았다. 이후 운영자는 S3_ACCESS_KEY/S3_SECRET_KEY 설정을 확인해야 한다.

## 검증

- Python: python -m unittest test_tasks test_review test_api -v (19개)
- Java: .\gradlew.bat :test-management-service:test --tests '*ManualReview*Test' (autotest_test 격리 DB, 6개)
- UI: scripts/verify-manual-review.cjs 및 scripts/verify-manual-review-run.cjs (FRONTEND_QA_URL로 5173 지정)
- 기존 05 UI·저장 작업 복원·공통 오류 메시지 회귀 검사도 실행한다.
- 실제 CPU OCR: scripts/verify-manual-ocr-runtime.py를 --network none 컨테이너에서 실행한다. 원본은 읽기 전용으로 연결하고 통계만 기록한다.
- 실제 Qwen: scripts/verify-manual-qwen-runtime.py의 합성 문장을 로컬 Ollama에서 검사한다.
- 실제 API: scripts/verify-manual-review-live.py가 별도 검증 회원 98011에 원본을 보존한 1페이지 발췌본을 등록한다. 재검사는 REVIEW_TEST_SUBMISSION을 지정한다.
- 진행 UI: scripts/verify-manual-review-progress.cjs가 페이지·시간·중단 확인·이어하기·모바일을 검사한다.
- 실제 중단/재개: scripts/verify-manual-review-progress-live.py가 별도 검증 회원 98111에 56페이지 문서를 등록해 1페이지 완료 후 2페이지에서 중단·재개하고 PAUSED로 남겼다. 완료 페이지 timestamp 유지, 중단 중 시간 고정, 회원 권한을 확인했다. 전체 문서 품질 검증은 아니다. 통계는 docs/MANUAL_REVIEW_PROGRESS_VALIDATION_2026-11-02.json에 기록한다.

2026-11-02 기존 샘플 원문 53페이지 한 장에서 CPU OCR이 22블록/1,000자를 추출했고 약 360초가 걸렸다. 합성 Qwen 검사에서는 오탈자 1건·지원 종료 표기 1건을 받았다. 이는 매뉴얼 전체의 정확도 검증이 아니다. 문서 본문 없는 실제 통계는 docs/MANUAL_REVIEW_VALIDATION_2026-11-02.json에 기록한다.
