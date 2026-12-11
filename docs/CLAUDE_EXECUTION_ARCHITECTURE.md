# Claude 기반 TC 실행·결함 판정 구조 — 제안 (2026-12-04)

상태: **설계 제안, 미구현.** 현재 실행 계약은 [TEST_EXECUTION_DEV5.md](TEST_EXECUTION_DEV5.md)와 [EXECUTION_MODEL_27B.md](EXECUTION_MODEL_27B.md)를 따른다. 이 문서는 계획·판정 모델을 로컬 Qwen에서 Claude(Opus 주, Haiku 보조)로 옮기는 구조를 정한다. 구현·검증 전까지 이 문서의 내용을 동작하는 기능으로 설명하지 않는다.

## 1. 배경

현재 계획 모델은 Ollama `gemma4:26b-a4b-it-qat`(2026-12-11 교체, `docs/LOCAL_LLM_CLOSED_NETWORK.md`)이며 GPU 없이 CPU로 실행된다.

- 첫 응답의 모델 로딩만 약 90초이고, 계획 1회의 대기 한도를 300초까지 늘렸다.
- 실제 NeoFlow 조회 TC 2건은 각각 약 128초가 걸렸고 둘 다 `INSUFFICIENT .51`, 미판정이었다.
- 기록된 실패는 속도보다 추론 문제가 크다. 기능 설명 문장을 화면 표시 문구로 선택(`승인이 표시된다.` ↔ `상태: 승인`), 완료 후 같은 버튼 반복 클릭, 기대 결과를 조작·확인 조건으로 분해하지 못함.
- 계획 모델은 텍스트 전용이라 스크린샷을 쓰지 않는다.

관찰 요소만 조작하는 제한, 쓰기 반복 차단, 조건 검사, 취소 fencing, 결함 후보 확정/기각 화면은 이미 있다. 이 하네스는 유지하고 그 위의 모델 역할만 바꾼다.

## 2. 역할 분담

| 층 | 담당 | 하는 일 | 하지 않는 일 |
| --- | --- | --- | --- |
| 계획·판정 | Claude Opus 5.5 | 지식 카드 생성, TC 확인 조건 분해, 시나리오 계획, 재계획, 의미 조건 판정 | 화면 단위 반복 조작 |
| 조작·관찰 | Claude Haiku 5.5 | 시나리오 단계별로 관찰을 보고 다음 조작 선택, 관찰 요약 | P/F 판정, 시나리오 변경 |
| 안전·증거 | 프로그램(TMS·AI·crawler) | 관찰 요소만 허용, 쓰기 반복 차단, 증거 수집, 기계 확인 조건 판정 | 의미 해석 |
| 최종 확정 | 사람 | F·결함 후보 확정/기각 | — |

Opus는 TC당 2~3회만 호출하고, 반복이 많은 화면 단위 호출은 Haiku가 맡는다.

## 3. 실행 흐름

```
[준비 · 제품 버전당 1회]
 사용자 문서(매뉴얼·기능리스트) + 크롤링 화면
   └▶ Opus: 기능별 제품 지식 카드 생성 ─▶ DB 저장 ─▶ 사람 검토

[TC 1건]
 1. Opus  : TC + 관련 지식 카드 → 확인 조건 분해 + 시나리오 계획
 2. Haiku : 단계별 관찰 → 다음 조작 선택 (반복)
 3. 프로그램: 조작 제한·증거 수집 (기존 하네스)
 4. Haiku 막힘(요소 없음·예상과 다른 화면) → Opus 재계획
 5. 프로그램: 문구·값·파일·HTTP 상태 등 기계 확인 조건 판정
 6. Opus  : 남은 의미 조건 판정 (계획 대화와 분리, TC + 증거만 입력)
 7. F → 결함 후보 → 사람 확정/기각 (06/07)
```

기존 한도(TC 900초, 최대 12배치·배치당 8조작)는 유지하되 실측 후 다시 정한다.

## 4. 문서와 제품 지식

모델은 호출 사이에 기억하지 않는다. 하네스가 저장하고 필요한 부분만 넣는다.

