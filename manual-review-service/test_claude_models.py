import os
import sys
import unittest
from unittest.mock import patch

import claude_client as cc
import claude_models as cm
from test_claude_client import SCHEMA, SYSTEM, fake_client, fake_sdk

ENV = ('CLAUDE_USE_MANUAL_REVIEW', 'CLAUDE_USE_CRAWL_REVIEW', 'CLAUDE_MODEL_HAIKU', 'CLAUDE_MODEL_SONNET', 'CLAUDE_MODEL_OPUS',
       'MANUAL_REVIEW_CLAUDE_MODE', 'ANTHROPIC_API_KEY')


class ClaudeModelsTest(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        for name in ENV:
            os.environ.pop(name, None)

    def tearDown(self):
        self.env.stop()

    def test_three_tiers_in_one_place_and_default_uses(self):
        self.assertEqual({tier: model.id for tier, model in cm.TIERS.items()},
                         {'haiku': 'claude-haiku-5-5', 'sonnet': 'claude-sonnet-5-5', 'opus': 'claude-opus-5-5'})
        self.assertIsInstance(cm.for_use('manual-review'), cm.Opus)
        self.assertIsInstance(cm.for_use('crawl-review'), cm.Haiku)
        self.assertEqual(cc.current_model(), 'claude-opus-5-5')
        self.assertEqual(cc.current_model('crawl-review'), 'claude-haiku-5-5')

    def test_each_tier_overrides_only_what_differs(self):
        self.assertEqual(cm.Haiku().call_options(), {}, 'Haiku 5.5 has no server-side fallback')
        for model in (cm.Sonnet(), cm.Opus()):
            self.assertEqual(model.call_options(), {'betas': [cm.FALLBACK_BETA], 'fallbacks': 'default'})

    def test_use_and_model_id_can_be_changed_without_code(self):
        os.environ['CLAUDE_USE_CRAWL_REVIEW'] = 'Sonnet'
        os.environ['CLAUDE_MODEL_SONNET'] = 'claude-sonnet-next'
        self.assertEqual(cc.current_model('crawl-review'), 'claude-sonnet-next')
        self.assertEqual(cc.current_model(), 'claude-opus-5-5', 'other uses keep their tier')
        os.environ['CLAUDE_USE_CRAWL_REVIEW'] = 'gpt'
        with self.assertRaises(cc.ClaudeNotConfigured):
            cc.current_model('crawl-review')
        with self.assertRaises(ValueError):
            cm.for_use('unknown-use')

    def test_haiku_call_sends_no_fallbacks_and_opus_call_does(self):
        os.environ['MANUAL_REVIEW_CLAUDE_MODE'] = 'real'
        os.environ['ANTHROPIC_API_KEY'] = 'test-only-not-a-secret'
        client = fake_client()
        with patch('claude_client._get_client', return_value=client), patch.dict(sys.modules, {'anthropic': fake_sdk()}):
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA, use='crawl-review')
            cc.structured_call(SYSTEM, 'synthetic', SCHEMA)
        haiku, opus = client.beta.messages.calls
        self.assertEqual(haiku['model'], 'claude-haiku-5-5')
        self.assertNotIn('fallbacks', haiku); self.assertNotIn('betas', haiku)
        self.assertEqual(opus['model'], 'claude-opus-5-5')
        self.assertEqual(opus['fallbacks'], 'default')


if __name__ == '__main__':
    unittest.main()
