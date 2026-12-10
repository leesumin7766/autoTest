# 매뉴얼·프로그램 결함 후보 검출 — 개발 계획

작성일 2026-12-07 · 브랜치 `manual-defect-claude` (main `a19354e5`에서 분기)

## 목표

01에 등록한 문서 6종을 Claude Opus가 참고 자료(메모리)로 읽고, **사용자 매뉴얼과 제품설명서**의 오탈자·누락과 프로그램(02 화면, 05 실행)·참고 자료와 다른 내용을 결함 후보로 고른다. 시험자는 06 매뉴얼 검토 탭에서 후보를 확인하고 결함 대상·품질 특성·정도를 직접 정한다.

## 핵심 원칙 (2026-12-07 사용자, 9단계에서 확정 — 아래 이전 결정보다 우선)

- 6종 문서(상담서·시험합의서·기능리스트·사용자 매뉴얼·제품 정보 기재사항·제품설명서)는 Claude 가 시험 세트를 알기 위한 **참고 자료**다.
- 결함 후보로 내보낼 **검토 대상은 사용자 매뉴얼과 제품설명서뿐**이다. 시험합의서는 절대 변경되지 않고, 기능리스트는 시험자가 작성한다.
- 파일 형식(docx·pdf·txt·xlsx 등)에 묶이지 않는다. 업로드 때 추출한 글자를 공통 입력으로 쓴다.
- 별도 "시험 세트 요약" 단계는 두지 않는다. 참고 자료 원문을 캐시해서 그대로 넣는 것이 메모리다.

## 확정한 결정 (2026-12-07 사용자)

- 외부 LLM 전송 허용. 이번 기능은 Claude Opus(`claude-opus-5-5`)를 쓴다. 문서 1건당 비용 한도는 두지 않지만 비용을 줄이는 구조를 쓴다.
- 06 오탈자 검사와 프로그램 불일치 검사를 하나의 Claude 파이프라인으로 합친다. 지원 종료 SW는 `lifecycle.json` 코드 판단을 유지한다.
- 05 시험 실행(로컬 Qwen + Jev)과 메뉴트리 흐름은 이번 범위에서 바꾸지 않는다.
- 결함 기준은 `manual-review-service/defect-criteria.md`. Claude는 어느 쪽(문서/프로그램)이 틀렸는지 단정하지 않고, 근거 없는 유추를 하지 않는다.
- 품질 특성과 결함 정도(H/M/L)는 시험자가 정한다.
- 화면 쪽 사실은 다시 수집하지 않고 승인된 통합 메뉴트리(`functional_menu_jobs`)와 그 스냅샷, 05 실행 결과를 재사용한다.

## 비용 원칙

1. 무료 단계 우선: 업로드 때 추출한 글자 재사용 → 지원 종료 SW 는 코드 대조. Claude에는 남은 판단만 보낸다.
2. 고정 앞부분(결함 기준 + 참고 자료 6종 원문 + 시험 세트 맥락)은 1시간 프롬프트 캐싱한다.
3. 06 검토는 Message Batches(50% 할인)를 쓴다.
4. 원본 파일 대신 추출 글자를 보낸다.
5. 구조화 출력으로 형식 오류 재시도를 없앤다. 단, 스키마는 작게 유지한다(API 의 문법 크기 제한, 8단계 운영 실패 참고). 배포 전 `check_schema_live.py`로 실제 API 확인.
6. 입력 지문(문서 글자 SHA·블록 규칙·메뉴트리 버전·기준 지문·프롬프트 버전)이 같으면 다시 호출하지 않는다.

## 단계

