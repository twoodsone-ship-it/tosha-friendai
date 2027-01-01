import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

import apply_profile as installer


class ProfileInstallTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.game = Path(self.temp.name)
        (self.game / "mods").mkdir()
        (self.game / "config").mkdir()
        self.jar = self.game / "mods" / "friendai.jar"
        with zipfile.ZipFile(self.jar, "w") as z:
            z.writestr("fabric.mod.json", json.dumps({"id": "friendai", "version": installer.MOD_VERSION}))

    def write(self, name, value):
        path = self.game / "config" / name
        path.write_text(json.dumps(value), encoding="utf-8")
        return path

    def test_preserves_unrelated_profiles_secrets_and_extensions_with_exact_backup(self):
        original = {
            "version": 32,
            "activeProfile": "old",
            "profiles": {"old": {"apiKey": "test-only-secret"}},
            "pluginExtension": [1, 2],
        }
        path = self.write("friendai-server.json", original)
        before = path.read_bytes()
        installer.apply(self.game)
        current = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(current["profiles"]["old"], original["profiles"]["old"])
        self.assertEqual(current["pluginExtension"], [1, 2])
        self.assertEqual(current["activeProfile"], "tosha-smart-work")
        self.assertEqual(current["agent"]["chatProfile"], "tosha-fast-chat")
        self.assertEqual(current["agent"]["planner"], "tosha-planner")
        self.assertEqual(next(path.parent.glob(path.name + ".before-tosha-*.bak")).read_bytes(), before)

    def test_rejects_unknown_client_schema_before_changing_server(self):
        path = self.write("friendai-server.json", {"version": 32})
        self.write("friendai-client.json", {"version": 999})
        before = path.read_bytes()
        with self.assertRaises(ValueError):
            installer.apply(self.game)
        self.assertEqual(path.read_bytes(), before)
        self.assertEqual(list(path.parent.glob("*.bak")), [])

    def test_wrong_jar_version_refuses_writes(self):
        with zipfile.ZipFile(self.jar, "w") as z:
            z.writestr("fabric.mod.json", json.dumps({"id": "friendai", "version": "0.1.0"}))
        with self.assertRaises(ValueError):
            installer.apply(self.game)
        self.assertEqual(list((self.game / "config").iterdir()), [])

    def test_second_write_failure_restores_first(self):
        path = self.write("friendai-server.json", {"version": 32, "extension": True})
        before = path.read_bytes()
        real_write = installer.atomic_write
        count = 0

        def fail_second(target, payload):
            nonlocal count
            count += 1
            if count == 2:
                raise OSError("simulated disk failure")
            real_write(target, payload)

        with mock.patch.object(installer, "atomic_write", side_effect=fail_second):
            with self.assertRaises(OSError):
                installer.apply(self.game)
        self.assertEqual(path.read_bytes(), before)
        self.assertFalse((path.parent / "friendai-client.json").exists())

    def test_new_instance_gets_both_local_voice_configs(self):
        installer.apply(self.game)
        client = json.loads((self.game / "config" / "friendai-client.json").read_text(encoding="utf-8"))
        self.assertTrue(client["voice"]["wake"]["enabled"])
        self.assertEqual(client["voice"]["wake"]["phrase"], "Тоша")
        self.assertEqual(client["voice"]["stt"]["provider"], "local")
        self.assertEqual(client["voice"]["tts"]["local"]["voice"], "ru_RU-dmitri-medium")

    def test_reapply_preserves_existing_api_keys_across_hybrid_models(self):
        path = self.write(
            "friendai-server.json",
            {
                "version": 32,
                "profiles": {
                    "tosha-smart-work": {
                        "provider": "openrouter",
                        "apiKey": "existing-or-key",
                        "model": "deepseek/deepseek-v4.1-flash-1017",
                        "extension": "kept",
                    },
                    "tosha-fast-chat": {
                        "provider": "openai_compat",
                        "apiKey": "existing-gemini-key",
                    },
                },
            },
        )
        installer.apply(self.game)
        current = json.loads(path.read_text(encoding="utf-8"))
        work = current["profiles"]["tosha-smart-work"]
        chat = current["profiles"]["tosha-fast-chat"]
        planner = current["profiles"]["tosha-planner"]
        backup = current["profiles"]["tosha-gemini-free"]
        self.assertEqual(work["apiKey"], "existing-or-key")
        self.assertEqual(planner["apiKey"], "existing-or-key")
        self.assertEqual(chat["apiKey"], "existing-gemini-key")
        self.assertEqual(backup["apiKey"], "existing-gemini-key")
        self.assertEqual(work["extension"], "kept")
        self.assertEqual(work["model"], "deepseek/deepseek-v4.1-flash-1017")

    def test_new_instance_uses_hybrid_model_setup_and_schema_versions(self):
        installer.apply(self.game)
        server = json.loads((self.game / "config" / "friendai-server.json").read_text(encoding="utf-8"))
        client = json.loads((self.game / "config" / "friendai-client.json").read_text(encoding="utf-8"))
        self.assertEqual(server["version"], 32)
        self.assertEqual(client["version"], 11)
        self.assertEqual(server["activeProfile"], "tosha-smart-work")
        self.assertEqual(server["agent"]["chatProfile"], "tosha-fast-chat")
        self.assertEqual(server["agent"]["planner"], "tosha-planner")
        self.assertEqual(server["profiles"]["tosha-smart-work"]["model"], "deepseek/deepseek-v4.1-flash-1214")
        self.assertEqual(server["profiles"]["tosha-fast-chat"]["provider"], "openai_compat")
        self.assertEqual(server["profiles"]["tosha-fast-chat"]["model"], "gemini-3.1-flash-lite")
        self.assertEqual(server["profiles"]["tosha-planner"]["reasoningEffort"], "off")
        self.assertEqual(server["profiles"]["tosha-gemini-free"]["provider"], "gemini")


if __name__ == "__main__":
    unittest.main()
