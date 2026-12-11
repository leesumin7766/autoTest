# autoTest — 메뉴트리 기반 TC 생성·시험 실행·결함 검토

기업이 제공한 문서(기능리스트·매뉴얼 등)와 실제 화면을 바탕으로 메뉴트리를 만들고, TC 생성 → 브라우저 시험 실행 → 매뉴얼·프로그램 결함 후보 검토까지 지원하는 프로젝트입니다.

## 현재 상태 (2026-12-11)

화면 왼쪽 단계 01~08 각각의 입력·산출물·서비스·모델은 **[작업 흐름 01~08 한눈에 보기](docs/WORKFLOW_OVERVIEW.md)** 가 기준 문서입니다. 아래는 요약입니다.

| 단계 | 내용 | 모델 | 상태 |
| --- | --- | --- | --- |
| 01 자료 등록 | 문서 6종(상담서·시험합의서·기능리스트·매뉴얼·제품 정보 기재사항·제품설명서) 업로드, 글자 추출, Jev 검증 | Jev | 운영 |
| 02 화면 수집 | 접속·로그인 테스트(과정 팝업·판정 근거), Playwright 수집, 원격 PC 실행기, 세션 로그인(SSO·2단계 인증), 판단 못 한 항목 검토 | Claude Haiku 5.5(수집당 최대 1회) | 운영 |
| 03 메뉴트리 | 문서+수집 결과로 기능별 메뉴 경로·설명·근거, 검토·승인·Excel | 사용자가 옮기는 외부 LLM(로컬 자동 생성은 숨김) | 운영 |
| 04 TC 생성 | 템플릿(`menu-tc-v3`) TC, 동작 단위 분리·선행 TC, 수행 방식(자동·수동·제외) | 없음(코드) | 운영 |
| 05 시험 실행 | 시험 계획 → 조작 계획 → Playwright 수행 → 코드·모델 판정(.9 기준), 선행 TC 실패 시 "시험 불가" | 계획 Claude Opus 5.5, 조작 로컬 Gemma 4 또는 Claude(선택), 판정 Jev 또는 Claude(선택) | 운영 |
| 06 매뉴얼 검토 | 매뉴얼·제품설명서 결함 후보(오탈자, 참고 자료·화면·시험 결과와 다른 설명, 문서 체크리스트) | Claude Opus 5.5(배치·캐시) | 운영 |
| 07 결함 검토 | 05 판정·06 후보 확정·기각, 수동 TC 판정 입력 | — | 미구현 |
| 08 리포트·재시험 | 결함리포트(업체 응답 포함) 분해, 매뉴얼·제품설명서 패치 후 결함 수정 여부·새 결함 후보 대조 ([계획](docs/manual-defect/REGRESSION.md)) | Claude Opus(코드 판정 우선) | 리포트 업로드·결함 대장·문서 패치 대조 화면(2026-12-11), 리포트 양식 확인·프로그램 패치 미구현 |