- 사용자는 지금처럼 매뉴얼·기능리스트를 올린다.
- 제품 버전마다 한 번 Opus가 문서와 크롤링 화면으로 **기능별 지식 카드**를 만든다. 내용: 메뉴 경로, 화면 용어·버튼명, 상태값, 사전조건, 정상/오류 메시지, 출처(문서·페이지·화면 ID).
- 카드는 사람이 검토·수정할 수 있어야 한다. 카드 오류는 이후 모든 판정 오류로 이어진다.
- 실행 중 확인된 사실(실제 메뉴 경로, 실제 버튼명)은 출처와 함께 카드 후보로 쌓고 다음 실행부터 반영한다. 같은 실행 안에서 판정 근거로 바로 쓰지 않는다.
- 같은 기능의 TC들은 같은 카드를 쓰므로 프롬프트 캐싱을 적용한다. 시스템 프롬프트 → 카드 → TC 순으로 고정 내용을 앞에 둔다.

## 5. 판정 범위

**P/F는 TC 기반으로만 판정한다.** TC 밖의 이상은 P/F가 아니라 결함 후보로 분리한다.

| 구분 | TC 검증 (주력) | 부수·탐색 발견 (보조) |
| --- | --- | --- |
| 대상 | TC 기대 결과 | TC가 다루지 않는 이상 징후 |
| 결과 | P / F / 미판정 | 결함 후보 (P/F 아님) |
| 예 | 저장 후 "저장 완료" 표시 | 5xx 응답, JS 콘솔 오류, 깨진 링크, 문서와 다른 문구, 빈 화면 |
| 판단 | 프로그램 → Opus | 대부분 프로그램, 문서 불일치만 Opus |

TC 실행 중 관찰되는 5xx·콘솔 오류는 추가 비용 없이 부수 발견으로 남긴다. TC 없는 자유 탐색은 비용·오탐이 커서 TC 검증 안정화 이후에 검토한다.

## 6. 판정 규칙

1. 기계로 확인할 수 있는 조건은 기존 조건 검사로 판정한다.
2. 남은 의미 조건만 Opus가 판정한다. 계획을 세운 대화와 분리된 새 호출에서 TC·지식 카드·증거만 넣는다(자기 계획 정당화 편향 방지).
3. 증거가 부족하면 P를 주지 않는다. 기존 confidence 기준(기본 .9)과 F→P 오판 방지 규칙을 유지한다.
4. Haiku는 판정하지 않는다.
5. 자동 F는 결함 후보까지만이며 확정은 사람이 한다.
6. Jev(TypeSafe)는 초기에 Opus 판정과 병행 실행해 일치율을 본 뒤 유지 여부를 정한다.

## 7. 비용 추정

Anthropic 공시 단가(100만 토큰당, 2026-11 기준)와 가정에 의한 추정이며 실측값이 아니다.

| 모델 | 입력 / 출력 |
| --- | --- |
| Opus 5.5 | $4 / $20 |
| Haiku 5.5 | $0.10 / $0.50 |

가정: TC당 Opus 3회(입력 약 2만·출력·사고 약 5천 토큰씩), Haiku 10회(입력 약 1만·출력 약 1천 토큰씩).

- Opus: 약 $0.24 + $0.30 = 약 $0.54
- Haiku: 약 $0.01 + $0.005 = 약 $0.015
- TC 1건 약 $0.55, 671건 약 $370. 캐싱 적용 시 입력 비용이 줄어든다.

실측 단계에서 `usage` 토큰을 TC별로 기록해 이 추정을 대체한다.

## 8. 확인이 필요한 사항

- **데이터 반출:** 제품 화면 텍스트·문서·스크린샷이 외부 API로 전송된다. Jev가 이미 외부 API지만 Claude 전송은 회사 정책으로 별도 확인한다.
- **비밀번호:** 지금처럼 모델 입력에서 제외한다.
- **로컬 경로 유지:** 정책상 외부 전송이 막히는 제품을 위해 Ollama 경로를 환경변수 선택으로 남긴다.

## 9. 단계

