# 작업 흐름 01~08 한눈에 보기 (2026-12-08)

화면 왼쪽 단계 01~08이 각각 무엇을 받고, 무엇을 만들고, 어느 서비스·모델을 쓰는지 정리한 안내서다. 세부 계약은 각 단계의 "자세히" 문서를 따른다.

## 전체 그림

```text
01 자료 등록 ──┬─> 02 화면 수집 ──> 03 메뉴트리 ──> 04 TC 생성 ──> 05 시험 실행 ──┐
  (사용자 입력)  │   (사용자 입력: 접속·로그인)                                         │
               └──────────────> 06 매뉴얼 검토 <───────(있으면 사용)────────────────┘
                                      │
                                      v
                               07 결함 검토 ──> 08 리포트·재시험   (미구현)
```

- **사용자가 입력하는 단계는 01과 02뿐이다.** 03·04·05·06은 앞 단계 결과를 검토·승인하는 단계다.
- 두 경로를 모두 지원한다.
  - **전체 경로 1-2-3-4-5-6**: 메뉴트리·TC·시험 실행 결과까지 06 검토에 근거로 쓴다.
  - **빠른 경로 1-2-6**: 01 자료와 02 화면 수집만으로 06 매뉴얼 검토를 실행한다. 03 메뉴트리가 있으면 메뉴 위치를 덧붙이고, 05 시험 실행이 있으면 실행 근거를 덧붙인다.
- 02의 로그인 정보는 암호화해 저장하고, 사용자가 다시 입력하면 갱신한다.
- 모든 산출물은 하나의 **시험 작업**(문서 세트 UUID) 아래 묶인다. [SAVED_WORKSPACES.md](SAVED_WORKSPACES.md)

## 단계별 구성

| 단계 | 사용자가 하는 일 | 만들어지는 것 | 주요 서비스 | 모델 | 상태 |
|---|---|---|---|---|---|
| 01 자료 등록 | 6종 문서 업로드 | 추출 글자, Jev 문서 검증 결과 | TMS, ai-service | Jev(TypeSafe API) | 운영 |
| 02 화면 수집 | 대상 URL, 로그인 정보 입력 | 화면·메뉴 관찰, 캡처, 수집 메뉴트리 | crawler-service(Playwright), 원격 실행기 | 없음(코드) | 운영 |
| 03 메뉴트리 | 자동 생성 결과 검토·편집·승인 | 승인 메뉴트리, Excel | TMS, ai-service | Qwen(로컬 Ollama) 또는 외부 LLM(사용자가 직접 전달) | 운영 |
| 04 TC 생성 | 기능구분 확인, 수행 방식(자동·수동·제외) 지정 | TC 세트, Excel | TMS | 없음(코드·템플릿) | 운영 |
| 05 시험 실행 | 범위 선택, 실행·중단, 판정 확인 | 실행 이력, P/F/N/A, 화면·API 증거 | TMS 워커, crawler-service, ai-service | Qwen(계획), Jev(판정) | 운영 |
| 06 매뉴얼 검토 | 검사 항목 선택, 후보 채택·기각 | 매뉴얼·제품설명서 결함 후보 | TMS, manual-review-service | Claude Opus 5.5(배치) | 운영 |
| 07 결함 검토 | 결함 후보 확정·기각, 수동 TC 판정 입력 | 확정 결함 | — | — | 미구현 |
| 08 리포트·재시험 | 리포트 작성, 패치 후 재시험 | 기업용 리포트, 재시험 이력 | — | — | 미구현 |

### 01 자료 등록

- **문서 6종**: 상담서, 시험합의서, 기능리스트(필수), 사용자 매뉴얼(필수), 제품 정보 기재사항, 제품설명서.
- **형식**: PDF, Word(doc/docx), Excel(xls/xlsx), HWP(hwp/hwpx), TXT. 업로드 때 글자를 추출해 저장하고, 이후 단계는 형식과 상관없이 이 글자를 쓴다.
- **검증**: 업로드 뒤 ai-service로 전달하고 Jev가 문서를 검증한다. 검증이 통과해야 03 자동 생성이 열린다.
- 자세히: [FRONTEND_WORKSPACE.md](FRONTEND_WORKSPACE.md), [HUB_API_INTEGRATION.md](HUB_API_INTEGRATION.md)