- **로그인 인증:** 웹 화면은 auth-service 계정·쿠키(JWT)로 로그인합니다. 게이트웨이가 검증한 회원으로 `X-Member-Id`를 다시 넣습니다. 업무 허브 등 외부 프로그램은 사용자별 API 키(`Authorization: Bearer atk_...`)를 씁니다([허브 연동](docs/HUB_API_INTEGRATION.md)).
- **PC 구분:** 실제 사용 서버는 메인 PC(`210.96.71.206`, 운영 Compose 프로젝트 `autotest-prodverify`, 배포 기록은 [매뉴얼 결함 계획](docs/manual-defect/PLAN.md#배포-기록))입니다. 개발 PC(DESKTOP-JA2IHD6)의 운영 구성(`autotest` 프로젝트, `https://localhost:18443`)은 2026-12-11 이 브랜치(`feat/claude-unified-execution`)로 다시 빌드했습니다(로그인 인증 포함, 계획 모델 `ollama`, `manual-review` 프로필은 켜지 않아 06 매뉴얼 검토는 없음). 되돌리기: 이전 이미지 태그 `*:prod-before-20261211`, DB 백업 `backups/autotest-before-claude-unified-20261211-002736.dump`. 두 PC 모두 `.env`의 `COMPOSE_FILE=docker-compose.yml;docker-compose.prod.yml` 때문에 `docker compose up -d --build`가 그 PC의 운영 서버를 다시 만듭니다. 브랜치 작업을 확인할 때 그대로 실행하지 마세요.
- **로컬 모델(2026-12-11 교체):** 로컬 모델은 `gemma4:26b-a4b-it-qat` 하나로 통일했습니다(05 조작 계획, 로컬로 돌릴 때의 05 시험 계획·06 오탈자 검사). 32GB RAM·GPU 없는 PC에서 Qwen 27B(dense)는 적재 실패·매우 느림이었고, Ollama 는 한 번에 모델 하나만 올려 모델을 바꿀 때마다 13분 재적재가 생기기 때문입니다. 근거·측정값·설정·알려진 문제는 [폐쇄망 로컬 LLM 설정](docs/LOCAL_LLM_CLOSED_NETWORK.md).
- **외부 전송:** 06 매뉴얼 검토, 02 수집 검토, 05 시험 계획은 Claude API로 문서·화면 내용을 보냅니다(2026-12-07 결정). 05의 조작 계획·판정을 Claude로 바꾸는 것은 환경변수로 켜는 선택이며 기본은 로컬 Gemma·Jev입니다. 08 회귀도 Claude Opus로 리포트·문서를 보냅니다. 비밀번호는 어떤 모델에도 보내지 않습니다.

### 05 시험 실행의 Claude 선택 (브랜치 `feat/claude-unified-execution`)

설계·실측 기록: [Claude 기반 TC 실행 구조](docs/CLAUDE_EXECUTION_ARCHITECTURE.md).

| 환경변수 | 기본 | 뜻 |
| --- | --- | --- |
| `EXECUTION_PLANNER_PROVIDER` | `ollama` | 조작 계획 모델. `claude`면 아래 모델 사용. 둘 사이 자동 대체 없음 |
| `EXECUTION_CLAUDE_MODEL` / `EXECUTION_CLAUDE_EFFORT` | `claude-opus-5-5` / `medium` | 주 계획 모델 |
| `EXECUTION_CLAUDE_STEP_MODEL` / `_STEP_EFFORT` | 비움(끔) / `medium` | 시험 계획 절차를 따르는 라운드만 싼 모델(예: `claude-haiku-5-5`). 막히면 주 모델이 다시 계획 |
| `EXECUTION_JUDGE_PROVIDER` | `jev` | 결정 판정자. `claude`면 근거 id 인용을 코드가 검사 |
| `EXECUTION_JUDGE_SHADOW` | 비움 | 다른 판정자를 비교용으로만 함께 실행(`shadowJudgment`, 결과 불변) |
| `EXECUTION_JEV_MIN_CONFIDENCE` | `.9` | 결정 판정자 하나의 신뢰도 기준. 두 판정자 일치는 확정 조건이 아님(2026-12-05 결정) |
| `ANTHROPIC_API_KEY` | — | manual-review-service와 ai-service가 같은 키를 씀(`CLAUDE_API_KEY`도 인정) |

- 크레딧 부족·키 거부 같은 Claude 오류는 TC마다 `EXECUTION_CLAUDE_*` 코드와 한국어 사유로 남고, 같은 기능의 남은 TC는 호출 없이 "이어서 실행 가능"으로 둡니다.
- TC마다 LLM 토큰과 추정 비용(`llmUsage`)을 기록해 실행 상세·합계에 보입니다.
- 합성 5건 비교에서 계획·판정 모두 기대한 P/F를 골랐고 F→P 오판은 없었습니다. 실제 제품 TC 비교와 단계 조작 모델 실측은 아직입니다.

## 테스트 서버 (화면 개발)

운영 백엔드를 그대로 두고 이 브랜치의 화면만 띄웁니다. `/api`는 이 PC의 운영 Caddy(`https://localhost:18443`)로 전달되므로 **데이터는 운영과 같습니다.**

```powershell
npm --prefix frontend run dev:local-prod
```

- 주소: `http://localhost:5173` (5173이 쓰이고 있으면 `.claude/launch.json`의 `autotest-frontend-5174`). 운영 계정으로 로그인합니다.
- 선행 조건: Docker Desktop이 켜져 있고 운영 컨테이너(caddy·gateway·TMS 등)가 떠 있어야 합니다. 현재 화면은 로그인(`/api/auth/me`)이 필요하므로 **백엔드가 로그인 인증을 포함한 버전이어야** 합니다. 개발 PC 관리자 계정은 `.runtime/test-admin-login.txt`(git 제외)에 있습니다.
- Docker Desktop을 막 켠 뒤 18443이 열리지 않으면 `docker restart autotest-caddy-1`로 포트 연결을 다시 잡습니다.
- 백엔드(ai-service·TMS 등) 변경은 이 방식으로 반영되지 않습니다. 백엔드를 확인하려면 운영과 다른 Compose 프로젝트 이름·포트의 격리 구성을 쓰거나 일회용 컨테이너로 테스트합니다(`node scripts/run-all-tests.mjs`).

## 이전 기록

아래 날짜가 붙은 내용은 당시 입력·버전의 기록입니다. 현재 소스와 전체 제품 품질이 모두 검증됐다는 뜻은 아닙니다.

### 2026-11-06 운영 배포·업무 허브 연동

이 PC를 사내 서버로 쓰고, Electron 업무 허브(exe)가 API로 연결합니다. 인수인계: [2026-11-05](docs/LLM_HANDOFF_2026-11-05.md), [2026-11-02](LLM_HANDOFF_2026-11-02.md).

| 단계 | 상태 |
| --- | --- |
| 운영 배포 구성 — Docker만으로 전체 빌드·실행, Caddy HTTPS 단일 진입점, 내부 포트 비공개 | 구현·이 PC 적용 ([운영 배포](docs/PRODUCTION_DEPLOYMENT.md)) |
| API 키 — 허브 등 외부 프로그램만 키로 인증, 게이트웨이가 `X-Member-Id`를 키의 회원으로 덮어씀 | 구현·검증 완료 |
| 허브 API v1 — `/api/v1/hub/*` 조회, 버전 검사, 웹 딥링크. 계약: [hub-api-v1.openapi.yaml](docs/hub-api-v1.openapi.yaml) | 구현·검증 완료 |
| 허브에서 실행 시작·완료 알림 | 하지 않음. 허브는 조회와 웹 화면 링크 이동만 |

### 2026-10-30 dev7 기준

로그인 27개·주요/부가 9개·CRUD 16개 TC를 생성하고, 원본 보존과 Playwright 실행 선택을 분리합니다([템플릿 규칙](docs/TC_TEMPLATE_DEV6.md)). 파일 설명·연결 검토는 [코드 검토 보고서](docs/code-audit/REVIEW.md), [파일별 역할](docs/code-audit/FILE_INDEX.md)에 있습니다.

**시험 작업 저장·복원:** 자료를 등록하면 문서 세트 UUID를 작업 ID로 쓰고, 메뉴트리·TC·시험 이력을 같은 ID 아래 보존합니다. 새로고침하면 마지막 작업과 탭을 복원하며 시험을 자동 재시작하지 않습니다([저장 작업](docs/SAVED_WORKSPACES.md)).

**개발 원칙:** `TestCase`는 사람이 검토하는 시험 정의, `실행 정보`는 프로그램이 읽는 수행 명세입니다. 단순 조회는 `execution-spec-v2-read` 단계·부족 정보·준비 검사를 씁니다([구현 구분](docs/code-audit/REVIEW.md), [1차 검증 범위](docs/READ_EXECUTION_SPECIFICATION.md)).

실제 NeoFlow 정상 로그인 한 건은 저장 계정 입력·한 번 제출·대시보드 진입까지 확인했습니다([정상 로그인 실행 계약](docs/SAVED_ACCOUNT_LOGIN_EXECUTION.md), [최초 URL 확인](docs/EXECUTION_INITIAL_ENTRY.md)). 2026-10-27 실행 모델을 `qwen3.8:27b`로 바꾼 기록(2026-12-11 Gemma 4로 다시 교체)은 [모델 변경 기록](docs/EXECUTION_MODEL_27B.md)에 있습니다.

## 단계별 구현 상세 (2026-10 기록 포함)

아래 날짜가 붙은 검증은 당시 입력·버전의 기록입니다. 06 매뉴얼 검토·05 시험 계획 등 12월 기능은 [작업 흐름](docs/WORKFLOW_OVERVIEW.md)과 [매뉴얼 결함 검토 계획](docs/manual-defect/PLAN.md)을 따릅니다.

### 2026-10-30 개발·실행 결과

- **작업 저장·복원:** 자료 등록 시 이름과 기존 제출 UUID를 하나의 시험 작업으로 사용합니다. 저장 작업 목록은 생성 시각의 최신순이며, 이름·마지막 탭·자료/메뉴/TC/시험 이력을 재조회합니다. 새로고침 시 선택 작업과 탭을 복원하지만 시험을 자동 재시작하지 않습니다. 구현·운영 검증 범위는 [저장 작업 문서](docs/SAVED_WORKSPACES.md)에 기록했습니다.
- **조회 화면 확인:** 기존 CRUD 16개 템플릿을 보존하고 수집 메뉴와 연결된 조회 화면의 제목·본문을 확인하는 별도 TC를 추가했습니다. NeoFlow 17개 화면을 대상으로 13개 P, 4개는 현재 계정에서 대상 메뉴를 찾지 못해 추가 정보 필요로 남겼습니다. 화면 표시 P는 조회 데이터의 정확성 판정이 아닙니다.
- **목록 검색 확인:** 메뉴 설명에 검색·필터 기능이 명시된 조회 기능에는 별도 TC를 만듭니다. Playwright가 현재 화면의 검색 입력과 서로 다른 목록 행을 관찰하고, 실제 행 수가 줄면서 검색 대상이 남고 남은 모든 행이 검색어에 맞을 때만 코드로 P를 냅니다. 목록이 비거나 검색 적용 여부가 불분명하면 미판정으로 남깁니다. 생성본 `122a1f14-54b8-44e7-b505-523616397abd`는 이전 1,349개 TC ID를 전부 유지하고 검색 TC 2개를 추가해 1,351개입니다. NeoFlow Job 검색은 20→1행(실행 `203b2c00-1c4b-4e75-827e-e4736a62235b`), 사용자 계정명 검색은 5→1행(실행 `dd93f8a6-7580-4138-84d4-380761d39c66`)으로 관찰되어 각각 P였습니다. 중간 사용자명 처리 실패도 미판정으로 보존한 뒤 수정·재시험했습니다.
- **검증 범위:** 선택 Java TC 생성·실행 분류 테스트, 크롤러 14건, AI 실행·증거 22건, 프런트엔드 빌드가 통과했습니다. 위 두 P는 실제 제품의 *목록 검색 동작*에 대한 결과이며, 1,351개 TC 전체의 시험 완료를 의미하지 않습니다. 코드 판정은 UI에서 Jev 판정과 구분해 표시합니다.

**남은 제약:** 기존 CRUD 조회 TC의 값·전체 건수 정확성에는 독립 기대 데이터가 필요합니다. `execution-spec-v2-read` 근거 연결 UI/API는 단순 NO_FILTER·TEXT_PRESENT 범위입니다. 일반 데이터 비교·선택자 편집과 TC 본문 수정은 후속입니다. 조회·검색 보조 TC는 수집 근거가 있는 화면과 지원되는 표·검색 입력 구조에서만 자동 실행됩니다. 접근하지 못한 4개 메뉴는 계정 권한·제품 버전·메뉴 구성을 확인해야 합니다. 등록·수정·삭제·업로드·권한 시험의 데이터 준비·사후 확인·정리는 다음 개발 범위입니다. 외부 LLM 메뉴트리 응답도 현재 사용자가 가져와 검토·승인하는 방식입니다.

sample3의 Server 자료로 새 01~05 흐름을 실제 검증한 [산출물·실행 보고서](docs/SAMPLE3_E2E_2026-10-22.md)를 우선 참고하세요. AUTO 메뉴 생성은 완주하지 못했고 검토 보완본으로 64기능/662TC를 생성했습니다. 선택 72건은 조회 자동화 오류 3건·사전 조건 미수행 69건으로 종료됐습니다. 이번 조회는 Jev 판정 전에 막혔으며, 완전 자동 시험 성공으로 집계하지 않습니다. 실제 드롭다운 선택지 수집과 오류 직후 화면 보존은 추가 수정·검증해 서버에 반영했습니다.

실행 품질 보강: 메뉴 탐색만으로 판정하지 않고 실제 조작 후 명시적 종료와 요구 조건별 증거를 확인합니다. 비동기 화면 대기, iframe 조작, 미수행/미판정 구분, 접속 설정 버전 검사, 증거 별도 저장·상세 조회를 반영했습니다. 이전 한 건 검증은 통신·저장 검증이며 제품 기능의 충분한 수행 검증과 구별합니다. 최신 수정 범위와 제약은 아래 문제 목록의 재수정 현황을 따릅니다.

현재 실행 실패의 HTTP 통신 수정과 우선순위별 남은 문제는 [문제 목록](docs/KNOWN_ISSUES_2026-10-22.md)에 기록합니다. 이번에는 실제 조회 TC 한 건의 로그인부터 결과 저장·UI·보고서까지 검증했으며, 선택된 530개 전체의 자동 시험 품질 검증은 남아 있습니다.

2026-10-22 단계 간 연결 점검에서 탭의 이전 데이터 유지, 실행 준비 상태 오표시, 오래된 AI 소스, Playwright/Chromium 불일치와 Gateway DNS 캐시를 수정해 서버에 반영했습니다. 실제 653개 TC 표시와 연결 검사·준비 버튼을 확인했습니다. 검증 범위와 남은 품질 과제는 [단계 간 연결 점검](docs/PIPELINE_AUDIT_2026-10-22.md)을 참고하세요.

| 화면 | 구현된 기능 | 남은 부분 |
| --- | --- | --- |
| 01 자료 등록 | 역할별 파일 선택, 업로드·파싱·원본 저장, Jev 진행·판정, 실패/차단 문서 교체·전달 복구 | 추출 품질·Jev 판정 보정 |
| 02 화면 수집 | 접속·로그인 테스트, 설정 저장, 현재 서버/원격 PC Playwright 수집, 화면·텍스트·메뉴 구조·이동 근거 | 수집 누락·이동 실패 상세 진단 개선 |
| 03 메뉴트리 | 문서·화면 고정, self-llm-v4 요청 ID·근거 번호 복원, 포함 행 강조·전체 포함·확실한 경로 복원, 기능 편집·분리·제외·승인·6열 Excel | 근거와 기능 사이 의미 연결의 사용자 검토 |
| 04 TC 생성 | 승인 메뉴 또는 기존 메뉴 업로드, 기능구분, 템플릿 생성·저장·검색·페이지·상세·Excel/실행 JSON, 수집 근거가 있는 조회 화면·검색 보조 TC | TC 직접 수정·최종 승인·버전별 검토 |
| 05 시험 실행 | TC별 독립 세션·확인 조건·증거, P 안전장치, 반복 쓰기 차단·재조회·텍스트 다운로드 확인, 조회 화면·목록 검색 코드 검증 | 데이터 값 정확성의 독립 기준, 생성·삭제 데이터 정리와 격리, 전체 제품 품질 검증 |
| 05 판정 검토 | 증거 조회, 사유를 남긴 판정 수정, 후보 확정·기각·추가 시험, 변경 이력, 재시험 준비, Markdown 보고서 초안 | 07 결함 검토·08 리포트 화면으로 옮기기, 기업용 서식 |
| 06 매뉴얼 검토 | 참고 자료 6종·검토 대상 분리, Claude Opus 배치 검토, 근거 인용 대조, 문서 체크리스트, 1-2-6 빠른 경로 | 실제 문서 대량 검토 결과 축적 |

UI는 Postman을 참고한 좌측 단계 탐색과 접기·펼치기, 표 페이지 나누기를 사용합니다. Inter 기본 13px, 코드 영역 JetBrains Mono, 주황색 주요 버튼과 한국어 안내를 사용합니다.

## 업무 흐름과 모델 역할

```text
기능리스트 + 매뉴얼(필수), 시험합의서(선택)
  → 업로드·파싱·저장 → 프로그램 검사 + Jev 사전 점검
  → 접속·로그인 확인 → Playwright 화면·구조 수집
  → 통합 메뉴트리 검토·승인 또는 기존 메뉴트리 업로드
  → 프로그램 코드 + 버전 관리 템플릿으로 TC 생성
  → 시험 계획(Claude Opus: TC별 실행·해당 없음·자료 필요·수동, 화면 기준 절차)
  → TC별 코드 절차 또는 조작 계획(Qwen 또는 Claude) → 독립 Playwright 세션·증거 수집
  → 지원 범위의 코드 판정 또는 Jev/Claude 판정(.9 기준) → 사용자 결과 검토
  → 06 매뉴얼 검토(Claude Opus) → 07 결함 검토 → 08 보고서·재시험(미구현)
```

| 역할 | 현재 사용 방식 |
| --- | --- |
| 문서 사전 점검 | 프로그램의 추출 품질 검사 + Jev의 역할·가독성·제품 일치 판단 |
| 메뉴트리 작성 | 공통 지침을 외부 LLM에 한 번 등록 → 제품별 프롬프트 전달 → JSON 가져오기·검토. 로컬 자동 생성 버튼은 숨김 |
| 현재 메뉴트리 TC 생성 | LLM 없이 Java 생성기와 menu-tc-v3.json 템플릿 |
| 시험 계획 | 실행 전 기능마다 Claude Opus가 TC별 결정과 절차를 만듦(`LLM_USE_TC_PLAN`으로 로컬 Gemma 가능). 결제·탈퇴 등은 코드가 수동으로 돌림 |
| 조작 계획 | 코드 기반 메뉴 이동·조회/단일 조작 완료 기준 + 로컬 Gemma 4(기본) 또는 Claude(`EXECUTION_PLANNER_PROVIDER=claude`) 보완 계획 |
| 실제 수행 | Playwright, 관찰 요소 클릭·입력·선택·허용 링크 이동 |
| 시험 판정 | 지원되는 조회 화면·검색 동작과 명시적 문구는 코드가 증거를 대조하고, 그 밖의 항목은 Jev(기본) 또는 Claude가 실제 텍스트·수행 기록과 TC 기대 결과를 비교 |
| 수집 검토·매뉴얼 검토 | 02 판단 못 한 항목은 Claude Haiku, 06 매뉴얼·제품설명서 결함 후보는 Claude Opus. 모델 배정은 `manual-review-service/llm_models.py`의 `LLM_USE_<용도>` |

05 시험 계획·02 수집 검토·06 매뉴얼 검토는 Claude API로 내용을 보냅니다. 05 조작 계획·판정은 설정한 경우에만 Claude로 보내며, 로컬 모델과 Claude 사이 자동 대체는 없습니다. **Jev 자체도 외부 TypeSafe API이므로 완전한 오프라인 구성은 아닙니다.** 비밀번호는 어떤 모델에도 전달하지 않습니다. 기존 LLM TC API와 제품 설명 PDF 코드는 별도로 보존하며 PDF 신규 생성·재출력은 기본 비활성화합니다.

## 주요 기능과 현재 제약

### 문서와 사전 점검

- PDF, Excel(xls/xlsx), HWP/HWPX, Word(doc/docx)의 확장자·MIME을 검사하며 파일당 최대 100 MiB입니다. PDF OCR은 현재 수행하지 않습니다.
- 역할은 FUNCTION_LIST, MANUAL, AGREEMENT입니다. 앞의 두 역할이 필수이며 합의서 누락은 경고입니다. 같은 제출 ID 아래 역할별로 저장합니다.
- 원본은 SeaweedFS의 autotest-docs 버킷, 문서별 상태·추출 내용은 submission_files에 저장합니다. 문서 세트 상태와 AI 전달 상태는 별도입니다.
- AI 전달은 NOT_READY/PENDING/FAILED/DELIVERED/BLOCKED, 사전 점검은 READY/READY_WITH_WARNINGS/BLOCKED를 구분합니다. 명백한 제품 불일치·심한 손상은 차단하고 불확실성은 경고로 처리합니다.
- 전달 실패·만료 PENDING은 재업로드 없이 복구합니다. 파싱 실패/차단 문서는 정책에 따라 교체하고 기존 자료는 성공 전까지 보존합니다. 소유권·시도 번호·lease로 늦은 응답을 차단합니다.
- Jev 키 누락·장애 시 문서 사전 점검은 경고와 함께 규칙 검사 결과로 진행할 수 있습니다. 실행 판정의 근거 부족을 P로 처리한다는 뜻은 아닙니다.

### 화면 수집과 메뉴트리

- 현재 서버 실행을 기본으로 연결 확인 → 로그인 확인 → 설정 저장 → 화면 수집 순서로 사용합니다. 다른 PC에서만 대상에 접근할 수 있으면 원격 실행기를 사용합니다.
- 수집은 조회 중심이며 위험 동작을 제한합니다. 메뉴 경로·동일 URL의 다른 화면 상태·iframe 로딩·캡처·이동 근거를 구분하며 부분 수집을 전체 확인으로 취급하지 않습니다.
- 통합 메뉴트리는 기능리스트·매뉴얼·수집 결과를 고정하고 관찰한 웹 구조를 우선합니다. 근거의 형식적 일치와 의미적 연결 확인은 구분합니다.
- Excel은 1depth~5depth와 메뉴 설명의 6열입니다. 구조 행과 실제 기능 행을 구분합니다. 부분 초안·모의 결과·오래된 입력을 승인 완료로 취급하지 않습니다.
- 사용자 LLM 경로는 self-llm-v4 공통 규칙을 한 번 등록하고 제품별 프롬프트에는 요청·자료만 제공합니다. 고정 입력과 연결된 requestId 및 E0001 형식의 근거 번호를 사용하고 서버가 원문을 복원합니다. 다른 요청·존재하지 않는 근거는 거절하며 의미 연결은 사용자가 검토합니다. 외부 LLM에 자료를 자동 전송하지 않습니다.

상세: [화면 수집·원격 실행기](docs/REMOTE_CRAWL_AGENT.md), [통합 메뉴트리](docs/FUNCTIONAL_MENU_WORKFLOW.md), [공통 작성 규칙](frontend/public/downloads/menu-tree-common-rules.md).

### 메뉴트리 TC 생성

현재 04에는 생성 전 기능구분·로그인 URL 선택과 생성 후 검색·상세 확인·다운로드가 있습니다. 03 메뉴 편집·승인과 06/07 판정 수정·증거 검토·재시험도 이미 구현돼 있습니다. 생성 TC의 본문이나 v2-read의 bindings를 저장하는 기능과 이 검토 기능들을 혼동하지 않습니다. 실행기는 Excel을 직접 파싱해 수행하는 대신 서버에 저장한 TC JSON을 사용합니다.

- 승인된 현재 메뉴의 기능 ID·전체 경로·설명·기능구분을 입력으로 씁니다. 경로가 같아도 다른 기능 ID를 임의로 합치지 않습니다.
- 로그인은 기능당 27건, 주요기능·부가기능은 기능당 9건, CRUD는 기능당 16건, 제품별 공통·문서 시험은 68건을 추가합니다. 로그인 기록 조회는 인증 기능으로 자동 분류하지 않으며 사용자 명시 분류는 보존합니다.
- 비적용 가능 항목도 생성합니다. 결과는 null/Excel 빈 셀이며 P/F/N/A는 실행 후 판정합니다. 결함 열은 **작성 예시**이지 실제 발견 결함이 아닙니다.
- XLSX 또는 rows 배열의 JSON을 TC 탭에서 올릴 수 있습니다. 업로드 메뉴는 사용자 제공 입력이며 화면 근거 검증 결과가 아닙니다. 문서 등록·검증은 필요합니다. XLSX 업로드는 첫 시트의 depth 열을 읽으며 여러 제품을 자동 병합하지 않습니다.
- 소유권·입력 digest·메뉴 revision을 검사하고 같은 입력은 재사용합니다. 원본 변경 후 과거 결과를 보존하고 변경 표시·다운로드/실행 시작 제한을 적용합니다.
- Excel은 TestCase 16열, 실행 정보 20열, 생성 정보 시트로 구성됩니다. TestCase는 사람용 시험 정의이고 실행 정보는 프로그램용 명세입니다. 단순 조회는 `execution-spec-v2-read`의 단계 코드와 구체적인 누락 정보가 생성됩니다. 연결되지 않은 기대값·대상은 `NEEDS_CONTEXT`이며 시험 준비와 실행 전에 검사합니다. 나머지는 기존 `execution-spec-v1` 초안입니다. Excel 편집은 서버에 자동 반영하지 않습니다.

상세: [메뉴트리 TC 생성기·샘플 재현](docs/MENU_TC_GENERATOR.md). TC마다 수행 방식(자동·수동·제외)을 정할 수 있습니다(2026-11-08): [TC 수행 방식](docs/TC_EXECUTION_MODES.md). 기존 /test-cases LLM 생성 흐름과 /menu-test-cases 템플릿 흐름은 별도입니다.

### 시험 실행 프로토타입

2번 화면 수집과 5번 시험 실행은 소요 시간·현재 메뉴/TC·실행 단계를 자동 갱신한다. TC에는 처리율과 판정/미완료 수를 표시하며, 전체 화면 수를 알 수 없는 수집에는 임의의 완료율을 표시하지 않는다. 종료 후 시계는 멈춘다.

화면 수집 시계는 버튼 클릭 시각을 고정해 요청 대기도 포함하고, 주기적인 조회나 소요 시간 누락/0 응답으로 초기화하지 않는다. 시작·종료 시각을 탭 세션에 보존한다. 진행 카드는 실행 중 주황색, COMPLETED/DONE 정상 탐색 종료 초록색, 중단·오류·한도 종료 빨간색이다. 녹색은 탐색 종료 상태이며 모든 메뉴 검증 완료를 뜻하지 않는다. 캡처 수는 정상 확인·진단·상태 정보 없음으로 합계를 맞추고, 고유 화면/동일 상태 재캡처/캡처 전 이동 실패는 별도 표시한다. 수집 기반 메뉴트리 초안은 접기·펼치기를 지원한다.

- **화면 이어서 수집**: 종료·중단된 작업의 캡처를 새 작업에 보존하고 같은 화면은 중복 저장하지 않는다. 이동 경로는 재탐색하여 미방문·로딩 미완료·이동 실패 화면을 다시 확인한다. 문서·대상·접속·범위가 바뀌면 새 수집이 필요하다. 시간·화면 수·깊이·로딩 한도는 조정 가능하며 합산 500화면/64MiB 한도는 유지한다. 원격 PC는 새 실행기 패키지가 필요하다.
- **TC 이어서 준비**: 완료 판정과 증거는 이전 실행에 보존하고 미완료 브라우저 TC만 새 실행으로 준비한다. 공통·문서 시험, 완료된 미판정은 별도 검토·선택 재시험 대상이다. 데이터 변경 허용 시험에서 중단 당시 진행 중이거나 오류/추가 정보 상태인 TC는 자동 반복하지 않는다. 이어서 준비 후 실행 요청으로 시작한다.

- 기능 ID·전체 경로로 TC를 묶습니다. 5depth가 비어 있어도 마지막 유효 기능을 유지하며 공통·문서 항목은 별도 그룹으로 보존합니다.
- 준비 시 TC 원본·메뉴/템플릿 버전·범위·URL·메모·데이터 변경 허용 여부를 별도 이력에 고정합니다. TC 원본 결과는 덮어쓰지 않습니다.
- Test connection 팝업은 현재 서버/원격 PC의 기존 검사를 사용합니다. 로그인 필요 선택 시 계정 입력·로그인 확인까지 검사하며, HTTP 2xx/3xx·loginVerified(로그인 선택 시)·접속 설정 저장 성공을 확인해 초록색으로 표시합니다. **실제 TC 워커는 현재 로컬 서버 실행만 연결**돼 있습니다.
- 화면 변경 이벤트마다 Qwen을 호출하지 않습니다. 각 TC를 새 브라우저 세션에서 수행하고 관찰 후 다음 절차를 계획합니다. 현재 Qwen 계획은 최대 12회·계획당 1조작이며, 브라우저 기본 API의 8조작 상한과 다릅니다. 일반 계획 호출의 실효 한도는 300초·TC 전체 일반 예산은 900초입니다. 저장 계정 정상 로그인·최초 복구 계획은 최대 300초와 남은 TC 예산, 새 단순 조회 명세는 최대 60초입니다. 실제 시험 동작과 명시적 FINISH 뒤 판정합니다.
- Jev confidence 기본 기준은 0.9이며 낮은 신뢰도·근거 부족은 미판정입니다. 검증된 정확도 90%를 뜻하지 않습니다. 사유는 선택·신뢰도·실행기 진단 중심이며 상세 원인 설명은 개선 대상입니다.
- 실제 텍스트·스크린샷·동작·계획·TC별 확인 조건을 조회합니다. Jev는 이미지를 판단하지 않으며 캡처는 사용자 검토용입니다. 1MiB 이하 CSV/TXT/JSON/TSV 다운로드 내용과 해시를 수집하며 잘린 파일·바이너리 내용은 검증 완료로 취급하지 않습니다.
- 원문 기대 조건·올바른 대상·전체 수행·관찰 근거가 충족돼야 P를 허용합니다. 실제 값의 재조회가 필요한 변경 시험은 성공 메시지만으로 통과하지 않습니다. 첫 실패·반복 쓰기·이전 F 뒤 성공은 보존하고 검토 대상으로 남깁니다. 이 안전장치로 실제 모델의 미판정 비율이 늘 수 있습니다.
- 시험 파일 전달, 네이티브 앱, 확인/입력 팝업 응답, 공통·문서 시험 자동 수행은 미지원입니다. 같은 출처 iframe의 관찰·기본 조작은 지원하지만 다른 출처 iframe 전체 시험을 지원한다는 의미는 아닙니다.
- 로그인은 저장한 설정의 정확히 같은 URL에만 재사용합니다. 수동 로그인은 미지원이고, SSO·2단계 인증 제품은 "세션 로그인"(저장한 세션·직접 로그인으로 받은 세션)으로 실행합니다. 데이터 변경 비허용 시 POST 등이 막혀 POST 기반 조회도 제약에 걸릴 수 있습니다.
- 단일 TMS 인스턴스를 가정합니다. 취소는 배치 전 검사와 결과 저장 시 fencing을 사용하며 조작을 즉시 강제 종료하지는 않습니다. 재시작 시 RUNNING은 INTERRUPTED로 닫고 재시험은 새 이력을 만듭니다.

| 구분 | 값 |
| --- | --- |
| 실행 상태 | PREPARED, WAITING_EXECUTOR, RUNNING, COMPLETED, PARTIAL, FAILED, INTERRUPTED, CANCELED |
| 항목 수행·판정 상태 | 대기, 수행 완료, 추가 정보 필요, 수행 오류, 검토 필요 등 |
| 시험 판정 | P / F / N/A / 미판정(null) |

F는 결함 후보이며 담당자 검토가 필요합니다. 06/07에서 사유를 남겨 판정·결함 상태를 바꾸며 자동 결과와 수정 이력을 보존합니다. 재시험 준비만으로 실제 실행을 시작하지 않습니다. 상세: [dev5 시험 실행](docs/TEST_EXECUTION_DEV5.md).

## 서비스 구성과 저장소

| 서비스 | 호스트 포트 | 역할 |
| --- | --- | --- |
| frontend | 5173 기본, 실행 시 지정 가능 | React·TypeScript·Vite 작업 화면 |
| api-gateway | 8080 | 제출·수집·실행 API 라우팅 |
| auth-service | 8081 | 웹 로그인 계정·쿠키(JWT) 발급. 역할별 권한은 후속 |
| test-management-service | 8082 | 문서·메뉴·TC·실행 이력 및 실제 워커 |
| test-execution-service | 8083 | 골격. 현재 실행 워커는 TMS에 있음 |
| report-service | 8084 | 리포트 골격 |
| ai-service | 8005 | 문서 접수·Jev 검사·메뉴/문서 생성, 05 조작 계획(Gemma/Claude)·판정(Jev/Claude) |
| manual-review-service | 없음(내부망) | 06 매뉴얼 검토·05 시험 계획·02 수집 검토(Claude), 문서 OCR. `COMPOSE_PROFILES=manual-review` |
| caddy(운영 구성) | 443/80, 이 PC 18443 | HTTPS 단일 진입점. 운영 구성에서는 위 내부 포트를 열지 않음 |
| crawler-service | 8006 | Playwright 수집·접속 검사·TC 브라우저 수행 |
| Ollama | 21434 → 내부 11434 | 로컬 모델(`gemma4:26b-a4b-it-qat`, 한 번에 하나만 적재) |
| PostgreSQL 16 + pgvector | 5432 | 운영 autotest, 격리 테스트 autotest_test |
| SeaweedFS | 8333 / 8334 / 9333 | S3 / S3 gRPC / Master |

Gateway의 /api/submissions/**와 /api/crawl-agents/**는 TMS로 연결됩니다. **실제 실행 API도 /api/submissions/{id}/executions로 TMS에 연결**되며 별도 서비스의 /api/executions/** 라우트와 다릅니다. AI·crawler 내부 API는 내부 토큰으로 직접 호출하고 Vite /api는 localhost:8080으로 프록시합니다.

```text
frontend/                      단계별 UI, 연결 팝업, 실행 결과
test-management-service/       Java 업무 API·저장·실행 워커
  src/main/resources/db/migration/  Flyway V1~V36
  src/main/resources/tc-templates/  버전 관리 시험 기준
ai-service/                    FastAPI, Jev, Ollama/Claude, 생성·조작 계획·판정
manual-review-service/         FastAPI, Claude(llm_models.py), 06 검토·05 시험 계획·OCR
crawler-service/               로컬 Playwright·Windows 원격 실행기
api-gateway/                   Spring Cloud Gateway
auth-service/                  로그인 계정·JWT
report-service/, test-execution-service/  골격
db/, common-lib/               PostgreSQL 이미지·Java 공통 모듈
sample/, scripts/, output/, docs/   원본·검증·기록·상세 계약
```

주요 영속 데이터는 submissions/submission_files, submission_ai_deliveries, product_description_jobs, tc_generation_jobs, playwright_crawl_setups, playwright_crawl_jobs, functional_menu_jobs, menu_tc_sets, test_execution_runs/evidence, submission_workspaces입니다. V21은 메뉴 TC, V22는 업로드 메뉴, V23~V25는 실행·증거, V26은 작업 이름·마지막 탭, V31~V35는 문서 페이지 추출·시험 세트 요약·결함 검토·브라우저 확인 기록·TC 시험 계획, V36은 08 회귀(결함 대장·패치 판·대조)입니다. 과거 메모리 TC 저장소와 현재 영속 생성 결과를 혼동하지 않습니다. Hibernate는 ddl-auto=validate이며 기존 Flyway 파일을 수정하지 않습니다.

## 주요 API

회원용 요청은 X-Member-Id, 내부 요청은 X-Internal-Token을 사용합니다. 개발용 회원 헤더는 실제 인증의 대체물이 아닙니다. 업무 허브는 `Authorization: Bearer atk_...` API 키로 호출하며, 게이트웨이가 X-Member-Id를 키의 회원으로 덮어씁니다. `/health`·`/whoami` 외 허브 요청에는 `X-Hub-Version: x.y.z`가 필요합니다.

| Method | 경로 | 기능 |
| --- | --- | --- |
| GET | /api/submissions/workspaces | 이름 있는 저장 작업 목록·산출물 이력 수 |
| GET / PATCH | /api/submissions/{id}/workspace | 저장 작업 불러오기·이름/마지막 탭 저장 |
| POST | /api/submissions | 첫 문서: multipart file/productId/role/workspaceName(선택) |
| GET | /api/submissions/{id} | 문서·전달·사전 점검 |
| POST | /api/submissions/{id}/files | 추가 역할 문서 |
| POST | /api/submissions/{id}/files/{role}/replace | 실패·차단 교체 |
| POST | /api/submissions/{id}/ai-delivery/retry | 전달 복구 |
| GET / PUT | /api/submissions/{id}/playwright-setup | 접속 설정 |
| GET / POST | /api/submissions/{id}/playwright-crawls | 이력·CONNECTION/LOGIN/CRAWL 작업 |
| POST | /api/submissions/{id}/playwright-crawls/{job}/cancel | 수집·검사 중단 |
| GET / POST | /api/crawl-agents | 원격 PC 조회·등록 |
| GET / POST | /api/submissions/{id}/functional-menu | 메뉴 이력·생성 |
| POST | /api/submissions/{id}/functional-menu/upload | 메뉴 XLSX/JSON 업로드 |
| POST | /api/submissions/{id}/functional-menu/{job}/prompt 또는 /import | 프롬프트·JSON 가져오기 |
| PUT | /api/submissions/{id}/functional-menu/{job}/draft 또는 /approval | 메뉴 저장·승인 |
| GET | /api/submissions/{id}/functional-menu/{job}/download | 메뉴 Excel |
| GET / POST | /api/submissions/{id}/menu-test-cases | TC 이력·생성 |
| GET | /api/submissions/{id}/menu-test-cases/{set}/download | TC Excel |
| GET / POST | /api/submissions/{id}/executions | 실행 이력·준비 |
| POST | /api/submissions/{id}/executions/{run}/start 또는 /cancel | 실행 요청·중단 |
| POST | /api/submissions/{id}/executions/{run}/review 또는 /retry | 수정 이력·결함 검토·새 재시험 준비 |
| POST | /api/submissions/{id}/executions/{run}/resume | 완료 결과 보존·미완료 TC 이어서 준비 |
| POST | /api/submissions/{id}/playwright-crawls/{job}/resume | 기존 캡처 보존·미완료 화면 이어서 수집 |
| GET | /api/submissions/{id}/executions/{run}/report | Markdown 시험 보고서 초안 |
| GET | /api/v1/hub/whoami, /api/v1/hub/health | 허브: 키 확인(게이트웨이 응답)·서버 상태와 최소 허브 버전 |
| GET | /api/v1/hub/workspaces, /workspaces/{id}/summary | 허브: 내 작업 목록·작업 요약과 최근 실행(웹 링크 `webPath` 포함) |
| GET | /api/v1/hub/workspaces/{id}/runs, /runs/{run}, /runs/{run}/report | 허브: 실행 이력·실행 상태·Markdown 보고서. 다른 회원의 작업은 404 |
| POST | AI /api/v1/test-executions/feature | 내부 기능별 계획·수행·판정 |
| GET | AI /api/v1/test-executions/capabilities | 모델·Jev 설정, 품질 검증과 별개 |
| POST | crawler /api/v1/tc-browser/open, /{session}/step, /{session}/close | 내부 브라우저 세션 |

기존 LLM TC의 /api/submissions/{id}/test-cases와 제품 설명 /product-description API는 보존합니다. 과거 /crawl 요청 목록 수집 API는 현재 시험 실행 흐름과 다릅니다.

## 회사에서 사용하기 (2026-11-09)

autoTest 는 **서버 한 대**에서 Docker 로 돌고, 사용자는 브라우저로 접속한다. 개인 PC(DESKTOP-JA2IHD6)의 `https://localhost:18443` 은 검증용이며 그 PC 에서만 열린다. 회사에서는 사내 서버 PC 에 운영 구성으로 올리고 각 PC 가 그 주소로 접속한다.

회사 서버 후보: 문서상 Windows 11 · RAM 32GB PC(`C:\Users\tta\autoTest`)에 개발 구성으로 이미 띄워 둔 서버가 있다(2026-11-04 기준). 개인 PC(Docker 메모리 7.8GB)에서는 27B 모델·매뉴얼 검토(OCR)를 돌릴 수 없었으므로 실제 모델 시험은 회사 서버에서 한다.

### 서버 PC 에서 (한 번)

1. **최신 코드**: `git fetch` 후 `main`(또는 `dev-integration`)을 받는다.
2. **운영 구성으로 전환**: [운영 배포](docs/PRODUCTION_DEPLOYMENT.md) 4장 순서. 요약:
   - DB 백업(`pg_dump -Fc` 를 컨테이너 안에서 만들고 꺼냄. PowerShell `>` 로 리다이렉트하지 않음)
   - 기존 볼륨의 DB 비밀번호를 `ALTER USER` 로 먼저 변경
   - `.env` 에 `AUTOTEST_SITE_ADDRESS`(서버 IP·사내 이름, 쉼표로 여러 개), `DB_PASSWORD`, `OLLAMA_MODELS`(기본 `gemma4:26b-a4b-it-qat`, Docker 메모리 28GB 이상) 추가. 매뉴얼 검토를 쓰려면 `COMPOSE_PROFILES=manual-review`
   - `.env` 의 `COMPOSE_FILE=docker-compose.yml;docker-compose.prod.yml`, `COMPOSE_PATH_SEPARATOR=;` 로 두면 `docker compose up -d --build` 만으로 운영 구성이 된다(개발 구성 오실행 방지)
   - 개발 구성에서 넘어올 때 생기던 '로그인 정보 저장 실패'는 이미지·일회성 초기화로 자동 해결된다([8-2](docs/PRODUCTION_DEPLOYMENT.md))
3. **서버 PC 설정**(관리자): 방화벽 443·80 을 개인(Private) 프로필에서만 허용, IP 고정(DHCP 예약), **절전 해제**, Docker Desktop 자동 시작. 절전 상태가 길면 12시간짜리 내부 인증서 갱신이 밀려 '인증서 만료'가 날 수 있다(그때는 1~2분 뒤 새로고침 또는 `docker compose restart caddy`).
4. **확인**: `node scripts/run-all-tests.mjs` (모든 자동 테스트, 테스트 DB·JDK 는 일회용 컨테이너), 브라우저로 `https://<서버주소>` 접속, 실제 모델로 TC 1건 실행.

### 각 사용자 PC 에서

1. `https://<서버주소>/downloads/autotest-server-ca.crt` 를 받아 Windows '신뢰할 수 있는 루트 인증 기관'에 설치한다(사내 CA, 한 번).
2. `https://<서버주소>` 로 접속한다. ATDT 의 "시험 웹앱" 바로가기에도 이 주소를 넣는다.
3. 서버의 `caddy_data` 볼륨을 지우면 CA 가 바뀌어 모든 PC 에 다시 설치해야 한다.

### 회사 PC 에서 개발할 때

- `dev-integration` 브랜치에서 작업한다. `.env` 는 git 에 없다(DB·저장소·내부 토큰, Jev 키) — 서버의 `.env` 를 쓰거나 USB·비밀번호 관리자로 옮긴다.
- 서버를 운영 구성으로 띄운 PC 에서 화면만 고칠 때: `npm --prefix frontend run dev:local-prod` → `http://localhost:5173` (`/api` 는 그 PC 의 `https://localhost:18443` 로 전달, 데이터는 실제 서버와 같음).

## 환경 설정과 실행

Java 21, Gradle Wrapper 8.10.2, Spring Boot 3.5.6, Python 3.13, Node.js 24.21.0(.nvmrc), npm 11.x, Docker Compose를 사용합니다. 아래 개발 구성에는 프런트엔드가 포함되지 않습니다.

**사내 서버 운영:** Docker만으로 전체를 빌드·실행하는 `docker-compose.prod.yml` 구성은 [운영 배포](docs/PRODUCTION_DEPLOYMENT.md)를 따릅니다. HTTPS 진입점 하나, frontend 포함, 내부 포트 비공개 구성입니다. 업무 허브 연동 설계는 [허브 연동](docs/HUB_API_INTEGRATION.md)을 참고하세요.

루트 .env는 사용자가 작성하며 Git에 포함하지 않습니다.

```dotenv
S3_ACCESS_KEY=your-access-key
S3_SECRET_KEY=your-secret-key
PRODUCT_DESCRIPTION_INTERNAL_TOKEN=your-long-random-internal-token
TYPESAFE_API_KEY=your-typesafe-key
PRODUCT_DESCRIPTION_GENERATION_ENABLED=false

# 기존 문서·메뉴 생성 설정. 시험 실행 로컬 모델은 이 설정과 별도이다.
LLM_MODE=real
LLM_PROVIDER=ollama
LLM_MODEL=qwen3:4b
# 시험 실행 로컬 모델: 위 생성 설정과 별도(예전 이름 EXECUTION_QWEN_MODEL)
EXECUTION_LOCAL_MODEL=gemma4:26b-a4b-it-qat
# CPU 로컬 모델 시간 한도(docs/LOCAL_LLM_CLOSED_NETWORK.md)
EXECUTION_ROUND_TIMEOUT_SECONDS=900
EXECUTION_CASE_TIMEOUT_SECONDS=3600
EXECUTION_FEATURE_TIMEOUT_MINUTES=240

# Claude(06 매뉴얼 검토·05 시험 계획·02 수집 검토, 선택 시 05 조작·판정)
ANTHROPIC_API_KEY=
COMPOSE_PROFILES=manual-review
MANUAL_REVIEW_CLAUDE_MODE=real
EXECUTION_PLANNER_PROVIDER=ollama
EXECUTION_JUDGE_PROVIDER=jev
```

전체 항목과 설명은 [.env.prod.example](.env.prod.example)에 있습니다.

Compose 기본 LLM_MODE는 mock이므로 실제 문서·메뉴 생성에 쓸 때 명시적으로 바꿉니다. `MANUAL_REVIEW_CLAUDE_MODE`도 기본 mock(네트워크 없음)입니다. 시험 실행은 기본 로컬 Gemma 경로이며 Jev 판정이면 Jev 키, Claude 계획·판정이면 `ANTHROPIC_API_KEY`가 필요합니다. DB 개발 계정은 Compose의 test/test, DB는 autotest입니다. S3_BUCKET을 .env에 적는 것만으로 저장 버킷이 바뀌지는 않습니다.

```powershell
# 루트에서 실행. TMS/Gateway 이미지는 미리 만든 JAR을 복사한다.
# auth/report/test-execution Dockerfile에는 별도 Gradle 빌드 단계가 있다.
.\gradlew.bat :auth-service:bootJar :test-management-service:bootJar :test-execution-service:bootJar :report-service:bootJar :api-gateway:bootJar
docker compose up -d --build
docker compose exec ollama ollama pull gemma4:26b-a4b-it-qat
curl.exe http://localhost:8082/actuator/health
```

다른 터미널에서 프런트엔드를 실행합니다.

```powershell
npm ci --prefix frontend
npm run dev --prefix frontend -- --host 127.0.0.1 --port 4173
```

브라우저 주소는 http://127.0.0.1:4173이며 포트를 지정하지 않은 Vite 기본은 5173입니다. 호스트 Ollama와 충돌하지 않도록 컨테이너 API는 http://localhost:21434로 노출합니다.

시험 실행은 AI 컨테이너의 EXECUTION_LOCAL_MODEL(기본 gemma4:26b-a4b-it-qat, 예전 이름 EXECUTION_QWEN_MODEL), OLLAMA_BASE_URL, CRAWLER_SERVICE_URL, MANAGEMENT_SERVICE_URL, EXECUTION_JEV_MIN_CONFIDENCE(기본 .9)를 사용합니다. 실행 모델은 `docker compose exec ollama ollama pull gemma4:26b-a4b-it-qat`로 준비합니다(폐쇄망은 모델 볼륨 복사). **추가 변수는 현재 Compose가 모두 전달하지 않으므로** 기본값을 바꾸려면 Compose environment/override에 명시합니다. 모델 설치 확인은 실제 추론 성공과 다릅니다. TMS의 execution.worker.enabled=false는 격리 테스트에서 자동 소비를 막을 때 사용합니다.

과거 Qwen 8B 검증은 [2026-10-23 기록](docs/EXECUTION_V3_2026-10-23.md), Qwen 27B·인증 상태·실제 로그인은 [2026-10-27 기록](docs/EXECUTION_MODEL_27B.md), 현재 Gemma 4 측정·설정은 [폐쇄망 로컬 LLM 설정](docs/LOCAL_LLM_CLOSED_NETWORK.md)을 참고합니다. 명시적 문구 검증과 Jev 의미 판정은 구분하며, 포괄적 기대 결과는 검토 필요로 남을 수 있습니다.

### 변경 반영과 데이터 보존

- Java 소스는 bind mount가 아니므로 JAR 빌드 후 이미지를 재빌드·재생성합니다.
- AI·crawler 소스는 bind mount입니다. AI는 reload를 사용하고 Node crawler는 재시작이 필요합니다. 의존성 변경 시 이미지를 재빌드합니다. 다른 worktree를 마운트한 서버에 현재 소스가 반영됐다고 가정하지 말고 mount를 확인합니다.
- .env 변경은 재생성 후 반영됩니다. 키·모델 설정·영속 볼륨을 유지합니다. setup.ps1은 과거 초기화 스크립트이므로 현재 설치에 쓰지 않습니다.
- 원본 자료, DB, 모델·생성 cache, 자격정보 키 볼륨을 보존합니다. 비밀번호를 로그·모델 입력·메모에 넣지 않습니다.
- 운영 스키마 변경 전 custom-format 백업을 확보하고 복원 검증은 별도 DB에서 합니다. PowerShell에서 바이너리 dump를 텍스트 리다이렉션하지 않습니다.

```powershell
New-Item -ItemType Directory -Force backups | Out-Null
docker compose exec -T db pg_dump -U test -d autotest -Fc -f /tmp/autotest-before-change.dump
docker compose exec -T db pg_restore --list /tmp/autotest-before-change.dump
docker compose cp db:/tmp/autotest-before-change.dump backups/autotest-before-change.dump
```

2026-10-22 확인 환경에서는 사용자 승인 후 V24와 실행 프로토타입을 반영하고 내부 API 연결·모델 설정을 확인했습니다. 서버 기동 검증이며 실제 NeoFlow 전체 시험 완료를 뜻하지 않습니다.

## 검증과 확인된 한계

운영 autotest를 테스트에서 초기화하지 않습니다. Java 통합 테스트는 이름이 _test로 끝나는 격리 DB만 사용합니다. 테스트 DB를 처음 만들 때만 docker compose exec -T db createdb -U test autotest_test를 실행합니다.

```powershell
$env:AUTOTEST_TEST_DATABASE_URL = 'jdbc:postgresql://localhost:5432/autotest_test'
.\gradlew.bat :test-management-service:test --tests '*MenuTcIntegrationTest' --tests '*ExecutionFeatureClassificationTest'
Remove-Item Env:AUTOTEST_TEST_DATABASE_URL

docker compose exec -T ai-service python -m unittest test_execution_test -v
node --test crawler-service/tc-execution.test.js
npm run build --prefix frontend

# Vite를 4173에서 실행한 뒤 사용. 다른 주소는 FRONTEND_QA_URL로 지정한다.
node scripts/verify-test-execution-ui.cjs
node scripts/verify-menu-tc-ui.cjs
node scripts/verify-frontend.cjs
```

AI·crawler 테스트는 조작 실패·범위·취소·낮은 confidence를, DB 테스트는 실제 워커 결과 저장·소유권·원본 고정·상태 전이를 검사합니다. UI 검증은 격리 API fixture이며 실제 제품 시험이 아닙니다. 검증 명령 목록이 매 문서 변경마다 모든 모델 시험을 재실행했다는 뜻은 아닙니다.

메뉴 샘플 4개 제품의 435개 기능에서 TC 4,277건을 생성·검증한 기록은 output/menu-tc-samples/에 있습니다. 재현 명령은 .\gradlew.bat :test-management-service:generateMenuTcSamples이며 입력은 sample/menu sample/menu sample.xlsx입니다. 과거 결과 수는 다른 입력·이후 버전의 품질을 보증하지 않습니다.

실제 로컬 Qwen·Playwright·Jev 합성 시험 기록(Gemma 교체 전, 기록):

| 시험 | 관찰된 처리 | 시간 |
| --- | --- | --- |
| 정상 저장 | P, Jev confidence .95 | 11.50초 |
| 오류 저장 | F, Jev confidence .96 | 6.46초 |
| 정상 상세 조회 | confidence .87로 미판정 | 7.12초 |
| 잘못된 상세 조회 | confidence .80으로 미판정 | 5.84초 |
| 시험 파일 누락, 최종 재시험 | 입력 제약으로 차단, NEEDS_CONTEXT·미판정 | 6.07초 |

기록은 output/test-execution/live-*.json과 [상세 검증 문서](docs/TEST_EXECUTION_DEV5.md)에 있습니다. Qwen은 누락 정보 오해·반복 클릭을 보였고 파일 누락 시험에서도 파일 선택을 시도했습니다. 제어 로직이 실행·확정을 제한한 것이며 모델이 완전히 이해했다고 해석하지 않습니다. 통과시키려고 Jev 기준을 낮추지 않았습니다. 실제 제품 전체 품질이나 F→P 오판 방지 완료를 주장하지 않습니다.

기존 제품 설명·LLM TC의 샘플 생성 기록은 해당 커밋과 상세 문서에 보존합니다. 생성·다운로드 성공, 인용 일치, 테스트 개수는 시험 내용의 실무 정확성과 별개입니다.

## 다음 계획

2026-12-11 기준:

1. **로컬 Gemma 실행 확인:** 시험 계정 확인 후 05 TC 재실행(1차는 `LOGIN_FAILED`), TC당 수십 분인 CPU 속도 대책(프롬프트 축소, 정해진 절차는 LLM 없이 실행). 폐쇄망 전환 시 Jev·Claude 단계의 로컬 대체([설정 문서](docs/LOCAL_LLM_CLOSED_NETWORK.md#알려진-문제)).
1. **08 회귀:** 결함리포트 양식 샘플로 분해 확인, 다음 차수 리포트 내보내기, 이후 프로그램 패치 대조. 07은 보류.
1. **07 결함 검토·08 리포트 화면:** 05 판정과 06 후보를 한곳에서 확정·기각하고 수동 TC 판정을 입력. 현재는 05 화면 안의 판정 검토와 Markdown 보고서 초안만 있습니다.
2. **05 Claude 실행 실측:** 실제 제품 TC로 Qwen·Claude 계획과 Jev·Claude 판정 비교, 단계 조작 모델(Haiku)의 시간·비용 측정. 실제 제품 화면을 외부로 보내는 범위는 회사 정책 확인 후.
3. **실행 단위 중단:** Claude 크레딧 부족·키 거부가 나면 TMS 워커가 남은 기능을 돌리지 않고 실행을 멈추기.
4. **Claude 설정 통일:** manual-review-service(`LLM_USE_<용도>`, SDK 1.17)와 ai-service(`EXECUTION_CLAUDE_*`, SDK 2.17)의 모델 배정·SDK 버전 정리.

### 2026-10-27 합의 우선순위 (기록)

2026-10-27 합의한 우선순위입니다. 각 단위 완료 후 구현·검증 범위와 미완료 사항을 보고하고 사용자 첨삭을 반영한 다음 확장합니다.

1. **조회 TC 실행 정보 연결 — 1차 구현:** 기존 구조화 명세를 활용해 단계·미연결 사유를 기록하고 준비/실행 전 검사 및 준비된 명세의 수행 경로를 추가했습니다. TestCase 4,466건의 셀 동일성과 실제 Chromium 합성 시험을 확인했습니다. 2026-11-04 사용자 근거 연결 UI/API를 추가했습니다. 생성본 자동 연결과 일반 데이터 비교는 후속입니다.

2. **근거 기반 명세 보완:** 05에서 수집 화면과 TC 입력·기대 결과·문서 인용을 연결하고 저장하는 경로를 추가했습니다. 선택자·기대값은 추측하지 않고 미확정 항목은 검토 대상으로 남깁니다.
3. **유형별 확장:** 조회 결과를 확인한 뒤 등록·수정·삭제·업로드·권한 등을 순차 보완합니다. TestCase 템플릿 전체 생성과 원본 보존 원칙을 유지합니다.
4. **모델 역할 비교:** 코드는 반복 절차·준비 상태·증거 검사를 담당합니다. Qwen/Jev는 대표 TC에서 명세 보완 품질·오류·시간을 비교한 뒤 역할을 결정합니다. Jev 명세 생성은 아직 구현되지 않았습니다.
5. **조건별 결과·복구:** 수행과 판정, 도구 오류와 제품 결함을 구분하고 조건별 증거·첫 실패·정리 결과를 보존합니다. 초기 화면 확인 이후 정상 이동의 상태 표시도 보완합니다.

아래는 이전 검증에서 이어지는 품질 과제입니다.

최신 합의는 **속도보다 충분한 수행을 우선하며 F여야 할 항목을 P로 확정하는 오류를 줄이는 것**입니다. 일부 미판정은 사용자가 검토하되 과도하게 쌓이지 않도록 원인을 구분합니다. 재시도는 첫 실패를 가리지 않게 보존해야 합니다. 아래 항목은 계획이며 아직 완료 기능이 아닙니다.

1. **메뉴트리 v2 계약:** UI·공통 규칙과 서버의 instructionVersion, 근거 번호 복원, requestId, 가져오기 경고를 맞추고 왕복 검증합니다.
2. **TC별 확인 조건·증거:** 한 기능의 성공을 모든 TC의 P로 확대하지 않고 각 TC의 수행 여부·기대 조건별 증거를 관리합니다.
3. **P 확정·재시도:** 올바른 대상·필요 동작·모든 조건을 확인합니다. 첫 실패와 재시도 결과·모순을 보존하고 실패 후 성공은 검토 대상으로 남깁니다. confidence만으로 P를 확정하지 않습니다.
4. **실제 반영·데이터 격리:** 저장 후 재조회·새로고침·목록/상세 대조, 다운로드 내용, 시험용 데이터와 초기 상태·정리 절차를 연결합니다. 재클릭에 의한 중복 등록·실행을 줄입니다.
5. **실제 제품·결함 주입 검증:** 일부 NeoFlow 기능부터 정상처럼 보이는 잘못된 결과, 일시 실패, 다른 항목 오조작을 시험합니다. F→P 오판과 과도한 미판정을 함께 검토합니다.
6. **사용자 검토·재시험 보완:** 판정 수정·사유·결함 상태·선택 재시험·제품 버전·이전 실패 이력은 이미 구현돼 있습니다. 버전 간 비교 화면과 업무별 재현 절차/기업용 서식이 남아 있습니다.
7. **후속 보관 — 사전 필요 자료:** 실행 전에 파일/폴더를 업로드하고 TC·기능에 연결하는 구상입니다. 요청에 따라 기록만 하며 지금 구현하지 않습니다.
8. **이후 확장:** 이미 있는 같은 출처 iframe·활성 팝업 관찰·결함 상태 저장과 구분해, 다른 출처 iframe·원격 TC 수행·공통/문서 자동 시험·기업용 서식·실제 사용자 인증/인가·표준 판 관리를 보완합니다.

(2026-10-27 당시에는 로컬 Qwen + Jev 유지가 방침이었고, 2026-12 매뉴얼 검토부터 Claude를 도입했습니다.) 상세 완료 기준: [개발 계획](docs/DEVELOPMENT_PLAN.md).

## 주요 변경 이력과 문서

| 시기·커밋 | 변화 |
| --- | --- |
| 초기~3889efb | 모듈·Compose, SeaweedFS·AWS SDK 저장 |
| c1ddc79~6f633e0 | 역할별 문서 영속화·교체·복구, Jev, 비동기 제품 설명·Ollama |
| 2c22791, 6c93464 | LLM 품질 한계 기록, 승인 기반 LLM TC·Excel |
| e10b362~c2b8326 | 로컬/원격 접속·로그인·화면 상태·이동 근거·메뉴트리·부분 결과·웹 구조 우선 |
| 261591c, 19bf085 | 단계별 UI, 탐색·접기·표 페이지·한국어 안내 |
| afc8a49, bce542c | 템플릿 메뉴 TC, 4제품 검증, 메뉴 업로드 |
| 3162660 | 시험 준비·이력·연결 팝업 |
| ab11bd3 | Qwen 계획·Playwright 수행·Jev 판정, 로그인 기록 분류 수정 |
| 582a893 | 당시 사용자 LLM UI·규칙 v2·경고. 당시 제약이며 현재는 self-llm-v4 계약 |
| 56f7fc7, 5757318, d370e0e, ccfe317 | TC별 인증 시작 상태·활성 팝업 관찰, 실행 모델 27B·로딩 대기, 기대 조건 번호 분리 보완 |
| 55ffa3a | 로그인 인증(auth-service 계정·쿠키·JWT) 합침 |
| 65d8a4c~03a1359 | 06 매뉴얼·프로그램 결함 검토(Claude Opus), 1-2-6 경로, 02 수집 Claude 검토, 04 동작 단위 TC·선행 TC, 05 시험 계획, 용도별 LLM 배정 |
| c7e5309~eff4e21 | 05 조작 계획·판정 Claude 선택, 근거 인용 검사, 비교 판정, 단계 조작 모델, Claude 오류 코드·TC별 사용량 |

과거 코드 제출·@test 파싱/ZIP 경로는 현재 문서 기반 시험 흐름이 아닙니다. MinIO를 재도입하거나 과거 구현을 현재 지원으로 설명하지 않습니다. 작업 규칙은 [AGENT.md](AGENT.md), 상세 계약은 [메뉴트리](docs/FUNCTIONAL_MENU_WORKFLOW.md), [TC 생성](docs/MENU_TC_GENERATOR.md), [시험 실행](docs/TEST_EXECUTION_DEV5.md), [개발 계획](docs/DEVELOPMENT_PLAN.md)을 참고하세요.
