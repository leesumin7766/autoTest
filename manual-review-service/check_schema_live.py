"""Manual pre-deploy check: does the 06 defect review output schema pass the real Claude API?

Run by hand before deploying a change to the 06 schema (defect_review.SCHEMA). Not part of the test suite.

- Skips with exit 0 unless MANUAL_REVIEW_CLAUDE_MODE=real and ANTHROPIC_API_KEY are set.
- Sends one synthetic sentence with max_tokens=30 and the real output schema, the same call shape as a batch item
  (beta endpoint with the fallback option). A 400 such as "compiled grammar is too large" fails the check (exit 1).
  A truncated answer (stop_reason max_tokens) is fine: only the request's acceptance is checked.
- No document text is sent. Errors print the status and, for 400s, the first 200 characters of the API message.

Usage, from manual-review-service/:
  MANUAL_REVIEW_CLAUDE_MODE=real ANTHROPIC_API_KEY=... python check_schema_live.py
"""
import json
import os
import sys

import claude_client as cc
import defect_review as dr


def main():
    if cc.current_mode() != 'real' or not os.getenv('ANTHROPIC_API_KEY'):
        print('SKIP: real mode key not set (MANUAL_REVIEW_CLAUDE_MODE=real and ANTHROPIC_API_KEY)')
        return 0
    print(f'schema characters: {len(json.dumps(dr.SCHEMA))}, model: {cc.current_model()}')
    params = cc.build_message_params(
        [cc.defect_criteria()['text'], '<references>\n없음\n</references>'],
        'synthetic sentence for the schema check',
        dr.SCHEMA, effort='low', max_tokens=30)
    try:
        message = cc._get_client().beta.messages.create(**params, betas=[cc.FALLBACK_BETA], fallbacks='default')
    except Exception as error:  # the SDK error is reported by type and status only, plus the 400 wording
        status = getattr(error, 'status_code', None)
        print(f'FAIL: {type(error).__name__} status={status}')
        if status == 400:
            print('message: ' + str(error)[:200])
        return 1
    print(f'OK: schema accepted, stop_reason={getattr(message, "stop_reason", None)}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
