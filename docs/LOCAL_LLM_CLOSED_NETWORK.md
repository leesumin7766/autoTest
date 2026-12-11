# 폐쇄망 로컬 LLM 설정 (2026-12-11)

목표: 외부 API 없이 사내 PC(CPU, RAM 32GB, GPU 없음)에서 01~08을 돌린다. 한국어 화면·문서가 대부분이다.

## 선택한 모델: `gemma4:26b-a4b-it-qat`

| 항목 | 값 |
|---|---|
| 크기 | 15~16GB (QAT 4bit) |
| 구조 | 26B 중 토큰마다 약 4B만 계산(MoE) → CPU에서도 4B급 속도 |
| 입력 | 텍스트 + 이미지(스크린샷) |
| 이 PC 측정 | 입력 읽기 초당 38.5토큰, 생성 초당 9.7토큰(다른 작업과 CPU 를 나누면 크게 떨어짐), 한국어 JSON 응답 양호. 첫 적재 776초(아래 "디스크" 참고), 이후 메모리에 24시간 유지 |
| 05 실행 한 라운드 | 계획 프롬프트 약 6,650토큰 → 읽기 약 3분 + 응답 1~2분 = 4~5분 |

비교해서 뺀 것:

- `qwen3.8:27b`, `muse-glimmer:30b`: 매 토큰 전부 계산(dense) → CPU에서 적재 실패 또는 매우 느림. GPU 서버가 생기면 다시 검토.
- `qwen4:35b-a3b`(36GB), `inkling-2-mini`(19~20GB): 32GB PC에 안 들어감. RAM 64GB면 qwen4 가 유력.
- `qwen3:8b`: 동작은 하지만 이미지 입력이 없고, 결제 TC를 자동 실행으로 판정하는 등 판단이 약했다.
- Ember-1(Fireworks): 비공개 클라우드 모델이라 폐쇄망 불가.

## 한 모델만 쓰는 이유

Ollama 는 `OLLAMA_MAX_LOADED_MODELS=1` 이라 다른 모델을 부르면 지금 모델을 내리고 디스크에서 새로 올린다. 이 PC에서 16GB 적재는 13분이다.
그래서 05 실행·05 시험 계획·06 오탈자 검사 모두 같은 모델을 쓰고, 문맥 길이도 하나로 맞춘다(`num_ctx` 값이 바뀌어도 Ollama 가 다시 올린다).

## 설정 한곳 정리

| 설정 | 값 | 위치 |
|---|---|---|
| Docker 메모리 | `memory=28GB`, `swap=8GB` | `%UserProfile%\.wslconfig` (적용: `wsl --shutdown` 후 Docker Desktop 재시작) |
| Ollama 적재 한도·유지 | `OLLAMA_LOAD_TIMEOUT=30m`, `OLLAMA_KEEP_ALIVE=24h`, `OLLAMA_CONTEXT_LENGTH=16384` | `docker-compose.yml` 의 `ollama` |
| 05 실행 모델 | `EXECUTION_LOCAL_MODEL` (비우면 gemma4:26b-a4b-it-qat, 예전 이름 `EXECUTION_QWEN_MODEL`) | ai-service |
| 05 시험 계획 등 | `LLM_USE_TC_PLAN=gemma4:26b-a4b-it-qat` (용도별 `LLM_USE_<용도>`, `local` 은 `LLM_MODEL_LOCAL`) | manual-review-service, `llm_models.py` |
| 06 오탈자 검사 | `MANUAL_REVIEW_QWEN_MODEL` (비우면 같은 gemma4 모델, 2026-12-11 기본값 변경) | manual-review-service |
| 05 실행 시간 한도 | `EXECUTION_ROUND_TIMEOUT_SECONDS`(기본 300) · `EXECUTION_CASE_TIMEOUT_SECONDS`(기본 900) → 로컬 900 · 3600, TMS `EXECUTION_FEATURE_TIMEOUT_MINUTES`(기본 18) → 240 | ai-service, test-management-service |
| 모든 로컬 호출 공통 | `LLM_OLLAMA_NUM_CTX=16384`, `LLM_OLLAMA_KEEP_ALIVE=24h` | ai-service, manual-review-service |

## 알려진 문제

- **CPU 속도.** 기본 한도(계획 호출 5분, TC 15분)로는 첫 계획 호출에서 `EXECUTION_MODEL_OR_CASE_TIMEOUT` 이 났다. 한도를 늘려야 돌고, TC 하나에 수십 분이 걸린다. 수백 개 TC 를 돌리려면 프롬프트를 줄이고(화면 텍스트·요소 목록), 정해진 절차는 LLM 없이 Playwright 로 실행해 호출 횟수를 줄여야 한다. Gemma 는 일부 층이 슬라이딩 윈도 방식이라 Ollama 가 앞부분이 같은 프롬프트도 캐시하지 못하고 매번 처음부터 읽는다.
- **디스크 읽기 38MB/s.** NVMe SSD인데 Docker 가상 디스크(`%LOCALAPPDATA%\Docker\wsl\disk\docker_data.vhdx`) 읽기가 느리다. Windows Defender 실시간 검사가 원인일 가능성이 크다. 제외 목록에 넣는 것은 보안 설정이므로 관리자가 판단한다. 적재 한도를 30분으로 늘리고 모델을 24시간 유지해 우회했다.
- **아직 외부 서비스에 의존하는 단계**: 05 판정 Jev(TypeSafe API, `TYPESAFE_API_KEY`), 02 수집 검토(Claude Haiku), 06 매뉴얼 검토·08 회귀(Claude Opus). 폐쇄망으로 가려면 이것들을 로컬 모델로 옮겨야 한다(`LLM_USE_CRAWL_REVIEW`·`LLM_USE_MANUAL_REVIEW`·`LLM_USE_REGRESSION` 은 설정 한 줄, Jev 는 대체 판정기 필요).

## 실제 실행 확인 (2026-12-11, TOXFENCE TC-002-004 대시보드 조회)

1. 기본 한도: 로그인·화면 관찰까지 성공, Gemma 첫 계획 호출(약 6,650토큰)이 5분 한도에 걸려 `EXECUTION_MODEL_OR_CASE_TIMEOUT`.
2. 한도를 늘린 뒤 재실행: 브라우저 열기 단계에서 `LOGIN_FAILED`(저장된 시험 계정 자동 로그인 실패). 공유 링크·로그인 화면 접근은 정상(200)이라 계정 쪽 문제로 보고, 계정 잠금을 피하려 재시도를 멈췄다. 계정 확인 후 다시 실행해야 한다.

## 폐쇄망으로 옮길 때

인터넷이 되는 곳에서 `ollama pull gemma4:26b-a4b-it-qat` 한 뒤 Ollama 모델 볼륨(`/root/.ollama/models`)을 그대로 복사한다. 운영 compose 의 `ollama-init` 은 `OLLAMA_MODELS` 에 있는 모델이 없을 때만 받는다(기본값을 gemma4 로 바꿨다).