### 02 화면 수집

- **설정 화면**: "접속 정보" 하나에 접속 주소를 넣고, 로그인이 필요하면 "로그인이 필요한 제품"을 켜서 로그인 방법(자동 입력 · 직접 로그인해 저장 · 브라우저 인증창)과 계정, 로그인 후 시작 주소를 넣는다. 설명은 "?" 버튼을 눌러야 보인다.
- **접속 테스트**: 버튼 하나로 접속 → (로그인 켜면) 로그인까지 이어서 확인한다. 팝업에 단계별 화면(입력칸은 가림), 화면 문서 응답(HTTP 상태·리다이렉트), 로그인 요청 응답, 막은 요청, 판정 근거(✓/✗)가 실시간으로 나온다.
- **실행 위치**: 이 서버의 Playwright가 기본이다. 고객 PC에서만 열리는 사이트와 직접 로그인은 원격 실행기를 쓴다.
- **허용 범위**: 페이지 이동은 접속 주소의 사이트(+추가 허용 사이트)만. 같은 회사 주소(app.example.com ↔ api.example.com)의 데이터 요청과 로그인 요청(인증 경로만)은 자동 허용하고, CDN의 스크립트·스타일·글꼴도 읽기만 허용한다. 다른 사이트 이미지·데이터 변경 요청은 막는다.
- **로그인 후 수집 시작**: "로그인 후 시작 주소"(예: /dashboard)가 있으면 수집을 그 화면에서 시작한다. 접속 주소가 공개 홈페이지인 제품은 꼭 넣는다.
- **위험 동작**: 메뉴를 클릭하며 화면·메뉴 경로·캡처를 모은다. 삭제·관리 접근처럼 위험한 동작은 하지 않는다.
- **막히는 제품**: query 가 붙은 주소(Vercel 공유 링크 등)는 그대로 넣는다(로그인·직접 로그인 전에 먼저 연다). SSO·2단계 인증·보안문자는 "직접 로그인해 저장"으로 원격 PC에서 로그인한 상태를 저장해 쓴다(만료되면 다시 저장).
- 자세히: [REMOTE_CRAWL_AGENT.md](REMOTE_CRAWL_AGENT.md), [PLAYWRIGHT_CRAWL_IMPROVEMENTS.md](PLAYWRIGHT_CRAWL_IMPROVEMENTS.md), [TARGETED_CRAWL_RETRY.md](TARGETED_CRAWL_RETRY.md)

### 03 메뉴트리

- **입력**: 01 문서와 02 수집을 합쳐 기능별 메뉴 경로·설명·위치·근거를 만든다.
- **작성 방법**: 자동 생성(로컬 Qwen)이나 외부 LLM용 프롬프트 내보내기 → 응답 JSON 가져오기. 외부 LLM으로 자동 전송하지는 않는다.
- **검증**: 근거 인용은 프로그램이 원문 구간을 붙여 검증한다.
- **결과**: 사용자가 검토·승인하면 04의 입력이 된다.
- 자세히: [FUNCTIONAL_MENU_WORKFLOW.md](FUNCTIONAL_MENU_WORKFLOW.md), [MENU_JSON_REVIEW_RULES.md](MENU_JSON_REVIEW_RULES.md), [MENU_PLACEMENT_RECOVERY.md](MENU_PLACEMENT_RECOVERY.md)

### 04 TC 생성

- **생성 방식**: 승인 메뉴트리로 LLM 없이 템플릿(`menu-tc-v3`) 기반 TC를 만든다.
- **템플릿 건수**: 로그인 기능당 27건, 주요·부가기능 9건, CRUD 16건. 제품 공통 39건, 제품설명서 7건, 사용자취급설명서 22건이 추가된다.
- **수행 방식**: TC마다 자동·수동·제외를 지정한다.
- 자세히: [MENU_TC_GENERATOR.md](MENU_TC_GENERATOR.md), [TC_TEMPLATE_DEV6.md](TC_TEMPLATE_DEV6.md), [TC_EXECUTION_MODES.md](TC_EXECUTION_MODES.md), [TC_GENERATION_GUIDELINES.md](TC_GENERATION_GUIDELINES.md)

### 05 시험 실행

