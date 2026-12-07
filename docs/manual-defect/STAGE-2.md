# 2단계 — 문서 페이지 추출 캐시

## 목표

같은 PDF를 다시 검토할 때 PyMuPDF·PaddleOCR 추출을 반복하지 않는다. 페이지별 추출 결과를 **파일 내용 SHA-256 + 추출기 버전 + 페이지 번호**로 저장해 두고, 06 검토와 이후 Claude 단계(요약·통합 검토)가 같이 쓴다.

지금 구조: TMS `ManualReviewService.analyze()`가 manual-review-service에 `/tasks/{job}/{attempt}/prepare` → 페이지마다 `/pages/{page}`를 호출한다. 페이지 처리(`page_worker.py`)는 OCR 자식 프로세스(`ocr_worker.py`)로 블록을 뽑은 뒤 바로 `review_blocks`(Qwen)를 돌리고 후보만 돌려준다. 추출 블록은 버려진다.

## manual-review-service

1. **추출기 버전**: `extractor_version()`을 만든다. 추출 결과에 영향을 주는 것만 넣는다: `ocr_worker.py` 파일 내용, `OCR_FORCE_ALL_PAGES`, OCR 모델 이름(`PaddleOCR-VL-1.6`). Qwen 모델·`review.py`는 넣지 않는다. `/prepare` 응답에 `extractorVersion`을 추가한다(기존 `processorVersion`은 그대로).
2. **추출 결과 반환**: `page_worker.py`의 결과 JSON에 `extraction` 필드를 추가한다. 내용은 그 페이지의 `ocr_worker` 출력 그대로(`blocks`, `pageCount`, `nativePages`, `ocrPages`, `imagePages`, `emptyPages`).
3. **추출 없이 검토**: `POST /tasks/{job}/{attempt}/pages/{page}/review`를 추가한다. 본문은 `{asOf, extraction}`. OCR을 건너뛰고 받은 `extraction`으로 기존과 같은 검토를 해서 **기존 `/pages/{page}`와 같은 모양의 결과**를 돌려준다(`extraction` 포함).
   - 기존처럼 취소 가능한 자식 프로세스(`runtime.run`)로 실행한다. `page_worker.py`에 "추출 JSON 파일 경로를 받으면 OCR을 건너뛴다" 옵션을 추가하는 방식을 권한다.
   - `extraction` 검증: `blocks`의 모든 `page`가 요청 페이지와 같아야 하고, 텍스트 총량 상한은 `ocr_worker`와 같다. 어긋나면 422.
   - 인증(`internal`), 상태 코드(404 TASK_NOT_PREPARED, 409 TASK_CANCELLED/OCR_BUSY, 503 PAGE_ANALYSIS_FAILED)는 기존 페이지 API와 같게.
4. 원문·추출문을 로그에 남기지 않는 기존 규칙을 지킨다.
5. Python 테스트(`test_api.py`, `test_tasks.py` 스타일): `extractorVersion`이 Qwen 모델 변경에 영향받지 않음, `/review`가 OCR 없이 결과를 돌려줌, 잘못된 `extraction` 422. 실행: `node scripts/run-all-tests.mjs manual`.

## test-management-service

1. 마이그레이션 `V31__document_page_extractions.sql`:
   ```sql
   CREATE TABLE document_page_extractions (
     sha256 CHAR(64) NOT NULL,
     extractor_version VARCHAR(80) NOT NULL,
     page_no INT NOT NULL,
     page_count INT NOT NULL,
     extraction JSONB NOT NULL,
     created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
     PRIMARY KEY (sha256, extractor_version, page_no)
   );
   ```
   내용 주소 방식이라 회원 열은 두지 않는다. 이 테이블은 소유권을 확인한 작업 안에서만 조회한다.
2. `ManualReviewService.analyze()` 페이지 반복:
   - `/prepare` 응답의 `extractorVersion`을 받는다(없으면 캐시를 쓰지 않고 기존 동작).
   - 페이지마다 `(작업의 원본 SHA, extractorVersion, page)`로 캐시를 찾는다.
     - 있으면 `/pages/{page}/review`에 캐시된 `extraction`을 보낸다.
     - 없으면 기존 `/pages/{page}`를 부르고, 결과의 `extraction`을 캐시에 `INSERT ... ON CONFLICT DO NOTHING`.
   - `manual_review_pages.output`에 저장할 때 `extraction`은 빼고 저장한다(중복 저장 방지). 집계·화면 응답 모양은 바뀌지 않아야 한다.
   - 기존 중단·재개·attempt fencing·마감 시간 처리를 그대로 지킨다. 캐시 저장 실패가 페이지 처리 실패로 이어지면 안 된다(경고 로그만, 본문 없이).
3. 다른 서비스가 나중에 쓸 수 있도록 조회 메서드를 하나 둔다: `List<JsonNode> cachedPages(String sha256, String extractorVersion)` 정도. 이번 단계에서는 06만 쓴다.
4. Java 테스트(기존 `*ManualReview*Test` 스타일, 격리 DB): 캐시 없음 → `/pages` 호출 후 저장, 캐시 있음 → `/review` 호출, `output`에 `extraction`이 없음. 실행: `node scripts/run-all-tests.mjs java`.

## 하지 않는 것
- Claude 호출, 06 화면 변경, 운영 DB에 V31 적용, 컨테이너 재빌드, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku)

- manual-review-service: `extractor_version()`(ocr_worker.py·OCR_FORCE_ALL_PAGES·OCR 모델만), `/prepare`의 `extractorVersion`, 페이지 결과의 `extraction`, `/pages/{page}/review`(pydantic 검증, 페이지·총 페이지·글자 수 불일치 422, 기존 자식 프로세스 경로 공유).
- TMS: V31 `document_page_extractions`. `analyze()`가 (원본 SHA, 추출기 버전, 페이지)로 캐시 조회 → 있으면 `/review`, 없으면 `/pages` 후 저장. `manual_review_pages.output`에서 `extraction` 제거. 조회·저장 실패는 본문 없는 경고만. `extractorVersion`이 없으면 기존 동작.
- 검토 중 수정 1건(검토 담당 직접): 글자를 읽지 못한 페이지(`emptyPages`)가 있는 추출은 캐시하지 않는다. 캐시하면 이어하기에서도 다시 추출하지 않기 때문.
- 테스트: Python(manual 프로필) 11/11, 로컬 unittest 24건 OK(skip 1). Java 204건 중 202 통과, 1 실패(기존 sample 파일 없음), 1 건너뜀 — 검토 수정 후 재실행 결과.
- 배포 시 주의: `app.py`·`page_worker.py`가 `processorVersion`에 들어가므로, 배포 후 기존 PAUSED/PARTIAL 06 작업은 이어하기 대신 새 검토가 필요하다(기존 규칙). V31은 어떤 DB에도 적용하지 않았다.
- 알려진 한계: 캐시 적중 후 `/review` 실패는 `/pages`로 되돌아가지 않고 작업 실패로 처리한다.
