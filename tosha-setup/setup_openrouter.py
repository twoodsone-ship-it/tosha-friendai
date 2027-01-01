"""Store and optionally verify the child profile's OpenRouter key.

Python 3.10+, standard library only. The API test runs only with --test; its price is determined by the explicitly selected model.
"""

import argparse
import datetime
import getpass
import json
import os
from pathlib import Path
import re
import stat
import tempfile
import urllib.error
import urllib.request
import zipfile

MOD_VERSION = "0.506.0-tosha.2"
SERVER_SCHEMA = 32
CLIENT_SCHEMA = 11
PROFILE = "tosha-smart-work"
MODEL = "deepseek/deepseek-v4.1-flash-1214"
MODEL_ID = re.compile(r"[~A-Za-z0-9._:/-]{1,200}\Z")
ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
TIMEOUT_SEC = 20
MAX_RESPONSE_BYTES = 128 * 1024
ECHO_TEXT = "Привет, Тоша!"


def read_json(path):
    if path.stat().st_size > 8 * 1024 * 1024:
        raise ValueError("Configuration exceeds 8 MiB")
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(value, dict):
        raise ValueError("Configuration must be an object")
    return value


def verify_mod(game_dir):
    found = []
    mods_dir = game_dir / "mods"
    if not mods_dir.is_dir():
        raise ValueError("The instance has no mods folder")
    for jar in mods_dir.glob("*.jar"):
        try:
            with zipfile.ZipFile(jar) as archive:
                metadata = json.loads(archive.read("fabric.mod.json"))
            if isinstance(metadata, dict) and metadata.get("id") == "friendai":
                found.append(metadata.get("version"))
        except (KeyError, OSError, RuntimeError, ValueError, zipfile.BadZipFile):
            continue
    if found != [MOD_VERSION]:
        raise ValueError("Install exactly one Friendai " + MOD_VERSION + " jar first")


def valid_model_id(value):
    return (
        isinstance(value, str)
        and MODEL_ID.fullmatch(value) is not None
        and "://" not in value
        and not value.startswith("/")
        and not value.endswith("/")
    )


def _profile_for_setup(server, selected_model=None):
    if server.get("activeProfile") != PROFILE:
        raise ValueError("The active profile is not kid-openrouter")
    profiles = server.get("profiles")
    profile = profiles.get(PROFILE) if isinstance(profiles, dict) else None
    if not isinstance(profile, dict):
        raise ValueError("The kid-openrouter profile is missing")
    if profile.get("provider") != "openrouter" or not valid_model_id(profile.get("model")):
        raise ValueError("The kid-openrouter provider or model is invalid")
    if selected_model is not None and not valid_model_id(selected_model):
        raise ValueError("The selected model ID is invalid")
    return profile, selected_model if selected_model is not None else profile["model"]


def validate_instance(game_dir, selected_model=None):
    game_dir = Path(game_dir).expanduser().resolve(strict=True)
    if not game_dir.is_dir():
        raise ValueError("Instance path must be a directory")
    verify_mod(game_dir)
    config_dir = game_dir / "config"
    server_path = config_dir / "friendai-server.json"
    client_path = config_dir / "friendai-client.json"
    if not server_path.is_file() or not client_path.is_file():
        raise ValueError("Both Friendai configuration files are required")
    server_bytes = server_path.read_bytes()
    if len(server_bytes) > 8 * 1024 * 1024:
        raise ValueError("Configuration exceeds 8 MiB")
    server = json.loads(server_bytes.decode("utf-8-sig"))
    if not isinstance(server, dict):
        raise ValueError("Configuration must be an object")
    client = read_json(client_path)
    if server.get("version") != SERVER_SCHEMA or client.get("version") != CLIENT_SCHEMA:
        raise ValueError("Unsupported Friendai configuration schema")
    profile, model = _profile_for_setup(server, selected_model)
    return game_dir, server_path, server, profile, server_bytes, model


def _key_available(api_key):
    if not isinstance(api_key, str) or not api_key:
        return False
    if api_key.startswith("env:"):
        return bool(os.environ.get(api_key[4:], ""))
    return True


def selfcheck_report(game_dir, selected_model=None):
    try:
        _, _, _, profile, _, model = validate_instance(game_dir, selected_model)
        return {
            "ok": True,
            "friendai_version": MOD_VERSION,
            "server_schema": SERVER_SCHEMA,
            "client_schema": CLIENT_SCHEMA,
            "profile": PROFILE,
            "model": model,
            "api_key_available": _key_available(profile.get("apiKey")),
        }
    except (OSError, ValueError, zipfile.BadZipFile):
        return {"ok": False, "error": "instance validation failed"}


