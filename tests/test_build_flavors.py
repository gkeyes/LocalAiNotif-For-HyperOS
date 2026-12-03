#!/usr/bin/env python3
"""Independent regression checks for supported build flavors and signing policy."""

from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from tools.build import flavor_policy  # noqa: E402


class BuildFlavorTest(unittest.TestCase):
    def test_only_canonical_and_isolated_personal_application_ids_are_supported(self) -> None:
        self.assertEqual(
            flavor_policy.BASE_APPLICATION_ID,
            flavor_policy.validate_application_id(flavor_policy.BASE_APPLICATION_ID),
        )
        self.assertEqual(
            flavor_policy.PERSONAL_APPLICATION_ID,
            flavor_policy.validate_application_id(flavor_policy.PERSONAL_APPLICATION_ID),
        )
        with self.assertRaisesRegex(flavor_policy.PolicyError, "unsupported APPLICATION_ID"):
            flavor_policy.validate_application_id("example.unreviewed.variant")

    def test_full_personal_variant_rewrites_identity_and_keeps_mnn_available(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            build = Path(tmp) / "build"
            flavor_policy.prepare_variant(
                ROOT, build, flavor_policy.PERSONAL_APPLICATION_ID, False
            )
            config = (build / "variant-src/io/github/internetbugs/localainotif/Config.java").read_text(
                encoding="utf-8"
            )
            manifest = (build / "AndroidManifest.xml").read_text(encoding="utf-8")
            java_init = (build / "META-INF/xposed/java_init.list").read_text(encoding="utf-8")
            header = (build / "generated-native/localai_variant.h").read_text(
                encoding="utf-8"
            )
            self.assertIn("package io.github.gkeyes.localainotif;", config)
            self.assertIn("public static final boolean MIMO_ONLY = false;", config)
            self.assertIn("INFERENCE_BACKEND_MNN.equals(raw)", config)
            self.assertIn('package="io.github.gkeyes.localainotif"', manifest)
            self.assertIn("io.github.gkeyes.localainotif.ModuleMain", java_init)
            self.assertIn(
                '"io/github/gkeyes/localainotif/LlmEngine"', header
            )

    def test_mimo_only_variant_forces_runtime_flag(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            build = Path(tmp) / "build"
            flavor_policy.prepare_variant(
                ROOT, build, flavor_policy.PERSONAL_APPLICATION_ID, True
            )
            config = (build / "variant-src/io/github/internetbugs/localainotif/Config.java").read_text(
                encoding="utf-8"
            )
            self.assertIn("public static final boolean MIMO_ONLY = true;", config)
            self.assertNotIn("public static final boolean MIMO_ONLY = false;", config)
            self.assertIn("if (MIMO_ONLY) return INFERENCE_BACKEND_MIMO;", config)

    def test_mimo_only_ui_does_not_initialize_mnn_controls(self) -> None:
        source = (ROOT / "src/io/github/internetbugs/localainotif/MainActivity.java").read_text(
            encoding="utf-8"
        )
        self.assertIn("if (!Config.MIMO_ONLY) {\n            mDownloadManager", source)
        self.assertIn("Config.MIMO_ONLY ? null : ModelCatalog.ActiveSize.read", source.replace("\n                    ", " "))
        self.assertIn("Config.MIMO_ONLY ? \"系统模型\" : \"本地模型\"", source)
        self.assertIn("if (Config.MIMO_ONLY || mBackendBusy) return;", source)
        self.assertGreaterEqual(source.count("if (!Config.MIMO_ONLY) {"), 3)

    def test_personal_signer_pin_is_exact_and_public(self) -> None:
        digest = flavor_policy.PERSONAL_SIGNER_SHA256
        colon_digest = ":".join(digest[i:i + 2] for i in range(0, len(digest), 2))
        output = f"Signer #1 certificate SHA-256 digest: {colon_digest}\n"
        self.assertEqual(
            digest,
            flavor_policy.verify_personal_signer_output(
                flavor_policy.PERSONAL_APPLICATION_ID, output
            ),
        )
        wrong = "0" * 64
        with self.assertRaisesRegex(flavor_policy.PolicyError, "signer mismatch"):
            flavor_policy.verify_personal_signer_output(
                flavor_policy.PERSONAL_APPLICATION_ID,
                f"Signer #1 certificate SHA-256 digest: {wrong}\n",
            )
        with self.assertRaisesRegex(flavor_policy.PolicyError, "exactly one Signer #1"):
            flavor_policy.verify_personal_signer_output(
                flavor_policy.PERSONAL_APPLICATION_ID, output + output
            )

    def test_partial_signing_lineage_fails_closed(self) -> None:
        self.assertFalse(flavor_policy.validate_rotation_config({}, canonical=True))
        complete = {name: name + ".value" for name in flavor_policy.ROTATION_FIELDS}
        self.assertTrue(flavor_policy.validate_rotation_config(complete, canonical=True))
        with self.assertRaisesRegex(
            flavor_policy.PolicyError, "canonical signing lineage is partial"
        ):
            flavor_policy.validate_rotation_config({"lineage": "lineage.bin"}, canonical=True)

    def test_build_script_has_separate_unsigned_candidate_and_no_key_fallback(self) -> None:
        script = (ROOT / "build.sh").read_text(encoding="utf-8")
        self.assertIn('CANDIDATE_APK="$DIST_DIR/$APK_NAME-unsigned.apk"', script)
        self.assertIn('if [ "$UNSIGNED_ONLY" -eq 1 ]; then', script)
        self.assertIn("Unsigned aligned candidate complete", script)
        self.assertIn('IDENTITY_SUFFIX="-gkeyes"', script)
        self.assertIn("validate_rotation_config", script)
        self.assertIn("verify_personal_signer_output", script)
        self.assertNotIn("debug.keystore", script)
        self.assertNotIn("keytool", script)
        subprocess.run(["bash", "-n", str(ROOT / "build.sh")], check=True)

    def test_jni_uses_registered_variant_class_and_fixed_hexagon_bridge(self) -> None:
        source = (ROOT / "jni/localai_llm_jni.cpp").read_text(encoding="utf-8")
        self.assertIn("JNI_OnLoad", source)
        self.assertIn("RegisterNatives", source)
        self.assertIn("LOCALAI_JNI_CLASS_NAME", source)
        self.assertIn('dlopen("libMNN_htpops.so"', source)
        self.assertIn(
            '"Java_io_github_internetbugs_localainotif_LlmEngine_nativeHexagonArch"',
            source,
        )
        for signature in ('"()I"', '"([B[B[BZ)J"', '"(J[B[BII)[B"', '"(J)V"'):
            self.assertIn(signature, source)

    def test_config_version_constants_match_the_manifest(self) -> None:
        config = (ROOT / "src/io/github/internetbugs/localainotif/Config.java").read_text(
            encoding="utf-8"
        )
        manifest = ET.parse(ROOT / "AndroidManifest.xml").getroot()
        ns = "{http://schemas.android.com/apk/res/android}"
        code = int(manifest.attrib[ns + "versionCode"])
        version = manifest.attrib[ns + "versionName"]
        self.assertIn(f"MODULE_VERSION_CODE = {code};", config)
        self.assertIn(f'MODULE_VERSION_NAME = "{version}";', config)


if __name__ == "__main__":
    unittest.main()
