"""Claude 모델 등급(Haiku · Sonnet · Opus)과 용도별 배정을 한 곳에 둔다.

- 등급(ClaudeModel 하위 클래스): 등급마다 다른 점만 덮어쓴다. 모델 ID, 거절 시 서버 측 대체 모델(fallbacks) 지원 여부.
- 용도(USES): 기능마다 어떤 등급을 쓸지 고른다. 새 기능은 여기에 한 줄 추가하고 claude_client 호출에 use= 를 넘긴다.
- 운영에서 바꾸기(코드 수정 없이):
    CLAUDE_USE_<용도>=haiku|sonnet|opus   예) CLAUDE_USE_CRAWL_REVIEW=sonnet
    CLAUDE_MODEL_<등급>=<모델 ID>         예) CLAUDE_MODEL_HAIKU=claude-haiku-5-5 (새 버전 시험용)
"""
import os

FALLBACK_BETA = 'server-side-fallback-2026-07-01'


class ClaudeModel:
    tier = ''
    default_id = ''
    # 안전 분류기가 거절하면 서버가 권장 모델로 다시 시도한다(beta). 지원하지 않는 등급은 False 로 덮어쓴다.
    server_fallback = True

    @property
    def id(self):
        return (os.getenv(f'CLAUDE_MODEL_{self.tier.upper()}') or '').strip() or self.default_id

    def call_options(self):
        """실시간 호출에만 붙는 옵션. 배치 요청에는 붙이지 않는다(배치 API가 fallbacks 를 거부)."""
        return {'betas': [FALLBACK_BETA], 'fallbacks': 'default'} if self.server_fallback else {}

    def __repr__(self):
        return f'{type(self).__name__}({self.id})'


class Haiku(ClaudeModel):
    """빠르고 싼 등급: 정해진 선택지 중 고르기, 짧은 분류."""
    tier = 'haiku'
    default_id = 'claude-haiku-5-5'
    server_fallback = False  # Haiku 5.5 는 서버 측 대체 모델이 없다(fallbacks 목록을 주면 400).


class Sonnet(ClaudeModel):
    """중간 등급: 판단이 조금 더 필요한 일."""
    tier = 'sonnet'
    default_id = 'claude-sonnet-5-5'


class Opus(ClaudeModel):
    """가장 정확한 등급: 긴 문서를 기준과 대조하는 일."""
    tier = 'opus'
    default_id = 'claude-opus-5-5'


TIERS = {model.tier: model for model in (Haiku(), Sonnet(), Opus())}

# 용도 → 기본 등급
USES = {
    'manual-review': 'opus',   # 06 매뉴얼·제품설명서 검토
    'crawl-review': 'haiku',   # 02 화면 수집 중 수집기가 판단 못 한 항목 검토
    'tc-plan': 'opus',         # 05 시험 계획: TC마다 실행·해당 없음·자료 필요·수동과 구체 절차
}


def for_use(use):
    """용도에 배정된 등급(모델 객체). 알 수 없는 용도·등급은 ValueError."""
    if use not in USES:
        raise ValueError(f'unknown Claude use: {use}')
    tier = (os.getenv('CLAUDE_USE_' + use.upper().replace('-', '_')) or USES[use]).strip().lower()
    if tier not in TIERS:
        raise ValueError(f'CLAUDE_USE_{use.upper().replace("-", "_")} must be one of {", ".join(TIERS)}')
    return TIERS[tier]