def atomic_write(path, data):
    original_mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else 0o600
    handle, temporary = tempfile.mkstemp(prefix=path.name + ".", suffix=".tmp", dir=path.parent)
    try:
        os.chmod(temporary, original_mode)
        with os.fdopen(handle, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def store_api_key(game_dir, api_key, model=None):
    if not isinstance(api_key, str) or not api_key or api_key.strip() != api_key:
        raise ValueError("The API key is empty or contains surrounding whitespace")
    if any(ord(char) < 32 or ord(char) == 127 for char in api_key):
        raise ValueError("The API key contains invalid characters")
    _, server_path, server, profile, original, selected_model = validate_instance(game_dir, model)
    # Mutate only the API key and an explicitly selected model; other fields survive.
    profile["apiKey"] = api_key
    if model is not None:
        profile["model"] = selected_model
    payload = (json.dumps(server, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    suffix = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    backup = server_path.with_name(server_path.name + ".before-openrouter-" + suffix + ".bak")
    with backup.open("xb") as stream:
        stream.write(original)
        stream.flush()
        os.fsync(stream.fileno())
    if server_path.read_bytes() != original:
        raise OSError("Configuration changed during key setup")
    atomic_write(server_path, payload)
    return backup


def request_body(model):
    return {
        "model": model,
        "messages": [{"role": "user", "content": "Повтори дословно через echo: " + ECHO_TEXT}],
        "max_tokens": 128,
        "stream": False,
        "tools": [
            {
                "type": "function",
                "function": {
                    "name": "echo",
                    "description": "Echo the supplied Russian text without changing it.",
                    "parameters": {
                        "type": "object",
                        "properties": {"text": {"type": "string"}},
                        "required": ["text"],
                        "additionalProperties": False,
                    },
                },
            }
        ],
        "tool_choice": {"type": "function", "function": {"name": "echo"}},
        "provider": {
            "require_parameters": True,
            "data_collection": "deny",
            "allow_fallbacks": False,
        },
    }


def test_openrouter(api_key, model, opener=None):
    if not isinstance(api_key, str) or not api_key:
        raise ValueError("An OpenRouter API key is required")
    if not valid_model_id(model):
        raise ValueError("The selected model ID is invalid")
    if opener is None:
        opener = urllib.request.urlopen
    request = urllib.request.Request(
        ENDPOINT,
        data=json.dumps(request_body(model), ensure_ascii=False).encode("utf-8"),
        headers={"Authorization": "Bearer " + api_key, "Content-Type": "application/json"},
        method="POST",
    )
    try:
        response = opener(request, timeout=TIMEOUT_SEC)
        with response:
            raw = response.read(MAX_RESPONSE_BYTES + 1)
    except urllib.error.HTTPError as error:
        raise RuntimeError("OpenRouter request failed with HTTP " + str(error.code) + "; response omitted") from None
    except (urllib.error.URLError, TimeoutError, OSError):
        raise RuntimeError("OpenRouter request failed before a response; details omitted") from None
    if len(raw) > MAX_RESPONSE_BYTES:
        raise RuntimeError("OpenRouter response exceeded the 128 KiB limit; response omitted")
    try:
        result = json.loads(raw.decode("utf-8"))
        message = result["choices"][0]["message"]
        calls = message["tool_calls"]
        call = next(item for item in calls if item["function"]["name"] == "echo")
        arguments = call["function"]["arguments"]
        if isinstance(arguments, str):
            arguments = json.loads(arguments)
        if arguments.get("text") != ECHO_TEXT:
            raise ValueError
    except (UnicodeError, ValueError, KeyError, IndexError, TypeError, StopIteration):
        raise RuntimeError("OpenRouter did not return the expected forced echo tool result; response omitted") from None
    return True


def main(argv=None):
    parser = argparse.ArgumentParser(description="Set the kid-openrouter API key for a stopped Friendai instance.")
    parser.add_argument("--game-dir", type=Path, required=True)
    parser.add_argument("--model", help="OpenRouter model ID (1-200 letters, digits, dot, underscore, colon, slash or hyphen)")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--test", action="store_true", help="Run one small forced-tool request before saving (paid models incur charges)")
    mode.add_argument("--selfcheck-json", action="store_true", help="Print a secret-free instance status report")
    args = parser.parse_args(argv)
    if args.selfcheck_json:
        report = selfcheck_report(args.game_dir, args.model)
        print(json.dumps(report, ensure_ascii=False, sort_keys=True))
        return 0 if report["ok"] else 1
    try:
        _, _, _, _, _, model = validate_instance(args.game_dir, args.model)
        api_key = getpass.getpass("OpenRouter API key (input hidden): ")
        if args.test:
            test_openrouter(api_key, model)
        backup = store_api_key(args.game_dir, api_key, args.model)
    except (OSError, RuntimeError, ValueError, zipfile.BadZipFile):
        print("OpenRouter setup failed. Check the instance, configuration and key; sensitive details were omitted.")
        return 1
    print("OpenRouter key saved for kid-openrouter. Original server config backed up.")
    print("Backup file: " + backup.name)
    if args.test:
        print("The forced echo tool test succeeded for " + model + ". Response text was not displayed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
