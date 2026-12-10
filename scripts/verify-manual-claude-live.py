#!/usr/bin/env python3
"""Live key check for the manual-review Claude client. Not run by the test suite. Sends one synthetic sentence.

Requires ANTHROPIC_API_KEY in the environment (never a file or argument). Forces real mode for this process.
Prints only the model, usage numbers and the verdict field. The prompt is synthetic and contains no product data.

Usage (from the repo root, after the key is set in the shell):
  python scripts/verify-manual-claude-live.py
"""
import os
import sys
from pathlib import Path

SERVICE = Path(__file__).resolve().parent.parent / 'manual-review-service'
SCHEMA = {
    'type': 'object',
    'properties': {'verdict': {'type': 'string', 'enum': ['NONE', 'CANDIDATE']}},
    'required': ['verdict'],
    'additionalProperties': False,
}
SYSTEM = [
    'Synthetic check. Answer with the JSON object only.',
    'Set verdict to NONE for every input.',
]
SENTENCE = 'The quick brown fox is a synthetic sentence used only to verify the API connection.'


def main():
    if not os.getenv('ANTHROPIC_API_KEY'):
        print('ANTHROPIC_API_KEY is not set in the environment. Nothing was sent.', file=sys.stderr)
        return 2
    os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
    sys.path.insert(0, str(SERVICE))
    import claude_client

    try:
        result = claude_client.structured_call(SYSTEM, SENTENCE, SCHEMA)
    except claude_client.ClaudeError as error:
        print(f'FAILED code={error.code}', file=sys.stderr)
        return 1
    print(f"model={result['model']}")
    print(f"usage={result['usage']}")
    print(f"verdict={result['data'].get('verdict')}")
    return 0


if __name__ == '__main__':
    sys.exit(main())
