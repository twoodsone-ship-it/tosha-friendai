import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

import check_install as check


class InstallCheckTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.game = Path(temporary.name)
        (self.game / "mods").mkdir()
        (self.game / "config").mkdir()
        for mod_id, version in check.MODS.items():
            path = self.game / "mods" / (mod_id + ".jar")
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("fabric.mod.json", json.dumps({"id": mod_id, "version": version}))
        self.server = {
            "version": check.SERVER_SCHEMA,
            "activeProfile": check.WORK_PROFILE,
            "agent": {
                "chatProfile": check.CHAT_PROFILE,
                "planner": check.PLANNER_PROFILE,
                "plannerMode": "auto",
                "toolRouting": True,
            },
            "profiles": {
                check.WORK_PROFILE: {
                    "provider": check.WORK_PROVIDER,
                    "model": check.WORK_MODEL,
                    "apiKey": "env:CHECK_INSTALL_TEST_KEY",
                },
                check.CHAT_PROFILE: {
                    "provider": check.CHAT_PROVIDER,
                    "model": check.CHAT_MODEL,
                    "baseUrl": check.CHAT_BASE_URL,
                    "apiKey": "env:CHECK_INSTALL_TEST_KEY",
                },
                check.PLANNER_PROFILE: {
                    "provider": check.PLANNER_PROVIDER,
                    "model": check.PLANNER_MODEL,
                    "apiKey": "env:CHECK_INSTALL_TEST_KEY",
                },
            },
        }
        self.client = {
            "version": check.CLIENT_SCHEMA,
            "voice": {
                "stt": {"enabled": True, "provider": "local", "local": {"model": "gigaam-v3"}},
                "tts": {"enabled": True, "provider": "local", "local": {"voice": "ru_RU-dmitri-medium"}},
                "wake": {"enabled": True, "phrase": "Тоша", "preRollSec": 3},
            },
        }
        self.server_path = self.game / "config" / "friendai-server.json"
        self.client_path = self.game / "config" / "friendai-client.json"
        self.write_configs()
        stt = self.game / "friendai/models/stt/gigaam-v3"
        tts = self.game / "friendai/models/tts/ru_RU-dmitri-medium"
        for name in check.STT_FILES:
            target = stt / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"model")
        for name in check.TTS_FILES:
            target = tts / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"model")

    def write_configs(self):
        self.server_path.write_text(json.dumps(self.server), encoding="utf-8")
        self.client_path.write_text(json.dumps(self.client), encoding="utf-8")

    def by_name(self):
        return {row["check"]: row for row in check.check_install(self.game)}

    def test_complete_instance_passes_without_provider_calls_or_writes(self):
        before = {path: path.read_bytes() for path in self.game.rglob("*") if path.is_file()}
        with mock.patch.dict(os.environ, {"CHECK_INSTALL_TEST_KEY": "test-secret"}):
            rows = self.by_name()
        self.assertTrue(all(row["ok"] for row in rows.values()), rows)
        after = {path: path.read_bytes() for path in self.game.rglob("*") if path.is_file()}
        self.assertEqual(before, after)

    def test_diagnoses_wrong_model_and_missing_key_without_leaking_values(self):
        secret = "secret-value-must-not-appear"
        self.server["profiles"][check.WORK_PROFILE].update(model="vendor/other-model", apiKey=secret)
        self.server["profiles"][check.CHAT_PROFILE]["apiKey"] = ""
        self.write_configs()
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            with mock.patch.dict(os.environ, {}, clear=True):
                code = check.main(["--game-dir", str(self.game)])
        text = output.getvalue()
        self.assertEqual(code, 1)
        self.assertIn("profile:models", text)
        self.assertIn("profile:api-key", text)
        self.assertNotIn(secret, text)
        self.assertNotIn("apiKey", text)

    def test_reports_missing_voice_file_and_invalid_config_schema(self):
        (self.game / "friendai/models/stt/gigaam-v3/joiner.onnx").unlink()
        self.client["version"] = 999
        self.write_configs()
        rows = self.by_name()
        self.assertFalse(rows["voice:stt-files"]["ok"])
        self.assertFalse(rows["config:client-schema"]["ok"])
        self.assertTrue(rows["voice:tts-files"]["ok"])

    def test_rejects_duplicate_or_legacy_addon_jars(self):
        duplicate = self.game / "mods" / "another-friendai.jar"
        with zipfile.ZipFile(duplicate, "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps({"id": "friendai", "version": check.MODS["friendai"]}))
        legacy = self.game / "mods" / "tosha-local-actions-1.3.0.jar"
        with zipfile.ZipFile(legacy, "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps({"id": "tosha_local_actions", "version": "1.3.0"}))
        rows = self.by_name()
        self.assertFalse(rows["mod:friendai"]["ok"])
        self.assertFalse(rows["mod:no-legacy-addon"]["ok"])

    def test_missing_instance_is_nonzero_and_secret_safe(self):
        rows = check.check_install(self.game / "missing")
        self.assertEqual(rows, [{"check": "instance", "ok": False, "detail": "Instance folder is missing"}])


if __name__ == "__main__":
    unittest.main()
