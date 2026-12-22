"""LLM 모델과 용도별 배정을 한 곳에 둔다. 제공자(Anthropic API · 로컬 Ollama)를 바꿔 끼울 수 있다.

- 모델(LlmModel 하위 클래스): 모델마다 다른 점만 덮어쓴다.
    AnthropicModel(Haiku · Sonnet · Opus): Anthropic API. 모델 ID, 서버 측 대체 모델(fallbacks) 지원 여부.
    LocalModel(Gemma · Qwen): 컨테이너 Ollama 의 로컬 모델(폐쇄망). 비용이 들지 않고 외부로 나가지 않는다. 배치는 서비스 안에서 순서대로 처리한다.
  호출은 model.structured_call(...) 하나로 같고, 제공자별 구현은 llm_providers.py 에 있다.
- 용도(USES): 기능마다 어떤 모델을 쓸지 고른다. 새 기능은 여기에 한 줄 추가하고 claude_client.structured_call 에 use= 를 넘긴다.
- 운영에서 바꾸기(코드 수정 없이, 다시 시작하면 반영):
    LLM_USE_<용도>=haiku|sonnet|opus|<로컬 모델 버전>|local|qwen   예) LLM_USE_TC_PLAN=gemma4:26b-a4b-it-qat
        로컬 모델은 Ollama 이름(버전)까지 구분한다. 'local' 은 LLM_MODEL_LOCAL(비우면 LOCAL_DEFAULT),
        'qwen' 은 LLM_MODEL_QWEN(비우면 qwen3.8:27b). (예전 이름 CLAUDE_USE_<용도> 도 받는다)
    LLM_MODEL_<등급>=<모델 ID>               예) LLM_MODEL_HAIKU=claude-haiku-5-5 (예전 이름 CLAUDE_MODEL_<등급> 도 받는다)
    LLM_OLLAMA_URL=<주소>                     비우면 OLLAMA_BASE_URL
"""
import os

FALLBACK_BETA = 'server-side-fallback-2026-07-01'


def _env(*names):
    for name in names:
        value = (os.getenv(name) or '').strip()
        if value:
            return value
    return ''


class LlmModel:
    tier = ''
    default_id = ''
    provider = ''
    vision = True        # 스크린샷 같은 이미지 입력을 받는가
    paid = True          # 호출마다 비용이 드는가(화면 안내용)

    @property
    def id(self):
        return _env(f'LLM_MODEL_{self.tier.upper()}', f'CLAUDE_MODEL_{self.tier.upper()}') or self.default_id

    def call_options(self):
        """제공자별 추가 호출 옵션."""
        return {}

    def structured_call(self, system_blocks, user_blocks, schema, effort, max_tokens):
        """{data, usage, model}. 실패는 claude_client 의 ClaudeError 하위 예외."""
        raise NotImplementedError

    def describe(self):
        return {'tier': self.tier, 'provider': self.provider, 'model': self.id, 'vision': self.vision, 'paid': self.paid}

    def __repr__(self):
        return f'{type(self).__name__}({self.id})'


class AnthropicModel(LlmModel):
    provider = 'anthropic'
    # 안전 분류기가 거절하면 서버가 권장 모델로 다시 시도한다(beta). 지원하지 않는 모델은 False 로 덮어쓴다.
    server_fallback = True

    def call_options(self):
        """실시간 호출에만 붙는 옵션. 배치 요청에는 붙이지 않는다(배치 API가 fallbacks 를 거부)."""
        return {'betas': [FALLBACK_BETA], 'fallbacks': 'default'} if self.server_fallback else {}

    def structured_call(self, system_blocks, user_blocks, schema, effort, max_tokens):
        import llm_providers
        return llm_providers.anthropic_call(self, system_blocks, user_blocks, schema, effort, max_tokens)


class Haiku(AnthropicModel):
    """빠르고 싼 등급: 정해진 선택지 중 고르기, 짧은 분류."""
    tier = 'haiku'
    default_id = 'claude-haiku-5-5'
    server_fallback = False  # Haiku 5.5 는 서버 측 대체 모델이 없다(fallbacks 목록을 주면 400).


class Sonnet(AnthropicModel):
    """중간 등급: 판단이 조금 더 필요한 일."""
    tier = 'sonnet'
    default_id = 'claude-sonnet-5-5'


class Opus(AnthropicModel):
    """가장 정확한 등급: 긴 문서를 기준과 대조하는 일."""
    tier = 'opus'
    default_id = 'claude-opus-5-5'


class OllamaModel(LlmModel):
    provider = 'ollama'
    paid = False

    @property
    def context_tokens(self):
        # 모든 로컬 호출이 같은 값을 써야 한다(값이 바뀌면 Ollama 가 모델을 다시 올린다). ai-service 와 같은 LLM_OLLAMA_NUM_CTX.
        return int(_env('LLM_OLLAMA_NUM_CTX') or 32768)

    @property
    def url(self):
        return (_env('LLM_OLLAMA_URL', 'OLLAMA_BASE_URL') or 'http://ollama:11434').rstrip('/')

    def structured_call(self, system_blocks, user_blocks, schema, effort, max_tokens):
        import llm_providers
        return llm_providers.ollama_call(self, system_blocks, user_blocks, schema, effort, max_tokens)


