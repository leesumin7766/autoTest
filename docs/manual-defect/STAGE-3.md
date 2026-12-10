# 3단계 — Claude 연동 기반 (manual-review-service)

## 목표

manual-review-service가 Claude Opus를 부를 수 있는 공통 모듈을 만든다. 이번 단계는 **기반만** 만든다. 실제 검토 로직(요약·통합 검토)은 4·5단계에서 이 모듈을 쓴다. 기존 06(Qwen) 동작은 바꾸지 않는다.

## 모듈 `manual-review-service/claude_client.py`

1. **설정(환경 변수)**
   - `MANUAL_REVIEW_CLAUDE_MODE`: `mock`(기본) | `real`. `real`인데 인증 정보가 없으면 시작이 아니라 **호출 시** `CLAUDE_NOT_CONFIGURED` 오류.
   - `ANTHROPIC_API_KEY`: SDK 기본 생성자 `anthropic.Anthropic()`가 읽는다. 코드에 키를 넣지 않는다.
   - `MANUAL_REVIEW_CLAUDE_MODEL`: 기본 `claude-opus-5-5`.
2. **기준 파일**: `defect_criteria()`가 `defect-criteria.md` 본문과 SHA-256, 제목 줄의 버전(`v1`)을 돌려준다.
3. **동기 호출** `structured_call(system_blocks, user_content, schema, effort='medium', max_tokens=16000)`:
   - `system_blocks`: 앞에서부터 고정된 순서(결함 기준 → 시험 세트 요약 → 기타). **마지막 고정 블록에 `cache_control: {"type": "ephemeral", "ttl": "1h"}`**. 시간·UUID 같은 바뀌는 값은 system에 넣지 않는다.
   - 구조화 출력: `output_config={"format": {"type": "json_schema", "schema": schema}, "effort": effort}`. 응답의 첫 text 블록을 `json.loads`.
   - thinking 파라미터는 보내지 않는다(이 모델은 기본 adaptive). `temperature` 등 샘플링 파라미터도 보내지 않는다.
   - 거절 대비: beta 메시지 호출에 `betas=["server-side-fallback-2026-07-01"]`, `fallbacks="default"`를 넣는다.
   - `stop_reason`이 `refusal`이면 `ClaudeRefused`(stop_details 범주 포함), `max_tokens`이면 `ClaudeTruncated` 예외. 조용히 빈 결과를 돌려주지 않는다.
   - 오류는 SDK 형식별 예외를 잡아 코드로 바꾼다: 인증 → `CLAUDE_AUTH`, 429 → `CLAUDE_RATE_LIMIT`, 5xx·연결 → `CLAUDE_UNAVAILABLE`, 400 → `CLAUDE_BAD_REQUEST`. SDK의 기본 재시도(2회)를 쓰고 별도 재시도 루프는 만들지 않는다.
   - 반환: `{"data": dict, "usage": {"input": n, "cacheRead": n, "cacheWrite": n, "output": n}, "model": 실제 응답 모델}`.
4. **배치 호출** (5단계 06 페이지 검토용 도구만 준비):
   - `submit_batch(requests)`: `[(custom_id, params)]` → batch id. 배치에는 `fallbacks`를 넣지 않는다(배치 API가 거부함).
   - `batch_status(batch_id)`, `batch_results(batch_id)`: 결과를 `custom_id` 키 dict로 돌려준다(순서 가정 금지). 항목별 `succeeded/errored/canceled/expired`를 구분한다.
5. **mock 모드**: 네트워크를 쓰지 않고, 받은 schema의 필수 필드를 채운 결정적 가짜 응답을 돌려준다(빈 목록 위주). usage는 0. 테스트와 키 없는 환경용.
6. **SDK 지연 import**: `anthropic`은 `real` 모드에서만 import한다. mock 모드와 기존 기능은 SDK 없이도 동작해야 한다.
7. 원문·프롬프트·응답 본문을 로그에 남기지 않는다. 사용량 숫자와 오류 코드만 남길 수 있다.
8. `processor_version()`에 Claude 관련 값(모델 이름, 기준 파일 SHA, 프롬프트 버전 상수 `CLAUDE_PROMPT_VERSION`)을 **추가하지 않는다**. 지금 06 작업의 이어하기 판단이 바뀌면 안 된다. 5단계에서 새 처리기로 바꿀 때 함께 반영한다. 대신 `claude_fingerprint()` 함수를 따로 둔다.

## 의존성과 컨테이너

1. `requirements.txt`에 `anthropic`을 **정확한 버전**으로 고정한다. 버전은 PyPI의 현재 최신 1.x를 확인해 쓰고, Python 3.11에서 설치되는지 확인한다.
2. `docker-compose.yml`의 manual-review-service:
   - 외부 통신용 네트워크를 하나 추가한다(예: `manual_review_egress`, `internal: true` 아님). 기존 `manual_review` 내부망은 유지한다. DB·다른 서비스 포트는 열지 않는다.
   - 환경 변수: `ANTHROPIC_API_KEY: ${ANTHROPIC_API_KEY:-}`, `MANUAL_REVIEW_CLAUDE_MODE: ${MANUAL_REVIEW_CLAUDE_MODE:-mock}`, `MANUAL_REVIEW_CLAUDE_MODEL: ${MANUAL_REVIEW_CLAUDE_MODEL:-claude-opus-5-5}`.
   - 주석 "No host port or internet egress"를 새 사실에 맞게 고친다.
