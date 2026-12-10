"""Claude (Anthropic Messages API) helper for manual-review-service. Stage 3: foundation only.

- Mock mode (default) never touches the network and never imports the anthropic SDK.
- Real mode imports the SDK lazily on first use. Missing credentials fail at call time, not at startup.
- Logs contain error codes and usage numbers only. Never document text, prompts or responses.
- processor_version() in app.py does NOT include anything from here. Use claude_fingerprint() instead.
"""
import hashlib
import json
import logging
import os
import re
from pathlib import Path

import llm_models

CLAUDE_PROMPT_VERSION = 'claude-review-v1'
DEFAULT_MODEL = llm_models.Opus.default_id  # 06 의 기본 모델. 모델·용도 배정은 llm_models.py
DEFAULT_MAX_TOKENS = 16000
# Calls above this many output tokens use the streaming endpoint (long outputs can exceed the non-streaming limit).
STREAM_ABOVE_MAX_TOKENS = 16000
FALLBACK_BETA = llm_models.FALLBACK_BETA
CACHE_CONTROL = {'type': 'ephemeral', 'ttl': '1h'}
FORBIDDEN_PARAMS = frozenset({'thinking', 'temperature', 'top_p', 'top_k', 'fallbacks', 'betas'})
_CRITERIA_PATH = Path(__file__).with_name('defect-criteria.md')
_TITLE_VERSION = re.compile(r'\(defect-criteria\s+(v\d+)\)')
_CLIENT = None
_MOCK_BATCHES = {}
_ZERO_USAGE = {'input': 0, 'cacheRead': 0, 'cacheWrite': 0, 'output': 0}
log = logging.getLogger(__name__)


class ClaudeError(Exception):
    code = 'CLAUDE_ERROR'

    def __init__(self, message=None):
        super().__init__(message or self.code)
        self.code = type(self).code


class ClaudeNotConfigured(ClaudeError):
    code = 'CLAUDE_NOT_CONFIGURED'


class ClaudeAuthError(ClaudeError):
    code = 'CLAUDE_AUTH'


class ClaudeRateLimit(ClaudeError):
    code = 'CLAUDE_RATE_LIMIT'


class ClaudeUnavailable(ClaudeError):
    code = 'CLAUDE_UNAVAILABLE'


class ClaudeBadRequest(ClaudeError):
    code = 'CLAUDE_BAD_REQUEST'


class ClaudeCreditExhausted(ClaudeError):
    # The account ran out of API credit: every call fails until someone tops it up. Not a request problem.
    code = 'CLAUDE_CREDIT_EXHAUSTED'


class ClaudeBadOutput(ClaudeError):
    code = 'CLAUDE_BAD_OUTPUT'


class ClaudeRefused(ClaudeError):
    code = 'CLAUDE_REFUSED'

    def __init__(self, category=None):
        # The explanation text is deliberately not kept: it may echo document content.
        super().__init__(self.code)
        self.category = category


class ClaudeTruncated(ClaudeError):
    code = 'CLAUDE_TRUNCATED'


class ClaudeInputTooLarge(ClaudeError):
    # Deliberately not CLAUDE_-prefixed: callers map this to the documented INPUT_TOO_LARGE code.
    code = 'INPUT_TOO_LARGE'


def _field(obj, name, default=None):
    """SDK objects expose attributes; batch JSONL rows and test doubles may be dicts."""
    if obj is None:
        return default
    if isinstance(obj, dict):
        return obj.get(name, default)
    return getattr(obj, name, default)


def _mode_raw():
    return (os.getenv('MANUAL_REVIEW_CLAUDE_MODE') or 'mock').strip().lower()


def _mode():
    mode = _mode_raw()
    if mode not in ('mock', 'real'):
        raise ClaudeNotConfigured('MANUAL_REVIEW_CLAUDE_MODE must be mock or real')
    return mode


def _tier(use='manual-review'):
    try:
        return llm_models.for_use(use)
    except ValueError as error:
        raise ClaudeNotConfigured(str(error)) from None


def _model(use='manual-review'):
    return _tier(use).id


def current_mode(use='manual-review'):
    """'mock' or 'real' for Anthropic models (raw value for fingerprints), or the provider name ('ollama') for a local model,
    which always runs for real. Invalid values are reported by structured_call."""
    try:
        model = llm_models.for_use(use)
    except ValueError:
        return _mode_raw()
    return _mode_raw() if model.provider == 'anthropic' else model.provider


def current_model(use='manual-review'):
    return _model(use)