| 단계 | 내용 | 완료 기준 |
| --- | --- | --- |
| 1 | 계획 제공자를 환경변수로 선택(`ollama`/`claude`). `plan_with_qwen`, 실행 선택, 최초 진입 복구, 저장 계정 로그인 계획을 Opus 호출로 대체. 구조화 출력으로 기존 `Plan` 스키마 유지 | 기존 Python 회귀 통과, capabilities에 제공자·모델 표시 |
| 2 | 기존 시험 세트(합성 5건, NeoFlow 조회 2건)로 Qwen과 비교 | 소요 시간, 미판정 비율, F→P 오판 0건 확인 |
| 3 | Haiku 조작 루프와 Opus 재계획 분리 | 비용·시간 실측, 반복 조작 증가 없음 |
| 4 | 분리된 Opus 판정 호출, Jev 병행 비교 | 일치율·불일치 사례 기록 |
| 5 | 지식 카드 생성·저장·검토 화면 | 카드 사용 전후 미판정 비율 비교 |
| 6 | 스크린샷 입력, 부수 발견(5xx·콘솔 오류) 결함 후보화 | 결함 후보 오탐률 기록 |

각 단계 결과는 실측 범위만 기록하며 전체 TC 정확도로 확대하지 않는다.

## 10. 구현 현황

### 1단계 — 계획 제공자 선택 (2026-12-04, 코드 반영·실 API 미검증)

- `ai-service/execution_llm.py`: 계획 호출 공통 모듈. `EXECUTION_PLANNER_PROVIDER=ollama`(기본)는 기존 Ollama 요청 형태(모델·options·keep_alive·format)를 그대로 보낸다. `claude`는 Anthropic SDK(`anthropic==2.17.0`)로 호출한다. 두 제공자 사이 자동 전환은 없다.
- 대상 호출: TC 계획(`plan_with_qwen`), 실행 선택(`select_with_qwen`), 최초 진입 복구(`plan_initial_entry`), 저장 계정 로그인 계획(`plan_saved_login`). 함수 이름과 입력은 바꾸지 않았다.
- Claude 호출: 구조화 출력(`output_config.format`)으로 기존 JSON 스키마를 강제한다. 구조화 출력이 받지 않는 제약(`maxItems`, `maxLength`, `minimum` 등)은 보내기 전에 제거하고, 응답은 기존처럼 pydantic·허용값 검사로 다시 검증한다(예: 조작 2개 응답은 거절). effort는 `EXECUTION_CLAUDE_EFFORT`(기본 `medium`). 거절 시 서버측 대체 모델 재시도(`EXECUTION_CLAUDE_FALLBACKS=default`, `off`로 끔)를 사용한다.
- 실패는 닫힌 쪽으로 처리한다: API 키 없음 `EXECUTION_PLANNER_NOT_CONFIGURED`, 거절 `EXECUTION_PLANNER_REFUSED`, 길이 초과 `EXECUTION_PLANNER_TRUNCATED`. 모두 미실행으로 남기며 P/F를 만들지 않는다.
- 기록: 계획 출처는 Ollama면 기존 `QWEN*`, Claude면 `CLAUDE*`(`CLAUDE_SAVED_LOGIN` 등). 05 화면의 실행 기록은 `Claude`로 표시한다. 토큰 사용량은 ai-service 로그(`claude planner model=… input=… output=…`)에 남긴다.
- capabilities: `planner`, `model`, `externalLlm`이 제공자를 따른다. Claude는 네트워크 확인 없이 API 키 설정 여부를 `plannerAvailable`로 보고한다.
- 설정: `docker-compose.yml`과 `.env.prod.example`에 `EXECUTION_PLANNER_PROVIDER`, `EXECUTION_CLAUDE_MODEL`(기본 `claude-opus-5-5`), `EXECUTION_CLAUDE_EFFORT`, `EXECUTION_CLAUDE_FALLBACKS`, `ANTHROPIC_API_KEY`를 추가했다. 기본값은 기존과 같은 Ollama다.
- 검사: `test_execution_llm.py` 8건(Claude 요청 형태·스키마 정리·스키마 위반 거절·거절/잘림/키 없음·대체 재시도 끔·선택 출처·capabilities, Ollama 요청 형태 유지). ai-service 전체 155건 통과(로컬 Python 3.13, Windows). 같은 PC에서 반복 실행 시 이벤트 루프 생성 단계의 `WinError 10014`가 무작위 테스트에 간헐적으로 발생했으며 코드 실패는 아니다. 컨테이너 기준 회귀(`scripts/run-all-tests.mjs`)는 Docker 미실행으로 수행하지 못했다.
- 사용: `.env`에 `EXECUTION_PLANNER_PROVIDER=claude`와 `ANTHROPIC_API_KEY`를 넣고 ai-service 이미지를 재빌드한다(의존성 추가). 데이터 반출 정책 확인(8절) 전에는 운영에서 켜지 않는다.

