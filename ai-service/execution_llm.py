"""Planner model provider for TC execution: local Ollama (default) or Claude.

Every planner call site asks for one JSON object constrained by a JSON schema and validates it
again in code. Payload strings stay untrusted data; credentials are never part of a payload.
The Claude judge (execution_judge) reuses the Claude request helpers here.

Two Claude planner tiers (optional): EXECUTION_CLAUDE_MODEL is the lead model. When
EXECUTION_CLAUDE_STEP_MODEL is set, routine rounds that follow a prepared test plan use that
cheaper model and the caller escalates to the lead model (see test_execution.plan_with_qwen).

SDK errors become EXECUTION_CLAUDE_* codes so a TC shows why it stopped (credit, key, rate limit)
instead of a generic provider error. Every call is recorded in the current usage scope.
"""
import contextvars
import copy
import json
import logging
import os
import httpx

log = logging.getLogger(__name__)

CLAUDE_DEFAULT_MODEL = 'claude-opus-5-5'
# 폐쇄망 기본 로컬 모델. Gemma 4 26B-A4B 는 한 번에 약 4B 만 계산(MoE)해 32GB CPU PC 에서도 돈다. qwen3.8:27b(dense)는 CPU 에서 올라오지 못했다.
OLLAMA_DEFAULT_MODEL = 'gemma4:26b-a4b-it-qat'
# Claude structured outputs do not accept these JSON-schema constraints; the call sites
# validate them again with pydantic after the response.
_UNSUPPORTED = {'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'multipleOf',
                'minLength', 'maxLength', 'pattern', 'minItems', 'maxItems', 'default'}
_client = None
_sync_client = None
# USD per 1M tokens: (input, output, cache read). Cache writes are billed at 1.25x input.
PRICES = {'claude-opus-5-5': (4.0, 20.0, 0.20), 'claude-sonnet-5-5': (2.0, 10.0, 0.10), 'claude-haiku-5-5': (0.10, 0.50, 0.01)}
# Errors that fail every following call the same way until a person fixes the account or settings.
FATAL_CODES = {'EXECUTION_CLAUDE_CREDIT_EXHAUSTED', 'EXECUTION_CLAUDE_AUTH',
               'EXECUTION_PLANNER_NOT_CONFIGURED', 'EXECUTION_JUDGE_NOT_CONFIGURED'}
_usage = contextvars.ContextVar('execution_llm_usage', default=None)


def provider():
    value = os.getenv('EXECUTION_PLANNER_PROVIDER', 'ollama').strip().lower()
    return value if value in ('ollama', 'claude') else 'ollama'


def model():
    if provider() == 'claude':
        return os.getenv('EXECUTION_CLAUDE_MODEL', CLAUDE_DEFAULT_MODEL)
    # EXECUTION_LOCAL_MODEL 이 새 이름. 예전 이름 EXECUTION_QWEN_MODEL 도 받는다.
    return (os.getenv('EXECUTION_LOCAL_MODEL') or os.getenv('EXECUTION_QWEN_MODEL') or OLLAMA_DEFAULT_MODEL).strip()


def step_model():
    """Cheaper Claude model for routine planner rounds; '' keeps every round on the lead model."""
    if provider() != 'claude':
        return ''
    value = os.getenv('EXECUTION_CLAUDE_STEP_MODEL', '').strip()
    return '' if value == model() else value


def label(suffix=''):
    """Plan origin shown in traces: QWEN* for Ollama, CLAUDE* for Claude."""
    return ('CLAUDE' if provider() == 'claude' else 'QWEN') + suffix


def claude_configured():
    return bool(os.getenv('ANTHROPIC_API_KEY') or os.getenv('ANTHROPIC_AUTH_TOKEN'))


def claude_schema(schema):
    def clean(node):
        if isinstance(node, dict):
            out = {key: clean(value) for key, value in node.items() if key not in _UNSUPPORTED}
            if out.get('type') == 'object' or 'properties' in out:
                out['additionalProperties'] = False
            return out
        if isinstance(node, list):
            return [clean(value) for value in node]
        return node
    return clean(copy.deepcopy(schema))


def set_claude_client(client, sync_client=None):
    """Test hook: inject fake AsyncAnthropic / Anthropic compatible clients."""
    global _client, _sync_client
    _client, _sync_client = client, sync_client


