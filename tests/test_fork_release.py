#!/usr/bin/env python3
"""Check that the fork's manual build does not expose signing material to its build job."""

import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


class PersonalWorkflowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = (ROOT / '.github/workflows/mimo-release.yml').read_text(encoding='utf-8')
        cls.build, cls.sign = cls.workflow.split('\n  sign:\n', 1)

    def test_only_named_fork_branches_can_build_manually(self):
        self.assertRegex(self.workflow, r'(?m)^  workflow_dispatch:$')
        self.assertNotRegex(self.workflow, r'(?m)^  (push|pull_request|schedule):')
        self.assertIn("github.repository == 'gkeyes/LocalAiNotif-For-HyperOS' &&", self.build)
        self.assertEqual({'refs/heads/main', 'refs/heads/gemini-prompt-limits', 'refs/heads/online-api-fallback'},
                         set(re.findall(r"github\.ref == '([^']+)'", self.build)))

    def test_build_has_no_signer_secrets(self):
        self.assertNotIn('secrets.', self.build)
        self.assertIn("UNSIGNED_ONLY: '1'", self.build)
        self.assertIn('needs: build', self.sign)
        self.assertEqual({
            'MIMO_KEYSTORE_BASE64', 'MIMO_STORE_PASSWORD', 'MIMO_KEY_ALIAS', 'MIMO_KEY_PASSWORD',
        }, set(re.findall(r'secrets\.([A-Z0-9_]+)', self.sign)))

    def test_verify_actual_certificate_and_hash_before_upload(self):
        self.assertIn('vars.MIMO_SIGNER_SHA256', self.sign)
        self.assertIn('--expected-cert-sha256 "$RELEASE_CERT_SHA256"', self.sign)
        self.assertIn('--personal-signer', self.sign)
        self.assertIn('sha256sum -- "$APK_NAME"', self.sign)
        self.assertLess(self.sign.index('verify_release.py --badging-file'),
                        self.sign.index('actions/upload-artifact@'))

    def test_only_artifact_not_release(self):
        self.assertNotIn('contents: write', self.workflow)
        self.assertNotIn('gh release', self.workflow)
        self.assertEqual(2, self.workflow.count('persist-credentials: false'))


if __name__ == '__main__':
    unittest.main()