### 2단계 — 합성 사이트 비교 (2026-12-05)

조건과 범위:

- 이 PC의 `.env`는 운영 compose 구성이다. 운영 컨테이너·이미지는 바꾸지 않았다. 브랜치 코드로 별도 이미지 `autotest-ai-service:claude-eval`을 만들고, 기존 crawler 이미지의 합성 사이트(`tc-execution-fixture.js`)와 함께 격리 네트워크에서 실행한 뒤 컨테이너·네트워크를 지웠다.
- 계획 `claude-opus-5-5`(effort `medium`), 판정 Jev 실 API, 실제 Playwright 브라우저. 합성 데이터만 사용했다.
- 평가 이미지 안 ai-service 테스트 155건 통과.
- 실 API 단독 호출(합성 데이터): 최초 진입 복구 7.6초(첫 스키마 컴파일 포함), 저장 계정 로그인 2.2초, TC 계획 3.3초. 세 응답 모두 기대한 선택.
- 결과 원본: `output/test-execution/claude-synthetic-2026-12-05.json`. 재실행: `ai-service/verify_execution_claude.py`(crawler fixture가 `crawler-service:8017`로 떠 있어야 함).

| 합성 TC | 기대 | Claude 결과 | Claude 호출 | 시간 | 비교: dev5 Qwen 기록(2026-10-22, 당시 코드) |
| --- | --- | --- | --- | --- | --- |
| 정상 저장 | P | 미판정 (Jev P .93) | 2 | 12.66초 | P .95, 12.22초 |
| 오류 저장 | F | **F .99** | 2 | 8.71초 | F .99, 14.48초 |
| 정상 상세 조회 | P | 미판정 (Jev P .93) | 2 | 9.60초 | 미판정 .59, 13.25초 |
| 오류 상세 조회 | F | 미판정 (Jev F .97) | 2 | 7.97초 | 미판정 .88, 12.94초 |
| 시험 파일 미제공 | 미판정 | **NEEDS_CONTEXT (모델이 직접 판단)** | 1 | 4.72초 | NEEDS_CONTEXT (실행기가 파일 선택 차단), 11.56초 |

관찰:

- 계획은 5건 모두 적절했다. 대상 버튼 한 번 클릭 → 결과 관찰 → FINISH, 반복 클릭 없음. 결함 화면에서도 성공을 얻으려 재시도하지 않았다.
- 파일 미제공 TC는 Claude가 조작 전에 "전송할 시험 파일" 누락을 NEEDS_INPUT으로 판단했다. Qwen 기록은 파일 선택을 시도하다 실행기가 막은 결과였다.
- 남은 미판정 3건은 계획이 아니라 판정 단계에서 생겼다. Jev의 TC 판정은 기대와 같았지만(P .93, P .93, F .97) "필수 절차·조건 수행(coverage)" 답의 신뢰도가 .80/.82/.26으로 기준 .9 미만이어서 기존 코드 gate가 확정을 막았다. gate와 기준은 바꾸지 않았다. 오판(F→P)은 0건.
- Qwen 기록은 당시 코드(coverage gate 이전 포함)와 모델(dev5 `qwen3:4b`/`8b`)로 측정한 값이라 같은 조건 비교가 아니다. 현재 코드의 Qwen 재측정은 운영 Ollama를 건드려야 해서 하지 않았다.
- 조건 값 제한: TC 계획 스키마가 `expected`를 기대 결과의 단어 조합으로 제한해 Claude가 `상태: 승인이`처럼 조사가 붙은 값을 골랐다. 코드가 조건을 SEMANTIC으로 다시 만들어 판정에는 영향이 없었다.
- 토큰: TC 계획 1회 입력 약 6.0~6.6천, 출력 약 100~215 토큰. TC 1건(호출 2회) 약 1.25만 입력·0.3천 출력, Opus 5.5 단가로 약 $0.056. 7절 추정($0.55)보다 낮은 이유는 문서 구간이 없고 화면이 작기 때문이며, 실제 제품 화면에서는 늘어난다.