3. `docker-compose.prod.yml`이 이 서비스의 networks·environment를 덮어쓰는지 확인하고 필요하면 같은 내용을 반영한다. `.env.prod.example`에 위 세 변수를 설명과 함께 추가한다(값은 비워 둔다). **`.env`는 수정하지 않는다.**

## 테스트

1. `test_claude_client.py` (unittest, 기존 테스트 스타일):
   - mock 모드: 스키마 필수 필드가 채워진 응답, 네트워크 미사용, `anthropic` 미설치 상태에서도 통과.
   - 요청 구성: 가짜 클라이언트 객체를 주입해, 마지막 고정 system 블록에만 `cache_control`이 붙는지, `output_config`·`betas`·`fallbacks`가 들어가는지, `temperature`·`thinking`이 없는지 확인.
   - `refusal`·`max_tokens` 응답 → 각각의 예외.
   - 배치 결과가 순서와 무관하게 `custom_id`로 묶이는지.
   - 실행: `node scripts/run-all-tests.mjs manual` (현재 이미지에는 `anthropic`이 없으므로 위 테스트는 SDK 없이 통과해야 한다).
2. **SDK 실제 호환 확인(네트워크 없이)**: 일회용 컨테이너에서 확인한다. 예:
   ```powershell
   docker run --rm -v "${PWD}\manual-review-service:/src:ro" python:3.11-slim sh -c "pip install -q -r /src/requirements-claude-check.txt && cd /src && python -m unittest test_claude_sdk_compat -v"
   ```
   `test_claude_sdk_compat.py`는 로컬 가짜 HTTP 서버(표준 라이브러리 `http.server`)를 띄우고 `base_url`로 연결해, 실제 SDK가 우리 요청을 만들어 보내는지(본문 필드)와 응답 파싱이 되는지 확인한다. 실제 Anthropic 서버는 부르지 않는다. 필요한 패키지만 담은 `requirements-claude-check.txt`를 둔다(anthropic 고정 버전).
   - SDK가 `fallbacks`·`betas`·`output_config`를 지원하지 않는 형태로 거부하면, 우회 코드를 쓰지 말고 무엇이 거부됐는지 보고한다.
3. 실제 키 연결 확인용 스크립트 `scripts/verify-manual-claude-live.py`를 추가만 한다(실행하지 않는다). 합성 문장 1개로 구조화 호출 1번, usage 출력. 키는 환경 변수에서만 읽는다.

## 문서

- `docs/MANUAL_REVIEW.md`, `README.md`, `AGENT.md`에서 "외부 LLM fallback 없음", "manual-review 인터넷 차단" 같은 문장을 찾아 "2026-12-07 결정: 매뉴얼 결함 검토는 Claude Opus 사용(외부 전송 허용), 05 시험 실행·메뉴트리는 기존 정책 유지"로 고친다. 과장하지 않고 이번 단계에서 실제로 된 것(기반 모듈·mock)만 적는다.

## 하지 않는 것
- 실제 Anthropic API 호출, 운영 컨테이너 재빌드·재시작, `.env` 수정, 06 검토 로직 교체, 커밋.

## 검토 기록

**2026-12-07 승인** (검토: Opus, 구현: Haiku)

- `claude_client.py`: mock/real, 기준 파일 지문, `build_message_params`(output_config·effort, thinking·샘플링 없음), `structured_call`(beta 호출 + `server-side-fallback-2026-07-01`, `fallbacks="default"`), 배치 3종(배치에는 fallbacks·betas 금지), 오류 코드 변환, SDK 지연 import. 거절 설명(explanation)은 문서 내용이 섞일 수 있어 저장하지 않고 범주만 둔다. `claude_fingerprint()`에 mock/real 구분 포함.
- SDK: `anthropic==1.17.0`(PyPI의 최신 1.x). PyPI 최상위 최신은 2.17.0이며, 2.x 채택은 별도 검토 대상으로 남긴다. 오프라인 가짜 서버 호환 테스트로 `output_config`·`betas`·`fallbacks`·`cache_control` ttl이 실제 SDK에서 받아들여짐을 확인.
- 컴포즈: `manual_review_egress`(외부 통신) 추가, 기존 내부망 유지, 호스트 포트 없음. 환경 변수 3개(키·모드·모델), `.env.prod.example`에 빈 값으로 설명. 운영 겹침 파일은 상속으로 충분해 변경 없음.
- 검토 중 수정 1건(검토 담당 직접): `scripts/run-all-tests.mjs`의 manual 단계에 `test_claude_client.py`를 추가.
- 테스트: manual 30/30(test_api 11 + claude_client 19), SDK 호환 6/6(python:3.11-slim 일회용), compose config(dev 통과, prod는 자리표시 값으로 통과).
- 문서: `docs/MANUAL_REVIEW.md`, `manual-review-service/README.md`에 2026-12-07 결정 반영. README.md·AGENT.md에는 해당 문장이 없었다.
- 남은 것: 이미지 재빌드 전까지 실행 중인 컨테이너에는 SDK가 없다. 실제 키 확인 스크립트는 미실행.