def defect_criteria():
    """Fixed review criteria (defect-criteria.md): text, SHA-256 of the file bytes, and version from the title."""
    raw = _CRITERIA_PATH.read_bytes()
    text = raw.decode('utf-8')
    title = next((line for line in text.splitlines() if line.strip()), '')
    match = _TITLE_VERSION.search(title)
    if not match:
        raise ValueError('defect-criteria.md title must contain "(defect-criteria vN)"')
    return {'version': match.group(1), 'sha256': hashlib.sha256(raw).hexdigest(), 'text': text}


def claude_fingerprint():
    """Input fingerprint for Claude-based review results. Changing model, mode, criteria or prompt version changes it."""
    payload = {
        'promptVersion': CLAUDE_PROMPT_VERSION,
        'criteriaSha256': defect_criteria()['sha256'],
        'model': _model(),
        'mode': _mode_raw(),
    }
    return hashlib.sha256(json.dumps(payload, sort_keys=True).encode('utf-8')).hexdigest()


def _check_schema(node, path='schema'):
    """Structured output requires additionalProperties false and a required list on every object."""
    if isinstance(node, dict):
        kind = node.get('type')
        if kind == 'object' or (isinstance(kind, list) and 'object' in kind):
            if node.get('additionalProperties') is not False:
                raise ValueError(f'{path}: object schema needs additionalProperties=False')
            if not isinstance(node.get('required'), list):
                raise ValueError(f'{path}: object schema needs a required list')
        for key, value in node.items():
            _check_schema(value, f'{path}.{key}')
    elif isinstance(node, list):
        for index, value in enumerate(node):
            _check_schema(value, f'{path}[{index}]')


def _check_schema_root(schema):
    if not isinstance(schema, dict) or schema.get('type') != 'object':
        raise ValueError('schema must be a JSON object schema')
    _check_schema(schema)


def _system(system_blocks):
    if not isinstance(system_blocks, (list, tuple)) or not system_blocks:
        raise ValueError('system_blocks must be a non-empty list of text')
    blocks = []
    last = len(system_blocks) - 1
    for index, text in enumerate(system_blocks):
        if not isinstance(text, str) or not text:
            raise ValueError('each system block must be non-empty text')
        block = {'type': 'text', 'text': text}
        if index == last:
            block['cache_control'] = dict(CACHE_CONTROL)
        blocks.append(block)
    return blocks


def _user_blocks(user_content):
    """Text, or a list of text/JPEG image blocks (screen review sends screenshots)."""
    if isinstance(user_content, str) and user_content:
        return user_content
    if not isinstance(user_content, list) or not user_content:
        raise ValueError('user_content must be non-empty text')
    for block in user_content:
        kind = block.get('type') if isinstance(block, dict) else None
        if kind == 'text' and isinstance(block.get('text'), str) and block['text']:
            continue
        source = block.get('source') if kind == 'image' else None
        if isinstance(source, dict) and source.get('type') == 'base64' and source.get('media_type') == 'image/jpeg' \
                and isinstance(source.get('data'), str) and source['data']:
            continue
        raise ValueError('user_content blocks must be text or base64 JPEG images')
    return user_content


def build_message_params(system_blocks, user_content, schema, effort='medium', max_tokens=DEFAULT_MAX_TOKENS, use='manual-review'):
    """Messages API params shared by sync calls and batch items. No thinking, sampling or fallback keys."""
    _check_schema_root(schema)
    user_content = _user_blocks(user_content)
    if not isinstance(max_tokens, int) or max_tokens <= 0:
        raise ValueError('max_tokens must be a positive integer')
    return message_params(_model(use), system_blocks, user_content, schema, effort, max_tokens)


def message_params(model_id, system_blocks, user_content, schema, effort, max_tokens):
    _check_schema_root(schema)
    user_content = _user_blocks(user_content)
    return {
        'model': model_id,
        'max_tokens': max_tokens,
        'system': _system(system_blocks),
        'messages': [{'role': 'user', 'content': user_content}],
        'output_config': {'format': {'type': 'json_schema', 'schema': schema}, 'effort': effort},
    }


def _usage(message):
    usage = _field(message, 'usage')
    return {
        'input': int(_field(usage, 'input_tokens', 0) or 0),
        'cacheRead': int(_field(usage, 'cache_read_input_tokens', 0) or 0),
        'cacheWrite': int(_field(usage, 'cache_creation_input_tokens', 0) or 0),
        'output': int(_field(usage, 'output_tokens', 0) or 0),
    }