| 단계 | 내용 | 산출물 |
|---|---|---|
| 1 | 상담자료 6종 역할과 01 일괄 등록 화면 | 새 역할 3종(상담서·제품 정보 기재사항·제품설명서), 일괄 선택·종류 추정, 기존 Jev 전달·세트 상태는 그대로 |
| 2 | 문서 페이지 추출 캐시 | 파일 SHA 기준 페이지별 텍스트·블록 저장, 06·요약이 재사용 |
| 3 | Claude 연동 기반 | manual-review-service의 Anthropic SDK 클라이언트, 기준 파일 지문, 캐싱·배치·구조화 출력, mock 모드, 외부망 설정 |
| 4 | 시험 세트 요약(메모리) | 등록 자료를 한 번 읽어 만든 요약 저장·조회·화면 표시, 문서 간 불일치 후보 |
| 5 | 06 통합 검토 백엔드 | 오탈자(Claude)+지원 종료(코드)+문서/화면 불일치(메뉴트리)+동작 불일치(05) 후보, 새 후보 형식 |
| 6 | 06 화면 | 검사 항목 선택, 대조 기준 선택, 좌우 근거 카드, 결함 대상·품질 특성·정도 입력 |
| 7 | 판정 이력 반영 | 확정·기각 이력을 요약에 반영해 같은 후보 반복 방지 |
| 8 | 1-2-6 경로 | 로그인 정보를 문서 지문과 분리, 06 화면 비교를 02 수집 기준으로(03은 선택), 요약 자동 생성, 경로 상태 표시 |
| 9 | 참고 자료·검토 대상 분리 | 6종=참고 자료(캐시), 검토 대상=매뉴얼·제품설명서, 형식 무관(추출 글자·블록), 요약·문서 간 차이 삭제. 4단계(요약)와 8단계의 요약 자동 생성은 이 단계로 대체 |
| 후속 | 화면 수집 중 수동 관찰 보안 항목(D-SEC-P) | 별도 승인 후 |

## 진행 방식

- 각 단계 전에 `docs/manual-defect/STAGE-n.md`에 범위·변경 파일·완료 기준을 적는다.
- 구현은 Haiku 개발 에이전트가 하고, 단계마다 검토 담당(Opus)이 코드·테스트를 확인한 뒤 다음 단계로 넘어간다. 검토 결과는 같은 문서의 "검토 기록"에 남긴다.
- 테스트: `node scripts/run-all-tests.mjs java manual frontend` 등 해당 묶음. 운영 DB·실행 중 서버는 건드리지 않는다.
- 화면 확인: 개발 화면 서버(`.claude/launch.json`의 `autotest-frontend-5174`, 실제 배정 포트는 시작 로그 확인)는 실행 중인 운영 구성 API에 붙는다. **백엔드 변경은 운영 구성 재빌드 전까지 화면에 반영되지 않는다.** 재빌드·스키마 적용은 백업 후 사용자 승인을 받고 한다.
- 기존 Flyway 파일은 수정하지 않는다. 새 마이그레이션은 V31부터.
- 커밋은 사용자 요청 시에 한다.

## 기존 문서와 충돌

README·`docs/MANUAL_REVIEW.md`·AGENT.md의 "외부 LLM 미사용", "manual-review 내부망 전용" 문구는 3단계에서 이 기능 범위로 고친다.

## 배포 기록

**2026-12-07 운영 구성(`autotest-prodverify`) 반영**
- 백업: `backups/autotest-before-manual-defect-v31-v33-20261207-131146.dump` (V30 시점, 제출 4건).
- 교체: `test-management-service` → `autotest-test-management-service:manual-defect-20261207`, `manual-review-service` 새로 시작(`autotest-manual-review:manual-defect-20261207`, `manual-review` 프로필). V31·V32·V33 적용 확인.
- 실행 명령(이 작업 트리에서):
  `docker compose -p autotest-prodverify --env-file .runtime/dev-document-publish/.runtime/authverify.env -f docker-compose.yml -f docker-compose.prod.yml -f .runtime/manual-defect.compose.yml --profile manual-review up -d --no-deps --no-build manual-review-service test-management-service`
