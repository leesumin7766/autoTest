"""제공자별 호출 구현. llm_models 의 모델 클래스가 자기 제공자 함수를 부른다(호출하는 쪽은 claude_client.structured_call 하나만 쓴다).

- anthropic_call: Anthropic Messages API(구조화 출력). MANUAL_REVIEW_CLAUDE_MODE=mock 이면 호출하지 않고 자리채움 값을 돌려준다.
- ollama_call:    로컬 Ollama /api/chat(format=JSON 스키마). 비용이 없고 mock 설정과 무관하게 실제로 호출한다.
- 로컬 배치:      06 은 Anthropic 배치를 쓴다. 로컬 모델이면 서비스 안에서 순서대로 처리하고 같은 모양으로 결과를 돌려준다
                  (메모리에만 두므로 서비스를 다시 시작하면 진행 중이던 배치는 사라진다).
오류는 claude_client 의 ClaudeError 하위 예외로 통일한다(코드 이름은 제공자와 무관하게 그대로 쓴다).
"""
import json
import logging
import os
import threading
import uuid
from urllib.parse import urlparse

import claude_client as cc

log = logging.getLogger(__name__)
_LOCAL_BATCHES = {}
_LOCAL_LOCK = threading.Lock()
_OLLAMA_HOSTS = {'ollama', 'localhost', '127.0.0.1', 'host.docker.internal'}


def anthropic_call(model, system_blocks, user_blocks, schema, effort, max_tokens):
    params = cc.message_params(model.id, system_blocks, user_blocks, schema, effort, max_tokens)
    if cc._mode() == 'mock':
        return {'data': cc._mock_fill(schema), 'usage': dict(cc._ZERO_USAGE), 'model': model.id}
    client = cc._get_client()
    options = model.call_options()
    # Beta endpoint carries the refusal fallback. Batches never use it (see submit_batch).
    if max_tokens > cc.STREAM_ABOVE_MAX_TOKENS:
        message = cc._translate(lambda: cc._stream_message(client, params, options))
    else:
        message = cc._translate(lambda: client.beta.messages.create(**params, **options))
    return {'data': cc._parse_message(message, schema), 'usage': cc._usage(message), 'model': cc._field(message, 'model') or model.id}


def _texts(blocks):
    if isinstance(blocks, str):
        return [blocks], []
    texts, images = [], []
    for block in blocks:
        if isinstance(block, str):
            texts.append(block)
        elif block.get('type') == 'text':
            texts.append(block['text'])
        elif block.get('type') == 'image':
            images.append(block['source']['data'])
    return texts, images


def _ollama_url(model):
    url = model.url
    parsed = urlparse(url)
    # Local only: the point of this provider is that nothing leaves the machine.
    if parsed.scheme != 'http' or parsed.hostname not in _OLLAMA_HOSTS or parsed.username or parsed.password:
        raise cc.ClaudeNotConfigured('LLM_OLLAMA_URL must be a local http address')
    return url


def ollama_call(model, system_blocks, user_blocks, schema, effort, max_tokens):
    import httpx
    system, _ = _texts([{'type': 'text', 'text': text} if isinstance(text, str) else text for text in system_blocks])
    texts, images = _texts(user_blocks)
    if images and not model.vision:
        texts.append('(스크린샷은 이 모델에 전달되지 않았습니다. 본문 텍스트로만 판단하세요.)')
        images = []
    message = {'role': 'user', 'content': '\n\n'.join(texts)}
    if images:
        message['images'] = images
    body = {'model': model.id, 'stream': False, 'think': False, 'format': schema, 'keep_alive': os.getenv('LLM_OLLAMA_KEEP_ALIVE') or '10m',
            'options': {'temperature': 0, 'num_ctx': model.context_tokens, 'num_predict': max_tokens},
            'messages': [{'role': 'system', 'content': '\n\n'.join(system)}, message]}
    timeout = float(os.getenv('LLM_OLLAMA_TIMEOUT_SECONDS', '900'))
    try:
        with httpx.Client(timeout=httpx.Timeout(timeout, connect=5), trust_env=False) as client:
            response = client.post(_ollama_url(model) + '/api/chat', json=body)
    except httpx.TimeoutException:
        raise cc.ClaudeUnavailable(f'local model timed out after {timeout:.0f}s (LLM_OLLAMA_TIMEOUT_SECONDS)') from None
    except httpx.HTTPError:
        raise cc.ClaudeUnavailable('local model unreachable') from None
    if response.status_code == 404:
        raise cc.ClaudeNotConfigured(f'local model not installed: {model.id}')
    if response.status_code >= 400:
        raise cc.ClaudeUnavailable(f'local model HTTP {response.status_code}')
    value = response.json()
    if value.get('done_reason') == 'length':
        raise cc.ClaudeTruncated()
    try:
        data = json.loads((value.get('message') or {}).get('content') or '')
    except ValueError:
        raise cc.ClaudeBadOutput('local model did not return JSON') from None
    if not isinstance(data, dict) or any(key not in data for key in schema.get('required', [])):
        raise cc.ClaudeBadOutput('local model response misses required fields')
    usage = {'input': int(value.get('prompt_eval_count') or 0), 'cacheRead': 0, 'cacheWrite': 0, 'output': int(value.get('eval_count') or 0)}
    return {'data': data, 'usage': usage, 'model': model.id}


def submit_local_batch(model, items):
    """items: [(custom_id, params)] built by build_message_params. Processed one by one in the background."""
    batch_id = 'localbatch_' + uuid.uuid4().hex[:24]
    with _LOCAL_LOCK:
        _LOCAL_BATCHES[batch_id] = {'total': len(items), 'results': {}}

    def work():
        for custom_id, params in items:
            schema = params['output_config']['format']['schema']
            system = [block['text'] for block in params['system']]
            try:
                result = ollama_call(model, system, params['messages'][0]['content'], schema, 'medium', params['max_tokens'])
                row = {'custom_id': custom_id, 'status': 'succeeded', **result}
            except cc.ClaudeError as error:
                row = {'custom_id': custom_id, 'status': 'errored', 'code': error.code}
            with _LOCAL_LOCK:
                _LOCAL_BATCHES[batch_id]['results'][custom_id] = row
        log.info('local batch done id=%s items=%d', batch_id, len(items))

    threading.Thread(target=work, name=batch_id, daemon=True).start()
    return batch_id


def _local(batch_id):
    with _LOCAL_LOCK:
        batch = _LOCAL_BATCHES.get(batch_id)
        if batch is None:
            raise cc.ClaudeBadRequest('unknown local batch (service restarted?)')
        return batch['total'], dict(batch['results'])


def local_batch_progress(batch_id):
    total, results = _local(batch_id)
    succeeded = sum(1 for row in results.values() if row['status'] == 'succeeded')
    return {'status': 'ended' if len(results) == total else 'in_progress',
            'counts': {'processing': total - len(results), 'succeeded': succeeded, 'errored': len(results) - succeeded,
                       'canceled': 0, 'expired': 0}}


def local_batch_results(batch_id):
    return _local(batch_id)[1]