- **흐름**: TC 선택 → 실행 snapshot 고정 → 기능별로 Qwen이 조작을 계획 → Playwright가 실제로 수행 → Jev가 P/F/N/A 판정.
- **판정 보류**: 확신이 낮으면 미판정으로 남긴다.
- **수동 TC**: 실행기로 보내지 않고 결과 입력 대기로 둔다.
- **02와의 차이**: 같은 Playwright를 쓰지만 02는 화면을 둘러보며 모으고, 05는 TC를 보고 정해진 조작을 수행한 뒤 판정한다.
- 자세히: [TEST_EXECUTION_DEV5.md](TEST_EXECUTION_DEV5.md), [TEST_EXECUTION_WORKFLOW.md](TEST_EXECUTION_WORKFLOW.md), [EXECUTION_MODEL_27B.md](EXECUTION_MODEL_27B.md), [READ_EXECUTION_SPECIFICATION.md](READ_EXECUTION_SPECIFICATION.md)

### 06 매뉴얼 검토

- **참고 자료**: 01의 6종 문서 전체 글자. Claude가 기억할 자료로 캐시해 두고, 이 문서들은 수정 대상으로 내보내지 않는다. 특히 시험합의서는 절대 수정 대상이 아니다.
- **검토 대상**: 사용자 매뉴얼과 제품설명서만. 문단 블록(M-n, P-n)으로 나눠 위치를 표시한다. 기능리스트는 사용자가 직접 작성하므로 대상이 아니다.
- **검사 항목**:
  - 오탈자·용어, 필수 내용, 참고 자료와 다른 내용
  - 실제 화면(02)과 다른 설명
  - 시험 실행(05)과 다른 설명
  - 지원 종료 소프트웨어 표기(코드 검사)
  - 문서 체크리스트(04 TC 템플릿 `menu-tc-v3.json`의 제품설명서 7항목·사용자 매뉴얼 22항목): 문서 전체를 한 번에 보고 항목마다 제공/미제공/해당 없음/판단 보류로 판정한다. 제공·해당 없음은 원문 인용이 맞아야 인정하고, 미제공은 결함 후보(제안 심각도·품질특성 포함)가 된다. 같은 내용의 구간별 후보는 체크리스트 판정으로 대체한다. 결과 화면에 판정표가 나온다.
- **모델**: Claude Opus 5.5 하나만 쓴다(2026-12-08 결정). Message Batches와 1시간 프롬프트 캐시를 쓴다.
- **근거 검증**: Claude가 낸 근거 인용은 코드가 원문과 대조하고, 맞지 않으면 후보에서 뺀다.
- 자세히: [MANUAL_REVIEW.md](MANUAL_REVIEW.md), [manual-defect/PLAN.md](manual-defect/PLAN.md), [manual-defect/STAGE-9.md](manual-defect/STAGE-9.md), [manual-review-service/defect-criteria.md](../manual-review-service/defect-criteria.md)

### 07 결함 검토 (미구현)

- 05 판정과 06 후보를 모아 결함을 확정·기각하고, 수동 TC의 판정(P/F/N/A)과 근거를 입력한다.
- 화면 자리만 있고 기능은 아직 없다. 계획된 내용 일부는 [TC_EXECUTION_MODES.md](TC_EXECUTION_MODES.md)의 07 항목에 있다.

### 08 리포트·재시험 (미구현)

- 확정 결함으로 기업용 리포트를 만들고, 패치 뒤 재시험 이력을 관리한다.

## 모델과 외부 연결 요약

| 모델·서비스 | 어디서 | 하는 일 |
|---|---|---|
| Jev (TypeSafe API, 외부) | 01, 05 | 문서 검증, 시험 결과 판정 |
| Qwen (로컬 Ollama) | 03, 05 | 메뉴트리 자동 생성, 시험 조작 계획 |
| Claude Opus 5.5 (Anthropic API) | 06 | 매뉴얼·제품설명서 결함 후보 |
| 외부 LLM(사용자 수동 전달) | 03 | 프롬프트를 사용자가 직접 옮겨 메뉴트리 작성 |

Anthropic 사용량 화면에는 06의 Claude 사용분만 나온다. Jev·Qwen 사용분은 그 화면에 나오지 않는다.

## 운영 배포

운영 구성·배포 명령은 [PRODUCTION_DEPLOYMENT.md](PRODUCTION_DEPLOYMENT.md)를 따른다.