def _parse_message(message, schema=None):
    """Return the parsed JSON object from a Message, or raise a typed ClaudeError.

    schema=None skips the required-field check (used only when the caller has no schema at hand).
    """
    stop = _field(message, 'stop_reason')
    if stop == 'refusal':
        details = _field(message, 'stop_details')
        raise ClaudeRefused(category=_field(details, 'category'))
    if stop == 'max_tokens':
        raise ClaudeTruncated()
    if stop != 'end_turn':
        raise ClaudeBadOutput(f'unexpected stop_reason: {stop}')
    text = next((_field(block, 'text') for block in (_field(message, 'content') or [])
                 if _field(block, 'type') == 'text'), None)
    if not isinstance(text, str):
        raise ClaudeBadOutput('no text block in response')
    try:
        data = json.loads(text)
    except ValueError:
        raise ClaudeBadOutput('text block is not valid JSON') from None
    if not isinstance(data, dict):
        raise ClaudeBadOutput('response JSON is not an object')
    if schema is not None and any(key not in data for key in schema.get('required', [])):
        raise ClaudeBadOutput('response misses required fields')
    return data


def _get_client():
    """Lazy SDK client. Only real mode reaches here."""
    global _CLIENT
    if _CLIENT is None:
        if not os.getenv('ANTHROPIC_API_KEY'):
            raise ClaudeNotConfigured('ANTHROPIC_API_KEY is not set')
        try:
            import anthropic
        except ImportError:
            raise ClaudeNotConfigured('anthropic SDK is not installed') from None
        _CLIENT = anthropic.Anthropic()
    return _CLIENT


def _translate(call):
    """Map SDK exceptions to ClaudeError codes. The SDK already retried (default 2) before this sees the error."""
    import anthropic
    try:
        return call()
    except anthropic.AuthenticationError:
        raise ClaudeAuthError() from None
    except anthropic.PermissionDeniedError:
        raise ClaudeAuthError() from None
    except anthropic.RateLimitError:
        raise ClaudeRateLimit() from None
    except anthropic.BadRequestError as error:
        # Only the message's wording is checked; it is never kept or logged.
        text = str(error).lower()
        if 'prompt is too long' in text:
            raise ClaudeInputTooLarge() from None
        if 'credit balance' in text:
            raise ClaudeCreditExhausted() from None
        raise ClaudeBadRequest() from None
    except anthropic.APIConnectionError:
        raise ClaudeUnavailable() from None
    except anthropic.APIStatusError as error:
        if (getattr(error, 'status_code', 0) or 0) >= 500:
            raise ClaudeUnavailable() from None
        raise ClaudeBadRequest() from None
    except anthropic.AnthropicError:
        # Non-HTTP SDK errors, e.g. batch results requested before the batch has ended.
        raise ClaudeBadRequest('SDK rejected the request before sending it') from None


def _mock_fill(schema):
    """Deterministic placeholder that satisfies the schema's required fields. Lists stay empty."""
    if 'const' in schema:
        return schema['const']
    if 'enum' in schema:
        return schema['enum'][0]
    for key in ('anyOf', 'oneOf'):
        if key in schema:
            return _mock_fill(schema[key][0])
    kind = schema.get('type')
    if isinstance(kind, list):
        kind = next((item for item in kind if item != 'null'), 'null')
    if kind == 'object':
        props = schema.get('properties', {})
        return {key: _mock_fill(props[key]) for key in schema.get('required', []) if key in props}
    if kind == 'array':
        return []
    if kind == 'string':
        return ''
    if kind in ('integer', 'number'):
        return 0
    if kind == 'boolean':
        return False
    return None


def _stream_message(client, params, options):
    # Streaming returns the same final Message object; the caller parses it like a non-streaming response.
    with client.beta.messages.stream(**params, **options) as stream:
        return stream.get_final_message()


def structured_call(system_blocks, user_content, schema, effort='medium', max_tokens=DEFAULT_MAX_TOKENS, use='manual-review'):
    """Synchronous structured call for a use (llm_models.USES). Returns {"data", "usage", "model"}; raises ClaudeError subclasses.

    The model assigned to the use decides the provider: Anthropic (Haiku/Sonnet/Opus) or the local Ollama model (Qwen).
    For Anthropic, max_tokens above STREAM_ABOVE_MAX_TOKENS uses the streaming endpoint.
    """
    _check_schema_root(schema)
    _system(system_blocks)
    user_content = _user_blocks(user_content)
    if not isinstance(max_tokens, int) or max_tokens <= 0:
        raise ValueError('max_tokens must be a positive integer')
    model = _tier(use)
    result = model.structured_call(system_blocks, user_content, schema, effort, max_tokens)
    log.info('llm call ok provider=%s model=%s usage=%s', model.provider, result['model'], result['usage'])
    return result


