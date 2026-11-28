#!/usr/bin/env python3
"""Pure-Python regression tests for manual release identity verification."""

from __future__ import annotations

import importlib.util
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock


ROOT = Path(__file__).resolve().parents[1]
MODULE_PATH = ROOT / "tools" / "release" / "verify_release.py"
SPEC = importlib.util.spec_from_file_location("verify_release", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
verify_release = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = verify_release
SPEC.loader.exec_module(verify_release)

GOOD_DIGEST = "12" * 32
OTHER_DIGEST = "34" * 32
UPSTREAM_DIGEST = verify_release.UPSTREAM_CERT_SHA256


def badging(
    package: str = "io.github.gkeyes.localainotif",
    version_code: str = "27",
    version_name: str = "2.1.2-mimo",
    debuggable: bool = False,
) -> str:
    lines = [
        f"package: name='{package}' versionCode='{version_code}' versionName='{version_name}' compileSdkVersion='36'",
        "sdkVersion:'34'",
        "targetSdkVersion:'36'",
    ]
    if debuggable:
        lines.append("application-debuggable")
    return "\n".join(lines) + "\n"


def signer_output(
    digest: str = GOOD_DIGEST,
    dn: str = "CN=Personal MiMo Release,O=GKeyes,C=CN",
    signer_number: int = 1,
) -> str:
    return (
        "Verifies\n"
        "Verified using v3 scheme (APK Signature Scheme v3): true\n"
        f"Signer #{signer_number} certificate DN: {dn}\n"
        f"Signer #{signer_number} certificate SHA-256 digest: {digest}\n"
        f"Signer #{signer_number} certificate SHA-1 digest: deadbeef\n"
    )


class ReleaseVerificationTest(unittest.TestCase):
    def verify_personal(self, *, manifest: str | None = None, signer: str | None = None):
        return verify_release.verify_release_outputs(
            badging_output=manifest if manifest is not None else badging(),
            signer_output=signer if signer is not None else signer_output(),
            expected_package="io.github.gkeyes.localainotif",
            expected_version_code="27",
            expected_version_name="2.1.2-mimo",
            expected_debuggable=False,
            expected_sha256=GOOD_DIGEST,
            forbidden_sha256=(UPSTREAM_DIGEST,),
            reject_development_certificate=True,
            reject_upstream_identity=True,
        )

    def test_personal_release_positive(self):
        identity, digest = self.verify_personal()
        self.assertEqual("io.github.gkeyes.localainotif", identity.package_name)
        self.assertEqual(GOOD_DIGEST, digest)

    def test_digest_accepts_colon_separated_evidence(self):
        colon_digest = ":".join(GOOD_DIGEST[i : i + 2] for i in range(0, 64, 2))
        _, digest = self.verify_personal(signer=signer_output(digest=colon_digest))
        self.assertEqual(GOOD_DIGEST, digest)

    def test_empty_non_hex_and_wrong_length_expected_digest_rejected(self):
        colon_digest = ":".join(GOOD_DIGEST[i : i + 2] for i in range(0, 64, 2))
        for invalid in ("", "z" * 64, "1" * 63, "1" * 65, colon_digest):
            with self.subTest(invalid=invalid):
                with self.assertRaises(verify_release.VerificationError):
                    verify_release.verify_signer_identity(
                        signer_output(), expected_sha256=invalid
                    )

    def test_expected_digest_in_unrelated_text_does_not_pass(self):
        evidence = signer_output(digest=OTHER_DIGEST) + f"note: expected={GOOD_DIGEST}\n"
        with self.assertRaisesRegex(verify_release.VerificationError, "Signer #1 SHA-256 mismatch"):
            self.verify_personal(signer=evidence)

    def test_expected_digest_on_signer_two_does_not_pass(self):
        evidence = signer_output(digest=OTHER_DIGEST, signer_number=1)
        evidence += signer_output(digest=GOOD_DIGEST, signer_number=2)
        with self.assertRaisesRegex(verify_release.VerificationError, "exactly one real signer"):
            self.verify_personal(signer=evidence)

    def test_signer_two_without_signer_one_does_not_pass(self):
        with self.assertRaisesRegex(verify_release.VerificationError, "Signer #1"):
            self.verify_personal(signer=signer_output(signer_number=2))

    def test_upstream_certificate_cannot_be_configured_as_personal_signer(self):
        with self.assertRaisesRegex(verify_release.VerificationError, "explicitly forbidden"):
            verify_release.verify_signer_identity(
                signer_output(digest=UPSTREAM_DIGEST),
                expected_sha256=UPSTREAM_DIGEST,
                forbidden_sha256=(UPSTREAM_DIGEST,),
                reject_development_certificate=True,
            )

    def test_personal_signer_cli_policy_forbids_upstream_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            badging_file = root / "badging.txt"
            signer_file = root / "signer.txt"
            badging_file.write_text(badging(), encoding="utf-8")
            signer_file.write_text(
                signer_output(digest=UPSTREAM_DIGEST), encoding="utf-8"
            )
            argv = [
                str(MODULE_PATH),
                "--badging-file",
                str(badging_file),
                "--signer-output-file",
                str(signer_file),
                "--expected-package",
                "io.github.gkeyes.localainotif",
                "--expected-version-code",
                "27",
                "--expected-version-name",
                "2.1.2-mimo",
                "--debuggable",
                "no",
                "--expected-cert-sha256",
                UPSTREAM_DIGEST,
                "--personal-signer",
            ]
            with mock.patch.object(sys, "argv", argv):
                with self.assertRaisesRegex(
                    verify_release.VerificationError, "explicitly forbidden"
                ):
                    verify_release.main()

    def test_personal_release_rejects_upstream_certificate_name_mimic(self):
        with self.assertRaisesRegex(
            verify_release.VerificationError, "upstream certificate identity"
        ):
            self.verify_personal(
                signer=signer_output(dn="CN = LocalAiNotif, O = InternetBugs, C=CN")
            )

    def test_development_and_aosp_test_certificates_rejected(self):
        bad_dns = (
            "CN=Android Debug,O=Android,C=US",
            "EMAILADDRESS=android@android.com,CN=Android,OU=Android,O=Android,C=US",
            "CN=Testkey,O=Example,C=CN",
        )
        for dn in bad_dns:
            with self.subTest(dn=dn):
                with self.assertRaisesRegex(
                    verify_release.VerificationError, "development/test certificate"
                ):
                    self.verify_personal(signer=signer_output(dn=dn))

    def test_manifest_identity_negative_controls(self):
        cases = (
            badging(package="io.github.internetbugs.localainotif"),
            badging(version_code="26"),
            badging(version_name="2.1.2"),
            badging(debuggable=True),
        )
        for evidence in cases:
            with self.subTest(evidence=evidence.splitlines()[0]):
                with self.assertRaisesRegex(
                    verify_release.VerificationError, "manifest identity mismatch"
                ):
                    self.verify_personal(manifest=evidence)

    def test_release_rejects_missing_or_duplicate_package_lines(self):
        for evidence in ("sdkVersion:'34'\n", badging() + badging()):
            with self.subTest(evidence=evidence[:40]):
                with self.assertRaisesRegex(verify_release.VerificationError, "package line"):
                    self.verify_personal(manifest=evidence)


class CanonicalWorkflowStaticTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = (ROOT / ".github" / "workflows" / "release.yml").read_text(
            encoding="utf-8"
        )

    def test_workflow_remains_manual_only(self):
        self.assertRegex(self.workflow, r"(?m)^  workflow_dispatch:\s*$")
        self.assertNotRegex(self.workflow, r"(?m)^  (?:push|pull_request|schedule):")

    def test_cross_repository_sync_is_opt_in(self):
        match = re.search(
            r"sync_xposed_repo:\n(?:.*\n){0,6}?\s+default:\s*(true|false)",
            self.workflow,
        )
        self.assertIsNotNone(match)
        self.assertEqual("false", match.group(1))

    def test_canonical_workflow_is_fail_closed_to_official_repository(self):
        self.assertIn("InternetBugs/LocalAiNotif-For-HyperOS", self.workflow)
        self.assertIn("GITHUB_REPOSITORY", self.workflow)
        self.assertIn("tools/release/verify_release.py", self.workflow)

    def test_canonical_signing_requires_complete_rotation_secret_set(self):
        for name in (
            "RELEASE_KEYSTORE_BASE64",
            "RELEASE_STORE_PASSWORD",
            "RELEASE_KEY_ALIAS",
            "RELEASE_KEY_PASSWORD",
            "SIGNING_LINEAGE_BASE64",
            "LEGACY_KEYSTORE_BASE64",
            "LEGACY_KEY_ALIAS",
            "LEGACY_KEY_PASSWORD",
        ):
            self.assertIn(f'"{name}"', self.workflow)
        self.assertNotIn("has_rotation = all", self.workflow)
        self.assertNotIn("steps.signing.outputs.has_rotation", self.workflow)

    def test_canonical_workflow_does_not_read_personal_signing_inputs(self):
        self.assertNotIn("MIMO_SIGNER_SHA256", self.workflow)
        self.assertNotIn("MIMO_KEYSTORE_BASE64", self.workflow)
        self.assertNotIn("debug.keystore", self.workflow)
        self.assertNotIn("keytool", self.workflow)


if __name__ == "__main__":
    unittest.main()