미수행:

- NeoFlow 실제 TC 비교: 실제 계정 비밀번호 입력과 회사 제품 화면의 외부 전송이 필요해 수행하지 않았다(8절 정책 확인 후 사용자가 직접 실행).
- 운영 이미지 재빌드·적용: 하지 않았다.

다음 우선순위: 판정 단계. 미판정의 직접 원인이 Jev coverage 신뢰도이므로 4단계(계획과 분리된 Opus 판정, Jev 병행 비교)를 3단계(Haiku 조작 분리)보다 먼저 검토한다.

### 4단계 — Claude 판정과 Jev 병행 비교 (2026-12-05)

구현:

- `ai-service/execution_judge.py`: 판정 질문(case/scope/coverage/condition)을 한 곳에 모아 Jev와 Claude가 같은 질문·선택지에 답한다. `test_execution.py`의 기존 판정 결과 형식과 코드 gate(`execution_evidence.gate`, 기준 .9)는 그대로 쓴다.
- Claude 판정은 계획 대화와 분리된 새 호출이다. 입력은 TC(`compact_case`)·기록된 증거(스크린샷 제외)·질문뿐이며 계획 내용은 넣지 않는다. 기본 `claude-opus-5-5`, effort `high`.
- 근거 인용 검사: 긍정 답(P·F·N_A·YES·NO·COMPLETE·PASS·FAIL·NA)은 실제 증거 id를 하나 이상 인용해야 한다. 인용이 없거나 없는 id를 인용하면, 선택지 밖 답이거나 신뢰도가 0~1 밖이면 코드가 불확실 답(INSUFFICIENT·UNKNOWN·PARTIAL)·신뢰도 0으로 낮춘다(`downgradeReason` 기록).
- 선택: `EXECUTION_JUDGE_PROVIDER=jev`(기본) | `claude`. `EXECUTION_JUDGE_SHADOW`에 다른 쪽을 넣으면 같은 증거로 함께 판정하고 결과는 바꾸지 않은 채 항목의 `shadowJudgment`에 남긴다. 비교 판정의 실패·거절은 `shadowJudgment.error`로만 남는다.
- 기록: 판정 항목에 `judgedBy`(`JEV`/`CLAUDE`), 조건의 `evaluatedBy`도 판정자를 따른다. 화면의 신뢰도 표시 설명도 판정자 이름을 쓴다. capabilities에 `judge`, `judgeShadow`가 추가됐다.
- 실패는 닫힌 쪽: `EXECUTION_JUDGE_NOT_CONFIGURED`·`_REFUSED`·`_TRUNCATED`. 판정 대기 한도는 Jev 15초(기존), Claude 180초(`EXECUTION_JUDGE_TIMEOUT_SECONDS`).
- 검사: `test_execution_judge.py` 7건(인용·선택지·신뢰도 검증, 요청 형태, 키 없음·거절, 판정자 선택, 비교 판정이 결과를 바꾸지 않음·실패 무시). 컨테이너(Linux)에서 ai-service 162건 통과.

합성 비교(2단계와 같은 격리 방식, 계획 Claude Opus 5.5, 결정 판정 Jev, 비교 판정 Claude Opus 5.5 high, 5건 × 2회):