def _claude():
    global _client
    if _client is None:
        import anthropic  # Imported lazily so Ollama-only deployments need no Claude SDK.
        _client = anthropic.AsyncAnthropic(max_retries=2)
    return _client


def _claude_sync():
    global _sync_client
    if _sync_client is None:
        import anthropic
        _sync_client = anthropic.Anthropic(max_retries=2)
    return _sync_client


async def structured_json(system, user, schema, *, timeout, ollama_options, keep_alive=None, model_name=None, effort=None, purpose='planner'):
    """Return the model's JSON text for one system/user exchange constrained by schema.

    model_name/effort override the lead Claude model (used for the step tier); Ollama ignores them."""
    if provider() == 'claude':
        if not claude_configured() and _client is None:
            raise RuntimeError('EXECUTION_PLANNER_NOT_CONFIGURED')
        request, extra = _claude_request(system, user, schema, timeout, model_name or model(),
                                         effort or os.getenv('EXECUTION_CLAUDE_EFFORT', 'medium'))
        client = _claude()
        try:
            response = await (client.beta.messages.create(**request, **extra) if extra else client.messages.create(**request))
        except Exception as error:
            _raise_claude(error)
        return _claude_text(response, purpose)
    # One context length and keep-alive for every local call: Ollama reloads the model when num_ctx changes, and a CPU
    # PC needs minutes to load a 16GB model. LLM_OLLAMA_NUM_CTX / LLM_OLLAMA_KEEP_ALIVE override the per-call values.
    if os.getenv('LLM_OLLAMA_NUM_CTX'):
        ollama_options = {**ollama_options, 'num_ctx': int(os.environ['LLM_OLLAMA_NUM_CTX'])}
    keep_alive = os.getenv('LLM_OLLAMA_KEEP_ALIVE') or keep_alive
    body = {'model': model(), 'stream': False, 'think': False, 'format': schema, 'options': ollama_options,
            'messages': [{'role': 'system', 'content': system}, {'role': 'user', 'content': user}]}
    if keep_alive:
        body['keep_alive'] = keep_alive
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=5)) as client:
        response = await client.post(os.getenv('OLLAMA_BASE_URL', 'http://ollama:11434').rstrip('/') + '/api/chat', json=body)
        response.raise_for_status()
        value = response.json()
        _record(purpose, model(), 'ollama', value.get('prompt_eval_count') or 0, value.get('eval_count') or 0)
        return value['message']['content']


def claude_json_sync(system, user, schema, *, timeout, model_name, effort, purpose):
    """Blocking Claude call for code that already runs in a worker thread (the judge)."""
    if not claude_configured() and _sync_client is None:
        raise RuntimeError('EXECUTION_JUDGE_NOT_CONFIGURED')
    request, extra = _claude_request(system, user, schema, timeout, model_name, effort)
    client = _claude_sync()
    try:
        response = client.beta.messages.create(**request, **extra) if extra else client.messages.create(**request)
    except Exception as error:
        _raise_claude(error)
    return _claude_text(response, purpose)


def claude_error_code(error):
    """EXECUTION_CLAUDE_* code for an Anthropic SDK error, or None for anything else.

    Only the error's wording is checked for the credit case; it is never logged or stored."""
    if not type(error).__module__.startswith('anthropic'):
        return None
    import anthropic
    if isinstance(error, (anthropic.AuthenticationError, anthropic.PermissionDeniedError)):
        return 'EXECUTION_CLAUDE_AUTH'
    if isinstance(error, anthropic.RateLimitError):
        return 'EXECUTION_CLAUDE_RATE_LIMIT'
    if isinstance(error, anthropic.BadRequestError):
        text = str(error).lower()
        if 'credit balance' in text:
            return 'EXECUTION_CLAUDE_CREDIT_EXHAUSTED'
        if 'prompt is too long' in text:
            return 'EXECUTION_CLAUDE_INPUT_TOO_LARGE'
        return 'EXECUTION_CLAUDE_BAD_REQUEST'
    if isinstance(error, anthropic.APIConnectionError):
        return 'EXECUTION_CLAUDE_UNAVAILABLE'
    if isinstance(error, anthropic.APIStatusError):
        return 'EXECUTION_CLAUDE_UNAVAILABLE' if (getattr(error, 'status_code', 0) or 0) >= 500 else 'EXECUTION_CLAUDE_BAD_REQUEST'
    return None