- 그대로 둔 것: 화면(caddy `autotest-web:main-pc-session`)·auth-service 는 main 에 합쳐지지 않은 `codex/auth-server` 브랜치 이미지라 다시 빌드하지 않았다. 새 06 화면은 개발 화면 서버에서만 보인다.
- Claude 모드: mock(유효한 API 키 없음).
- 롤백: `autotest-test-management-service:busy-details-20261130` 로 되돌리고 manual-review-service 중지. DB 는 위 백업으로 복원(V31~V33 표는 새 기능 전용이라 남겨 둬도 이전 버전 동작에는 영향 없음).

**2026-12-07 2차 — 화면까지 운영 반영 (커밋 `65d8a4ce` 기능, `55ffa3a8` 로그인 브랜치 합침)**
- 운영 화면·auth-service 가 쓰던 `codex/auth-server` 를 이 브랜치에 합치고, 합친 코드로 화면(`autotest-web:manual-defect-20261207`)과 TMS(`autotest-test-management-service:manual-defect-20261207-2`)를 다시 빌드해 교체했다.
- 실행 명령(메인 PC 설정 포함):
  `docker compose -p autotest-prodverify --env-file .runtime/dev-document-publish/.runtime/authverify.env -f docker-compose.yml -f docker-compose.prod.yml -f docker-compose.main-pc.yml -f .runtime/manual-defect.compose.yml --profile manual-review up -d --no-deps --no-build caddy test-management-service manual-review-service`
- auth-service(`server-four-character`)·api-gateway(`authverify`)·ai-service(`main-1e8eff0d`)는 실행 중 이미지 유지.
- 확인: https://localhost:18443 과 https://210.96.71.206:18443 200, 새 화면 번들(시험 세트 요약·06 판정 문구·로그인) 제공, TMS healthy, 로그인 화면 표시. 로그인 후 화면은 사용자 계정으로 확인 필요.
- 롤백: caddy → `autotest-web:main-pc-session`, TMS → `autotest-test-management-service:busy-details-20261130`, manual-review-service 중지.

**2026-12-07 3차 — Claude 실제 호출 모드**
- 운영 env 파일(`.runtime/dev-document-publish/.runtime/authverify.env`, git 제외)에 `CLAUDE_API_KEY`, `MANUAL_REVIEW_CLAUDE_MODE=real` 추가(변경 전 사본 `authverify.env.before-claude-20261207`). manual-review-service 재시작.
- 운영 컨테이너에서 합성 문장 1건 구조화 호출 성공(`claude-opus-5-5`, 입력 274·출력 14 토큰). 이전 401 은 키 활성화 전 확인으로 보인다.
- mock 으로 만든 요약·검토 결과는 지문(mode)이 달라 "다시 만들기 필요"로 표시된다.

### 4차 배포 — 8단계(1-2-6 경로), 2026-12-07

- 커밋 `5648055a`. 재빌드: 화면 `autotest-web:stage8-20261207`, TMS `autotest-test-management-service:stage8-20261207`, 매뉴얼 검토 `autotest-manual-review:stage8-20261207`. DB 변경 없음.
- 배포 전 DB 백업: `backups/prodverify-before-stage8-20261207-145102.dump`. 진행 중인 검토·요약·수집·메뉴 생성 작업 없음을 확인하고 반영.
- 되돌리기: `.runtime/manual-defect.compose.yml.before-stage8`(이전 태그 `manual-defect-20261207`, TMS `manual-defect-20261207-2`)로 바꿔 같은 명령으로 다시 띄운다.
- 같은 날 운영 설정 보강: `authverify.env`에 `TYPESAFE_API_KEY` 추가(Jev, 백업 `authverify.env.before-typesafe-20261207`). ai-service 의 `OLLAMA_BASE_URL`을 `http://host.docker.internal:21434`로(운영 스택에 Ollama 가 없어 기존 `autotest-ollama-1` 사용 — 이 컨테이너를 지우면 05 실행이 멈춘다).
- 확인: TMS·매뉴얼 검토 healthy, https 200, 새 화면 묶음에 06 준비 상태 문구 포함, `defect-review-v3`, Claude real 모드, ai-service 실행 기능 `judgeConfigured`·`plannerAvailable` true.