class LocalModel(OllamaModel):
    """컨테이너 Ollama 의 로컬 모델. 버전(Ollama 모델 이름)마다 하나씩 두고 그 이름으로 고른다."""

    def __init__(self, version, vision, note='', family=''):
        self.tier = version
        self.default_id = version
        self._vision = vision
        self.note = note
        self.family = family or version.split(':')[0].rstrip('0123456789.')

    @property
    def id(self):
        return self.tier

    @property
    def vision(self):
        # LLM_LOCAL_VISION(예전 이름 LLM_QWEN_VISION)=true|false 로 이미지 입력을 강제로 켜거나 끈다(비우면 버전 기본값).
        forced = _env('LLM_LOCAL_VISION', 'LLM_QWEN_VISION').lower()
        if forced in ('true', '1', 'yes'):
            return True
        if forced in ('false', '0', 'no'):
            return False
        return self._vision

    def describe(self):
        return {**super().describe(), 'family': self.family, 'version': self.tier, 'note': self.note}


Qwen = LocalModel  # 예전 이름

# 로컬 모델 버전: 컨테이너(autotest-ollama-1)에 받아 둔 것. 새 버전은 여기 한 줄 추가하거나 LLM_USE_<용도>=<버전> 으로 바로 쓴다.
LOCAL_VERSIONS = (
    LocalModel('gemma4:26b-a4b-it-qat', vision=True, family='gemma',
               note='Gemma 4 26B(활성 4B, MoE), 이미지 입력, 한국어 양호. 32GB CPU PC 기본 모델'),
    LocalModel('qwen3.8:27b', vision=True, family='qwen', note='27B 전부 계산(dense), 이미지 입력. CPU 에서는 매우 느리다'),
    LocalModel('qwen3:8b', vision=False, family='qwen', note='8B, 텍스트만. CPU 에서 초당 약 8토큰'),
    LocalModel('qwen3:4b', vision=False, family='qwen', note='4B, 텍스트만. 가장 빠르지만 판단이 약하다'),
)
QWEN_VERSIONS = tuple(model for model in LOCAL_VERSIONS if model.family == 'qwen')
QWEN_DEFAULT = 'qwen3.8:27b'
LOCAL_DEFAULT = 'gemma4:26b-a4b-it-qat'

TIERS = {model.tier: model for model in (Haiku(), Sonnet(), Opus(), *LOCAL_VERSIONS)}

# 용도 → 기본 모델
USES = {
    'manual-review': 'opus',   # 06 매뉴얼·제품설명서 검토
    'crawl-review': 'haiku',   # 02 화면 수집 중 수집기가 판단 못 한 항목 검토
    'tc-plan': 'opus',         # 05 시험 계획: TC마다 실행·해당 없음·자료 필요·수동과 구체 절차
    'regression': 'opus',      # 08 회귀: 결함리포트 분해, 문서 패치 후 결함 수정 여부·새 결함 후보
    'product-knowledge': LOCAL_DEFAULT,  # 01 자료 등록 직후: 등록 자료에서 시험별 제품 지식 정리(02·06 입력 앞에 붙음)
}


def _use_env(use):
    return use.upper().replace('-', '_')


def for_use(use):
    """용도에 배정된 모델 객체. 알 수 없는 용도·모델은 ValueError."""
    if use not in USES:
        raise ValueError(f'unknown LLM use: {use}')
    key = _use_env(use)
    name = _env(f'LLM_USE_{key}', f'CLAUDE_USE_{key}') or USES[use]
    model = resolve(name)
    if model is None:
        raise ValueError(f'LLM_USE_{key} must be one of {", ".join(TIERS)}, local, qwen or another Ollama model name:tag')
    return model


def resolve(name):
    """모델 이름 → 모델 객체. 'local' 은 LLM_MODEL_LOCAL, 'qwen' 은 LLM_MODEL_QWEN, 등록되지 않은 '이름:태그' 는 그 로컬 버전(텍스트만)."""
    name = (name or '').strip().lower()
    if name == 'local':
        name = _env('LLM_MODEL_LOCAL').lower() or LOCAL_DEFAULT
    if name == 'qwen':
        name = _env('LLM_MODEL_QWEN').lower() or QWEN_DEFAULT
    if name in TIERS:
        return TIERS[name]
    if ':' in name and not name.startswith('claude'):
        return LocalModel(name, vision=False, note='등록되지 않은 버전')
    return None


def assignments():
    """화면·상태 확인용: 용도마다 지금 쓰는 모델."""
    return {use: for_use(use).describe() for use in USES}