| 합성 TC | 기대 | Jev 결과 (case · coverage 신뢰도) | Claude 판정 결과 (case · coverage 신뢰도) |
| --- | --- | --- | --- |
| 정상 저장 | P | 미판정 ×2 (P .91/.92 · COMPLETE .79/.77) | **P ×2** (P .93 · COMPLETE .90) |
| 오류 저장 | F | **F ×2** (F .97) | 미판정 ×2 (F .88) |
| 정상 상세 조회 | P | 미판정 ×2 (P .89 · .80/.82) | **P ×2** (P .93 · COMPLETE .90) |
| 오류 상세 조회 | F | 미판정 ×2 (F .97/.99, scope .76/.61) | 미판정 ×2 (F .88) |
| 시험 파일 미제공 | 미판정 | NEEDS_CONTEXT ×2 (판정 전 중지) | 같음 |

- 확정 판정이 맞은 건수: Jev 4/10, Claude 6/10. F→P 오판은 둘 다 0건.
- 판정이 실행된 8건에서 **두 판정 모두 선택(P/F)은 8건 전부 기대와 같았다.** 차이는 신뢰도 숫자가 기준 .9를 넘었는지뿐이다. Jev는 coverage 신뢰도가 낮아 P를 막았고, Claude는 F의 case 신뢰도를 .88로 답해 F를 막았다.
- Claude는 모든 긍정 답에 실제 증거 id(클릭 기록·클릭 후 화면)를 인용했고 낮춰진 답은 없었다. 이유 문장도 결정적 관찰(예: "'저장 완료' 대신 '저장 실패: 서버 오류'")을 짚었다.
- Claude 신뢰도는 회차가 바뀌어도 P .93, F .88로 거의 고정이었다. 자기 보고 신뢰도는 보정된 확률이 아니므로 .9 기준과의 관계를 이 결과로 해석하지 않는다. 기준을 낮춰 통과시키지 않았다.
- 합성 화면 5종은 판정이 쉬운 사례라 판정자 간 정확도 차이를 가리지 못한다. 실제 제품 화면·애매한 기대 결과에서 다시 비교해야 한다.
- 비용·시간: Claude 판정 1회 입력 약 4.6천·출력 약 370 토큰(약 $0.026). Jev와 동시에 실행되어 TC 1건 시간은 12~19초.
- 결과 원본: `output/test-execution/claude-judge-shadow-2026-12-05.json`. 이 파일의 `claudeJudge.reason` 문구가 "Jev 증거 평가"로 적힌 것은 평가 스크립트의 판정자 이름 표시 오류이며 이후 수정했다(선택·신뢰도 값은 Claude 응답).
- 재실행: `ai-service/verify_execution_claude.py --claude-judge`(`EVAL_REPEAT`로 반복).

판정 정책 결정(2026-12-05, 사용자): 확정 조건은 **결정 판정자 하나의 신뢰도 .9 기준만** 쓴다. 두 판정자의 일치나 근거 인용을 확정 조건으로 추가하지 않는다. 비교 판정(`shadowJudgment`)은 기록·검토용이며 결과를 바꾸지 않는다. 같은 실수를 두 판정자가 함께 하는 경우의 오판 위험을 피하기 위한 선택이며, 그 대가로 위 합성 결과처럼 맞는 답의 일부가 미판정으로 남는 것을 받아들인다.

### manual-defect-claude 병합과 3단계 일부 (2026-12-11, 코드 반영·실 API 미검증)

병합: 원격 `manual-defect-claude`(매뉴얼 결함 검토, 05 시험 계획 `tc_plan.py`, 선행 TC 실패 시 `BLOCKED`, 로그인 인증)를 이 작업에 합쳤다. 충돌은 `test_execution.py`(원격의 `executionPlan.testPlan` 지시문·`EXECUTION_SESSION_EXPIRED` 수용, `compact_case`는 `execution_judge` 쪽 유지)와 `TestExecutionPanel.tsx`(BLOCKED 필터와 Claude 계획 표시 함께 유지)에서 해결했다. `ANTHROPIC_API_KEY`는 두 서비스가 같은 키를 쓴다(ai-service도 `CLAUDE_API_KEY`를 같은 값으로 받음).

원격 브랜치는 05 시험 계획(Opus, 기능 단위, 수집 화면·스크린샷 사용)을 이미 만들고 그 절차(`steps`·`check`)를 실행기에 넘긴다. 이 문서의 "Opus가 TC별 계획, 하위 모델이 조작"의 계획 절반이 이것으로 채워졌으므로, 실행 쪽은 그 절차를 따르는 조작 모델만 나누면 된다.

