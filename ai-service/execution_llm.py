"""Planner model provider for TC execution: local Ollama (default) or Claude.

Every planner call site asks for one JSON object constrained by a JSON schema and validates it
again in code. Payload strings stay untrusted data; credentials are never part of a payload.
"""
import copy
import json
import logging
import os
import httpx

log = logging.getLogger(__name__)

CLAUDE_DEFAULT_MODEL = 'claude-opus-5-5'
OLLAMA_DEFAULT_MODEL = 'qwen3.8:27b'
# Claude structured outputs do not accept these JSON-schema constraints; the call sites
# validate them again with pydantic after the response.
_UNSUPPORTED = {'minimum', 'maximum', 'exclusiveMinimum', 'exclusiveMaximum', 'multipleOf',
                'minLength', 'maxLength', 'pattern', 'minItems', 'maxItems', 'default'}
_client = None


def provider():
    value = os.getenv('EXECUTION_PLANNER_PROVIDER', 'ollama').strip().lower()
    return value if value in ('ollama', 'claude') else 'ollama'


def model():
    if provider() == 'claude':
        return os.getenv('EXECUTION_CLAUDE_MODEL', CLAUDE_DEFAULT_MODEL)
    return os.getenv('EXECUTION_QWEN_MODEL', OLLAMA_DEFAULT_MODEL)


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


def set_claude_client(client):
    """Test hook: inject a fake AsyncAnthropic-compatible client."""
    global _client
    _client = client


def _claude():
    global _client
    if _client is None:
        import anthropic  # Imported lazily so Ollama-only deployments need no Claude SDK.
        _client = anthropic.AsyncAnthropic(max_retries=2)
    return _client


async def structured_json(system, user, schema, *, timeout, ollama_options, keep_alive=None):
    """Return the model's JSON text for one system/user exchange constrained by schema."""
    if provider() == 'claude':
        return await _claude_json(system, user, schema, timeout)
    body = {'model': model(), 'stream': False, 'think': False, 'format': schema, 'options': ollama_options,
            'messages': [{'role': 'system', 'content': system}, {'role': 'user', 'content': user}]}
    if keep_alive:
        body['keep_alive'] = keep_alive
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=5)) as client:
        response = await client.post(os.getenv('OLLAMA_BASE_URL', 'http://ollama:11434').rstrip('/') + '/api/chat', json=body)
        response.raise_for_status()
        return response.json()['message']['content']


async def _claude_json(system, user, schema, timeout):
    if not claude_configured() and _client is None:
        raise RuntimeError('EXECUTION_PLANNER_NOT_CONFIGURED')
    request = {
        'model': model(),
        'max_tokens': int(os.getenv('EXECUTION_CLAUDE_MAX_TOKENS', '16000')),
        'system': system,
        'messages': [{'role': 'user', 'content': user}],
        'output_config': {'effort': os.getenv('EXECUTION_CLAUDE_EFFORT', 'medium'),
                          'format': {'type': 'json_schema', 'schema': claude_schema(schema)}},
        'timeout': timeout,
    }
    client = _claude()
    if os.getenv('EXECUTION_CLAUDE_FALLBACKS', 'default').strip().lower() in ('', 'off', 'none', 'false'):
        response = await client.messages.create(**request)
    else:
        # Server-side refusal fallback: on a policy decline the API re-runs on a fallback model.
        response = await client.beta.messages.create(**request, betas=['server-side-fallback-2026-07-01'], fallbacks='default')
    usage = getattr(response, 'usage', None)
    log.info('claude planner model=%s stop=%s input=%s output=%s cache_read=%s', getattr(response, 'model', model()),
             response.stop_reason, getattr(usage, 'input_tokens', None), getattr(usage, 'output_tokens', None),
             getattr(usage, 'cache_read_input_tokens', None))
    if response.stop_reason == 'refusal':
        raise RuntimeError('EXECUTION_PLANNER_REFUSED')
    if response.stop_reason == 'max_tokens':
        raise RuntimeError('EXECUTION_PLANNER_TRUNCATED')
    text = ''.join(block.text for block in response.content if getattr(block, 'type', None) == 'text')
    json.loads(text)  # Structured output guarantees JSON; fail closed if it is not.
    return text
