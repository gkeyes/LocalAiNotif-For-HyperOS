"""Wiring regressions: the local experiment must not silently expand to classification/MNN."""
from pathlib import Path
import re
import unittest

BASE = Path(__file__).resolve().parents[1] / 'src/io/github/internetbugs/localainotif'


class LocalThinkingScope(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.provider = (BASE / 'InferenceProvider.java').read_text()

    def test_only_summary_requests_opt_in(self):
        calls = re.findall(r'MIMO_(CLASSIFY|RECAP|SUMMARY)_TEMPERATURE,\s*budget,\s*(true|false|thinking),\s*(?:MiMoComparison\.Kind\.\w+|null)\)', self.provider)
        self.assertCountEqual(calls, [('CLASSIFY', 'false'), ('RECAP', 'thinking')] + [('RECAP', 'thinking')] + [('SUMMARY', 'thinking')]*2)
        self.assertEqual(self.provider.count('boolean thinking = summaryThinking(backend);'), 2)

    def test_no_hidden_default_or_shared_request_id(self):
        self.assertIn('prefs.getBoolean(Config.KEY_MIMO_THINKING_TEST, false)', self.provider)
        self.assertIn('editor.remove(Config.KEY_MIMO_THINKING_TEST)', self.provider)
        self.assertIn('input.size() != 1', self.provider)
        self.assertIn('thinking ? requestId + "-think" : requestId', self.provider)
        self.assertIn('thinking ? MiMoProtocol.MAX_MAX_TOKENS : maxTokens', self.provider)
        body = self.provider.split('private TextGenerator generatorFor(', 1)[1].split('private Bundle recap', 1)[0]
        self.assertLess(body.index('if (Config.INFERENCE_BACKEND_MIMO.equals(backend))'), body.index('broker.enqueueAndAwait('))
        self.assertNotIn('KEY_MIMO_THINKING_TEST', (BASE / 'LlmEngine.java').read_text())

    def test_about_reads_via_provider(self):
        about = (BASE / 'AboutActivity.java').read_text()
        self.assertIn('Config.KEY_MIMO_THINKING_AVAILABLE', about)
        self.assertIn('Config.KEY_MIMO_THINKING_TEST', about)
        self.assertNotIn('getSharedPreferences(', about)
