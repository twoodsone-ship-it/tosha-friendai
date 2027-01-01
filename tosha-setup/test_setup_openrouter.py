import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error
import zipfile

import setup_openrouter as setup


class FakeResponse:
    def __init__(self, payload):
        self.payload = payload

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return False

    def read(self, size=-1):
        return self.payload[:size]


def echo_payload(text=setup.ECHO_TEXT):
    return json.dumps({"choices": [{"message": {"tool_calls": [{
        "function": {"name": "echo", "arguments": json.dumps({"text": text}, ensure_ascii=False)}
    }]}}]}).encode("utf-8")


class OpenRouterSetupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.game = Path(self.temp.name)
        (self.game / "mods").mkdir()
        config = self.game / "config"
        config.mkdir()
        with zipfile.ZipFile(self.game / "mods" / "friendai.jar", "w") as archive:
            archive.writestr("fabric.mod.json", json.dumps({"id": "friendai", "version": setup.MOD_VERSION}))
        self.server_path = config / "friendai-server.json"
        self.client_path = config / "friendai-client.json"
        self.server = {
            "version": setup.SERVER_SCHEMA,
            "activeProfile": setup.PROFILE,
            "child": {"enabled": True, "buildRadius": 24, "maxBuildBlocks": 512, "requireOwnerOnline": True},
            "profiles": {setup.PROFILE: {
                "provider": "openrouter", "model": setup.MODEL, "apiKey": "env:OPENROUTER_API_KEY",
                "extension": {"preserve": True},
            }},
            "extension": {"leave": [1, 2]},
        }
        self.client = {"version": setup.CLIENT_SCHEMA, "voice": {"wake": {"enabled": False}}}
        self.server_path.write_text(json.dumps(self.server, ensure_ascii=False), encoding="utf-8")
        self.client_path.write_text(json.dumps(self.client), encoding="utf-8")

    def test_stores_only_profile_key_and_makes_exact_backup(self):
        original = self.server_path.read_bytes()
        client_original = self.client_path.read_bytes()

        backup = setup.store_api_key(self.game, "sk-or-test-hidden")

        current = json.loads(self.server_path.read_text(encoding="utf-8"))
        self.assertEqual(current["profiles"][setup.PROFILE]["apiKey"], "sk-or-test-hidden")
        self.assertEqual(current["profiles"][setup.PROFILE]["extension"], {"preserve": True})
        self.assertEqual(current["extension"], {"leave": [1, 2]})
        self.assertEqual(backup.read_bytes(), original)
        self.assertEqual(self.client_path.read_bytes(), client_original)
        self.assertEqual(list((self.game / "config").glob("*.tmp")), [])

    def test_invalid_instance_never_writes(self):
        original = self.server_path.read_bytes()
        self.server["profiles"][setup.PROFILE]["provider"] = "ollama"
        self.server_path.write_text(json.dumps(self.server), encoding="utf-8")
        before_invalid = self.server_path.read_bytes()
        with self.assertRaises(ValueError):
            setup.store_api_key(self.game, "sk-or-test")
        self.assertEqual(self.server_path.read_bytes(), before_invalid)
        self.assertNotEqual(original, before_invalid)
        self.assertEqual(list((self.game / "config").glob("*.bak")), [])

    def test_key_validation_happens_before_instance_write(self):
        original = self.server_path.read_bytes()
        for key in ("", " key", "key\n"):
            with self.subTest(key=repr(key)), self.assertRaises(ValueError):
                setup.store_api_key(self.game, key)
        self.assertEqual(self.server_path.read_bytes(), original)

    def test_selfcheck_is_json_and_does_not_include_key_or_response(self):
        self.server["profiles"][setup.PROFILE]["apiKey"] = "very-secret-key"
        self.server_path.write_text(json.dumps(self.server), encoding="utf-8")
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout):
            code = setup.main(["--game-dir", str(self.game), "--selfcheck-json"])
        report_text = stdout.getvalue()
        report = json.loads(report_text)
        self.assertEqual(code, 0)
        self.assertTrue(report["ok"])
        self.assertTrue(report["api_key_available"])
        self.assertNotIn("very-secret-key", report_text)
        self.assertNotIn("response_text", report)
        self.assertEqual(self.server_path.read_text(encoding="utf-8"), json.dumps(self.server))

    def test_cli_test_reads_key_with_getpass_and_never_prints_it(self):
        secret = "sk-or-secret"
        stdout = io.StringIO()
        with mock.patch.object(setup.getpass, "getpass", return_value=secret) as hidden_prompt:
            with mock.patch.object(setup.urllib.request, "urlopen", return_value=FakeResponse(echo_payload())):
                with contextlib.redirect_stdout(stdout):
                    code = setup.main(["--game-dir", str(self.game), "--test"])
        self.assertEqual(code, 0)
        hidden_prompt.assert_called_once()
        self.assertNotIn(secret, stdout.getvalue())
        self.assertEqual(
            json.loads(self.server_path.read_text(encoding="utf-8"))["profiles"][setup.PROFILE]["apiKey"],
            secret,
        )

    def test_omitted_model_keeps_current_free_model_for_test_and_config(self):
        free_model = "nvidia/nemotron-3.5-lightning:free"
        self.server["profiles"][setup.PROFILE]["model"] = free_model
        self.server_path.write_text(json.dumps(self.server), encoding="utf-8")
        calls = []

        def opener(request, timeout):
            calls.append(json.loads(request.data.decode("utf-8"))["model"])
            return FakeResponse(echo_payload())

        with mock.patch.object(setup.getpass, "getpass", return_value="sk-or-key"):
            with mock.patch.object(setup.urllib.request, "urlopen", side_effect=opener):
                with contextlib.redirect_stdout(io.StringIO()):
                    code = setup.main(["--game-dir", str(self.game), "--test"])
        profile = json.loads(self.server_path.read_text(encoding="utf-8"))["profiles"][setup.PROFILE]
        self.assertEqual(code, 0)
        self.assertEqual(calls, [free_model])
        self.assertEqual(profile["model"], free_model)

    def test_selected_model_is_used_and_only_model_and_key_change(self):
        free_model = "nvidia/nemotron-3.5-lightning:free"
        selected_model = "deepseek/deepseek-v4.1-flash-1017"
        self.server["profiles"][setup.PROFILE]["model"] = free_model
        self.server_path.write_text(json.dumps(self.server), encoding="utf-8")
        client_before = self.client_path.read_bytes()
        calls = []

        def opener(request, timeout):
            calls.append(json.loads(request.data.decode("utf-8"))["model"])
            return FakeResponse(echo_payload())

        with mock.patch.object(setup.getpass, "getpass", return_value="sk-or-key"):
            with mock.patch.object(setup.urllib.request, "urlopen", side_effect=opener):
                with contextlib.redirect_stdout(io.StringIO()):
                    code = setup.main([
                        "--game-dir", str(self.game), "--test", "--model", selected_model,
                    ])
        current = json.loads(self.server_path.read_text(encoding="utf-8"))
        self.assertEqual(code, 0)
        self.assertEqual(calls, [selected_model])
        self.assertEqual(current["profiles"][setup.PROFILE]["model"], selected_model)
        self.assertEqual(current["profiles"][setup.PROFILE]["apiKey"], "sk-or-key")
        self.assertEqual(current["profiles"][setup.PROFILE]["extension"], {"preserve": True})
        self.assertEqual(current["child"], self.server["child"])
        self.assertEqual(current["extension"], self.server["extension"])
        self.assertEqual(self.client_path.read_bytes(), client_before)

    def test_model_id_rejects_urls_query_strings_and_overlong_values(self):
        for model in ("", "https://example.test/model", "org/model?x=1", "m" * 201):
            with self.subTest(model=model), self.assertRaises(ValueError):
                setup.validate_instance(self.game, model)

    def test_api_test_sends_exact_bounded_forced_echo_request_once(self):
        calls = []

        def opener(request, timeout):
            calls.append((request, timeout))
            return FakeResponse(echo_payload())

        self.assertTrue(setup.test_openrouter("sk-or-secret", setup.MODEL, opener=opener))
        self.assertEqual(len(calls), 1)
        request, timeout = calls[0]
        body = json.loads(request.data.decode("utf-8"))
        self.assertEqual(request.full_url, setup.ENDPOINT)
        self.assertEqual(request.get_method(), "POST")
        self.assertEqual(timeout, 20)
        self.assertEqual(request.get_header("Authorization"), "Bearer sk-or-secret")
        self.assertEqual(body["model"], setup.MODEL)
        self.assertEqual(body["max_tokens"], 128)
        self.assertEqual(body["tool_choice"], {"type": "function", "function": {"name": "echo"}})
        self.assertEqual(body["provider"]["require_parameters"], True)
        self.assertEqual(body["provider"]["data_collection"], "deny")
        self.assertFalse(body["provider"]["allow_fallbacks"])
        self.assertEqual(body["messages"][0]["content"], "Повтори дословно через echo: " + setup.ECHO_TEXT)

    def test_http_error_reports_only_status_not_body_or_credentials(self):
        def opener(_request, timeout):
            raise urllib.error.HTTPError(setup.ENDPOINT, 401, "unauthorized", {}, io.BytesIO(b"sk-or-secret payload"))

        with self.assertRaisesRegex(RuntimeError, "HTTP 401") as raised:
            setup.test_openrouter("sk-or-secret", setup.MODEL, opener=opener)
        self.assertNotIn("sk-or-secret", str(raised.exception))
        self.assertNotIn("payload", str(raised.exception))

    def test_oversized_response_is_rejected_without_parsing_or_printing(self):
        def opener(_request, timeout):
            return FakeResponse(b"x" * (setup.MAX_RESPONSE_BYTES + 1))

        with self.assertRaisesRegex(RuntimeError, "128 KiB"):
            setup.test_openrouter("sk-or-secret", setup.MODEL, opener=opener)

    def test_wrong_echo_result_is_rejected_without_leaking_response(self):
        def opener(_request, timeout):
            return FakeResponse(echo_payload("do not print this response"))

        with self.assertRaises(RuntimeError) as raised:
            setup.test_openrouter("sk-or-secret", setup.MODEL, opener=opener)
        self.assertNotIn("do not print this response", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
