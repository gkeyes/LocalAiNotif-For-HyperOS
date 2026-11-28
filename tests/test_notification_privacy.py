#!/usr/bin/env python3
"""Narrow regression checks for notification backup and logging privacy."""

from __future__ import annotations

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ANDROID = "{http://schemas.android.com/apk/res/android}"
SRC = ROOT / "src/io/github/internetbugs/localainotif"


class NotificationPrivacyTest(unittest.TestCase):
    def test_manifest_keeps_settings_backup_but_uses_exclusion_rules(self) -> None:
        app = ET.parse(ROOT / "AndroidManifest.xml").getroot().find("application")
        self.assertIsNotNone(app)
        self.assertEqual("true", app.attrib.get(ANDROID + "allowBackup"))
        self.assertEqual("@xml/backup_rules", app.attrib.get(ANDROID + "fullBackupContent"))
        self.assertEqual(
            "@xml/data_extraction_rules", app.attrib.get(ANDROID + "dataExtractionRules")
        )

    def test_legacy_backup_excludes_whole_database_domain_only(self) -> None:
        root = ET.parse(ROOT / "res/xml/backup_rules.xml").getroot()
        self.assertEqual("full-backup-content", root.tag)
        excludes = {(node.attrib.get("domain"), node.attrib.get("path"))
                    for node in root.findall("exclude")}
        self.assertIn(("database", "."), excludes)
        self.assertFalse(any(domain == "sharedpref" for domain, _ in excludes))

    def test_android_12_rules_exclude_database_from_cloud_and_transfer(self) -> None:
        root = ET.parse(ROOT / "res/xml/data_extraction_rules.xml").getroot()
        self.assertEqual("data-extraction-rules", root.tag)
        for section_name in ("cloud-backup", "device-transfer"):
            section = root.find(section_name)
            self.assertIsNotNone(section, section_name)
            excludes = {(node.attrib.get("domain"), node.attrib.get("path"))
                        for node in section.findall("exclude")}
            self.assertIn(("database", "."), excludes, section_name)
            self.assertFalse(any(domain == "sharedpref" for domain, _ in excludes))

    def test_inference_logs_do_not_include_notification_or_raw_failure_data(self) -> None:
        text = (SRC / "InferenceProvider.java").read_text(encoding="utf-8")
        self.assertNotIn("clipLog(", text)
        self.assertNotRegex(text, r"Log\.[a-z]+\([^;]*titles\.get")
        self.assertNotIn("getString(MiMoProtocol.KEY_ERROR", text)
        self.assertNotRegex(text, r"MiMo generation failed[^;]*\+\s*failure")

    def test_classifier_logs_do_not_include_model_output_or_exception_message(self) -> None:
        text = (SRC / "Classifier.java").read_text(encoding="utf-8")
        self.assertNotIn('"classify generate: " + t', text)
        self.assertNotRegex(text, r"classify JSON truncated[^;]*\+\s*t\b")
        self.assertNotRegex(text, r"Log\.[a-z]+\([^;]*\braw\b")

    def test_worker_logs_and_errors_do_not_append_model_text_or_vendor_messages(self) -> None:
        text = (SRC / "MiMoWorker.java").read_text(encoding="utf-8")
        self.assertNotIn("getMessage()", text)
        self.assertNotRegex(text, r"返回=\s*\"\s*\+\s*text")
        self.assertNotRegex(text, r"Log\.[a-z]+\([^;]*,\s*t\s*\)")
        log_calls = re.findall(r"Log\.[a-z]+\(.*?\);", text, flags=re.DOTALL)
        forbidden = ("state.prompt", "KEY_TEXT", "KEY_RESULT", "KEY_ERROR",
                     "+ text", "+ fragment", "getMessage()")
        for call in log_calls:
            for token in forbidden:
                self.assertNotIn(token, call, call)


if __name__ == "__main__":
    unittest.main()