def _raise_claude(error):
    code = claude_error_code(error)
    if code:
        raise RuntimeError(code) from None
    raise error


def _claude_request(system, user, schema, timeout, model_name, effort):
    request = {
        'model': model_name,
        'max_tokens': int(os.getenv('EXECUTION_CLAUDE_MAX_TOKENS', '16000')),
        'system': system,
        'messages': [{'role': 'user', 'content': user}],
        'output_config': {'effort': effort, 'format': {'type': 'json_schema', 'schema': claude_schema(schema)}},
        'timeout': timeout,
    }
    if os.getenv('EXECUTION_CLAUDE_FALLBACKS', 'default').strip().lower() in ('', 'off', 'none', 'false'):
        return request, {}
    if 'haiku' in model_name.lower():
        # Haiku has no server-side fallback model; sending the parameter is a 400.
        return request, {}
    # Server-side refusal fallback: on a policy decline the API re-runs on a fallback model.
    return request, {'betas': ['server-side-fallback-2026-07-01'], 'fallbacks': 'default'}


def _claude_text(response, purpose):
    usage = getattr(response, 'usage', None)
    log.info('claude %s model=%s stop=%s input=%s output=%s cache_read=%s', purpose, getattr(response, 'model', None),
             response.stop_reason, getattr(usage, 'input_tokens', None), getattr(usage, 'output_tokens', None),
             getattr(usage, 'cache_read_input_tokens', None))
    _record(purpose, getattr(response, 'model', None) or '', 'claude', getattr(usage, 'input_tokens', 0) or 0,
            getattr(usage, 'output_tokens', 0) or 0, getattr(usage, 'cache_read_input_tokens', 0) or 0,
            getattr(usage, 'cache_creation_input_tokens', 0) or 0)
    prefix = 'EXECUTION_JUDGE' if purpose == 'judge' else 'EXECUTION_PLANNER'
    if response.stop_reason == 'refusal':
        raise RuntimeError(prefix + '_REFUSED')
    if response.stop_reason == 'max_tokens':
        raise RuntimeError(prefix + '_TRUNCATED')
    text = ''.join(block.text for block in response.content if getattr(block, 'type', None) == 'text')
    json.loads(text)  # Structured output guarantees JSON; fail closed if it is not.
    return text


def start_usage():
    """Open a usage scope for the current task (one TC). Calls in worker threads started with
    asyncio.to_thread copy this context and append to the same list."""
    calls = []
    _usage.set(calls)
    return calls


def last_call(purpose):
    calls = _usage.get() or []
    return next((call for call in reversed(calls) if call['purpose'] == purpose), None)


def _record(purpose, model_name, provider_name, input_tokens, output_tokens, cache_read=0, cache_write=0):
    calls = _usage.get()
    if calls is None:
        return
    calls.append({'purpose': purpose, 'provider': provider_name, 'model': str(model_name), 'input': int(input_tokens),
                  'output': int(output_tokens), 'cacheRead': int(cache_read), 'cacheWrite': int(cache_write)})


def _cost(call):
    if call['provider'] != 'claude':
        return 0.0
    price = next((value for key, value in PRICES.items() if call['model'].startswith(key)), None)
    if price is None:
        return None
    inp, out, read = price
    return (call['input'] * inp + call['cacheWrite'] * inp * 1.25 + call['cacheRead'] * read + call['output'] * out) / 1_000_000


def usage_summary(calls):
    """Tokens per purpose/model and an estimated USD cost (None when a model has no listed price)."""
    if not calls:
        return None
    by = {}
    for call in calls:
        key = f"{call['purpose']}:{call['model']}"
        row = by.setdefault(key, {'purpose': call['purpose'], 'model': call['model'], 'calls': 0, 'input': 0, 'output': 0, 'cacheRead': 0, 'cacheWrite': 0})
        row['calls'] += 1
        for field in ('input', 'output', 'cacheRead', 'cacheWrite'):
            row[field] += call[field]
    costs = [_cost(call) for call in calls]
    return {'calls': len(calls), 'inputTokens': sum(c['input'] + c['cacheRead'] + c['cacheWrite'] for c in calls),
            'outputTokens': sum(c['output'] for c in calls),
            'estimatedCostUsd': None if any(cost is None for cost in costs) else round(sum(costs), 4),
            'byModel': list(by.values())}