def _validate_batch(requests):
    if not isinstance(requests, (list, tuple)) or not requests:
        raise ValueError('requests must be a non-empty list of (custom_id, params)')
    seen = set()
    items = []
    for custom_id, params in requests:
        if not isinstance(custom_id, str) or not custom_id:
            raise ValueError('custom_id must be non-empty text')
        if custom_id in seen:
            raise ValueError('custom_id must be unique within a batch')
        seen.add(custom_id)
        if not isinstance(params, dict):
            raise ValueError('params must be a dict')
        forbidden = sorted(FORBIDDEN_PARAMS & set(params))
        if forbidden:
            raise ValueError(f'batch params must not contain: {", ".join(forbidden)}')
        items.append((custom_id, params))
    return items


def _local_model(model_id):
    model = llm_models.resolve(model_id)
    return model if model is not None and model.provider != 'anthropic' else None


def submit_batch(requests):
    """requests: [(custom_id, params)] where params come from build_message_params. Returns the batch id.
    A local model's batch is processed inside this service (llm_providers.submit_local_batch)."""
    items = _validate_batch(requests)
    local = _local_model(items[0][1].get('model'))
    if local is not None:
        import llm_providers
        return llm_providers.submit_local_batch(local, items)
    if _mode() == 'mock':
        digest = hashlib.sha256(json.dumps(items, sort_keys=True, default=str).encode('utf-8')).hexdigest()
        batch_id = f'msgbatch_mock_{digest[:24]}'
        _MOCK_BATCHES[batch_id] = items
        return batch_id
    client = _get_client()
    batch = _translate(lambda: client.messages.batches.create(
        requests=[{'custom_id': custom_id, 'params': params} for custom_id, params in items]))
    return _field(batch, 'id')


def batch_status(batch_id):
    """processing_status string, e.g. 'in_progress' or 'ended'."""
    return batch_progress(batch_id)['status']


def batch_progress(batch_id):
    """{'status': processing_status, 'counts': request counts} for a batch."""
    if str(batch_id).startswith('localbatch_'):
        import llm_providers
        return llm_providers.local_batch_progress(batch_id)
    if _mode() == 'mock':
        if batch_id not in _MOCK_BATCHES:
            raise ClaudeBadRequest('unknown mock batch')
        return {'status': 'ended', 'counts': {'processing': 0, 'succeeded': len(_MOCK_BATCHES[batch_id]),
                                              'errored': 0, 'canceled': 0, 'expired': 0}}
    client = _get_client()
    batch = _translate(lambda: client.messages.batches.retrieve(batch_id))
    counts = _field(batch, 'request_counts')
    return {'status': _field(batch, 'processing_status'),
            'counts': {key: int(_field(counts, key, 0) or 0)
                       for key in ('processing', 'succeeded', 'errored', 'canceled', 'expired')}}


_ERROR_CODES = {
    'authentication_error': ClaudeAuthError.code,
    'permission_error': ClaudeAuthError.code,
    'rate_limit_error': ClaudeRateLimit.code,
    'invalid_request_error': ClaudeBadRequest.code,
}


def _batch_item(custom_id, result, schema):
    kind = _field(result, 'type')
    if kind == 'succeeded':
        message = _field(result, 'message')
        try:
            data = _parse_message(message, schema)
        except ClaudeError as error:
            return {'custom_id': custom_id, 'status': 'errored', 'code': error.code}
        return {'custom_id': custom_id, 'status': 'succeeded', 'data': data,
                'usage': _usage(message), 'model': _field(message, 'model')}
    if kind == 'errored':
        error_type = _field(_field(result, 'error'), 'type')
        code = _ERROR_CODES.get(error_type, ClaudeUnavailable.code)
        return {'custom_id': custom_id, 'status': 'errored', 'code': code}
    if kind in ('canceled', 'expired'):
        return {'custom_id': custom_id, 'status': kind}
    return {'custom_id': custom_id, 'status': 'errored', 'code': ClaudeBadOutput.code}


def batch_results(batch_id, schemas=None):
    """Results keyed by custom_id, in no particular order.

    schemas: optional {custom_id: schema} so succeeded items get the required-field check.
    """
    schemas = schemas or {}
    if str(batch_id).startswith('localbatch_'):
        import llm_providers
        return llm_providers.local_batch_results(batch_id)
    if _mode() == 'mock':
        if batch_id not in _MOCK_BATCHES:
            raise ClaudeBadRequest('unknown mock batch')
        model = _model()
        out = {}
        for custom_id, params in _MOCK_BATCHES[batch_id]:
            schema = params['output_config']['format']['schema']
            out[custom_id] = {'custom_id': custom_id, 'status': 'succeeded', 'data': _mock_fill(schema),
                              'usage': dict(_ZERO_USAGE), 'model': model}
        return out
    client = _get_client()
    rows = _translate(lambda: list(client.messages.batches.results(batch_id)))
    out = {}
    for row in rows:
        custom_id = _field(row, 'custom_id')
        out[custom_id] = _batch_item(custom_id, _field(row, 'result'), schemas.get(custom_id))
    return out