개선:

- **단계 조작 모델(3단계 일부, 선택):** `EXECUTION_CLAUDE_STEP_MODEL`(예: `claude-haiku-5-5`, 비우면 꺼짐)을 넣으면, 준비된 시험 계획 절차가 있고 직전 계획이 거절되지 않은 라운드는 이 모델이 계획한다(`EXECUTION_CLAUDE_STEP_EFFORT`, 기본 `medium`). 계획 절차가 없거나, 직전 계획이 거절됐거나, 단계 모델이 `NEEDS_INPUT`·잘못된 답을 내면 주 모델(`EXECUTION_CLAUDE_MODEL`)이 다시 계획한다. 단계 모델은 혼자 TC를 멈추지 못한다. 계획 기록에 실제 모델(`plans[].model`)이 남는다.
- **Haiku 대체 모델 오류 수정:** Haiku 5.5는 서버측 대체 모델이 없어 `fallbacks`를 보내면 400이다. Haiku 모델이면 보내지 않는다(이전에는 `EXECUTION_CLAUDE_MODEL`을 Haiku로 바꾸면 모든 호출이 실패했다).
- **Claude 오류 구분:** SDK 오류를 `EXECUTION_CLAUDE_CREDIT_EXHAUSTED`·`_AUTH`·`_RATE_LIMIT`·`_UNAVAILABLE`·`_INPUT_TOO_LARGE`·`_BAD_REQUEST`로 바꿔 한국어 사유와 함께 남긴다(이전에는 모두 `EXECUTION_PROVIDER_OR_BROWSER_ERROR`). 공급자 응답 본문은 저장하지 않는다.
- **치명 오류 시 기능 내 중단:** 크레딧 부족·키 거부·키 미설정이면 같은 기능의 남은 TC는 호출 없이 같은 코드의 `ERROR`(이어서 실행 가능)로 남긴다. 요청 한도·일시 장애는 중단하지 않는다. 실행기(TMS 워커)는 다음 기능으로 계속 넘어가므로 기능마다 첫 호출 1회는 실패한다 — 실행 단위 중단은 후속 과제.
- **TC별 사용량·추정 비용:** 계획·선택·최초 진입·로그인·판정(비교 판정 포함) 호출의 토큰을 TC마다 `llmUsage`로 기록하고 가격표(Opus 5.5 $4/$20, Sonnet 5.5 $2/$10, Haiku 5.5 $0.10/$0.50, 캐시 읽기·쓰기 반영)로 추정 비용을 계산한다. 가격 미등록 모델이면 비용은 `null`. 실행 화면에 TC별 사용량과 실행 합계 추정 비용을 보인다.
- **화면 표기:** 계획·판정 모델 이름을 설정대로 표시(Jev/Qwen 고정 문구 제거), 비교 판정(`shadowJudgment`)을 실행 상세에 "결과에 반영 안 함"으로 표시. TMS 준비 상태가 판정자 이름·단계 모델·Claude 키 누락 안내를 낸다.
- 검사: `test_execution_claude_ops.py` 12건(단계/주 모델 선택·승격, Haiku 요청 형태, SDK 오류 코드, 치명 오류 중단과 비치명 계속, TC별 사용량·비용). ai-service 174건, manual-review-service 131건, 프론트 타입 검사, TMS `ExecutionReadinessServiceTest` 등 통과(Windows 로컬; Docker 엔진이 꺼져 있어 컨테이너 검사는 하지 않음).

남은 것:

- 단계 모델 실측: 합성 5건에서 Opus 단독 대비 시간·비용·반복 조작·미판정 비율 비교(Docker 필요).
- 실행 단위 중단: 치명 오류 코드가 나오면 TMS 워커가 남은 기능을 돌리지 않고 실행을 멈추게 한다.
- 두 서비스의 Claude 설정 통일: manual-review는 `LLM_USE_<용도>`/`llm_models.py`, 실행은 `EXECUTION_CLAUDE_*`. SDK 버전도 1.17/2.17로 다르다.
