"""Offline, secret-safe checks for a Tosha 0.506.0 Friendai instance.

Python 3.10+, standard library only. This inspects files and configuration only;
it never contacts a provider, changes files, or prints configuration values.
"""

import argparse
import json
import os
from pathlib import Path
import re
import zipfile


MODS = {
    "friendai": "0.506.0-tosha.2",
    "fabric-api": "0.163.0+26.3",
    "yet_another_config_lib_v3": "3.9.7+26.3-fabric",
}
FORBIDDEN_LEGACY_MODS = ("tosha_local_actions",)
SERVER_SCHEMA = 32
CLIENT_SCHEMA = 11
WORK_PROFILE = "tosha-smart-work"
CHAT_PROFILE = "tosha-fast-chat"
PLANNER_PROFILE = "tosha-planner"
WORK_PROVIDER = "openrouter"
WORK_MODEL = "deepseek/deepseek-v4.1-flash-1214"
CHAT_PROVIDER = "openai_compat"
CHAT_MODEL = "gemini-3.1-flash-lite"
CHAT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
PLANNER_PROVIDER = "openrouter"
PLANNER_MODEL = "~deepseek/deepseek-pro-latest"
MODEL_ID = re.compile(r"[~A-Za-z0-9._:/-]{1,200}\Z")
STT_FILES = ("encoder.int8.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
TTS_VOICE_FILES = {
    "ru_RU-dmitri-medium": ("ru_RU-dmitri-medium.onnx", "tokens.txt", "espeak-ng-data/ru_dict"),
    "ru_RU-irina-medium": ("ru_RU-irina-medium.onnx", "tokens.txt", "espeak-ng-data/ru_dict"),
}
TTS_FILES = TTS_VOICE_FILES["ru_RU-dmitri-medium"]


def _json_object(path):
    if path.stat().st_size > 8 * 1024 * 1024:
        raise ValueError("too large")
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(value, dict):
        raise ValueError("not an object")
    return value


def _mod_metadata(game_dir):
    found = {}
    mods_dir = game_dir / "mods"
    if not mods_dir.is_dir():
        return found
    for jar in mods_dir.glob("*.jar"):
        try:
            with zipfile.ZipFile(jar) as archive:
                metadata = json.loads(archive.read("fabric.mod.json"))
            if isinstance(metadata, dict) and isinstance(metadata.get("id"), str):
                found.setdefault(metadata["id"], []).append(metadata.get("version"))
        except (KeyError, OSError, RuntimeError, ValueError, zipfile.BadZipFile):
            continue
    return found


def _key_present(value):
    if not isinstance(value, str) or not value.strip():
        return False
    if value.startswith("env:"):
        name = value[4:]
        return bool(name and os.environ.get(name, ""))
    return True


def _valid_profile(profiles, name, expected_provider=None, expected_model=None, expected_base_url=None):
    if not isinstance(profiles, dict):
        return False
    profile = profiles.get(name)
    if not isinstance(profile, dict):
        return False
    provider = profile.get("provider")
    if not isinstance(provider, str) or not provider.strip():
        return False
    if expected_provider is not None and provider != expected_provider:
        return False
    model = profile.get("model")
    if not isinstance(model, str) or MODEL_ID.fullmatch(model) is None:
        return False
    if expected_model is not None and model != expected_model:
        return False
    if expected_base_url is not None:
        base_url = profile.get("baseUrl")
        if not isinstance(base_url, str) or base_url.rstrip("/") != expected_base_url.rstrip("/"):
            return False
    return True


def check_install(game_dir):
    """Return stable status rows; details intentionally contain no config data."""
    game_dir = Path(game_dir).expanduser()
    rows = []

    def add(name, ok, detail):
        rows.append({"check": name, "ok": bool(ok), "detail": detail})

    try:
        game_dir = game_dir.resolve(strict=True)
        is_dir = game_dir.is_dir()
    except OSError:
        is_dir = False
    add("instance", is_dir, "Instance folder found" if is_dir else "Instance folder is missing")
    if not is_dir:
        return rows

    mods = _mod_metadata(game_dir)
    for mod_id, expected in MODS.items():
        versions = mods.get(mod_id, [])
        ok = versions == [expected]
        add("mod:" + mod_id, ok, "Expected version found" if ok else "Missing, duplicate, or wrong version")
    legacy_present = any(mod_id in mods for mod_id in FORBIDDEN_LEGACY_MODS)
    add(
        "mod:no-legacy-addon",
        not legacy_present,
        "No conflicting legacy tosha_local_actions jar"
        if not legacy_present
        else "Remove legacy tosha-local-actions jar from mods/",
    )

    config = game_dir / "config"
    try:
        server = _json_object(config / "friendai-server.json")
    except (OSError, ValueError, json.JSONDecodeError):
        server = None
    try:
        client = _json_object(config / "friendai-client.json")
    except (OSError, ValueError, json.JSONDecodeError):
        client = None

    add(
        "config:server-schema",
        bool(server and server.get("version") == SERVER_SCHEMA),
        f"Schema {SERVER_SCHEMA} found"
        if server and server.get("version") == SERVER_SCHEMA
        else "Missing, invalid, or unsupported",
    )
    add(
        "config:client-schema",
        bool(client and client.get("version") == CLIENT_SCHEMA),
        f"Schema {CLIENT_SCHEMA} found"
        if client and client.get("version") == CLIENT_SCHEMA
        else "Missing, invalid, or unsupported",
    )

    profiles = server.get("profiles") if server else None
    active = server.get("activeProfile") if server else None
    agent = server.get("agent") if server and isinstance(server.get("agent"), dict) else {}
    chat_name = agent.get("chatProfile")
    planner_name = agent.get("planner")

    add(
        "profile:active",
        active == WORK_PROFILE and _valid_profile(profiles, WORK_PROFILE, WORK_PROVIDER),
        f"{WORK_PROFILE} is active"
        if active == WORK_PROFILE and _valid_profile(profiles, WORK_PROFILE, WORK_PROVIDER)
        else f"Select the {WORK_PROFILE} profile",
    )
    add(
        "profile:fast-chat",
        chat_name == CHAT_PROFILE and _valid_profile(profiles, CHAT_PROFILE, CHAT_PROVIDER),
        f"{CHAT_PROFILE} is configured for fast voice chat"
        if chat_name == CHAT_PROFILE and _valid_profile(profiles, CHAT_PROFILE, CHAT_PROVIDER)
        else f"Configure agent.chatProfile as {CHAT_PROFILE}",
    )
    add(
        "profile:planner",
        planner_name == PLANNER_PROFILE and _valid_profile(profiles, PLANNER_PROFILE, PLANNER_PROVIDER),
        f"{PLANNER_PROFILE} is configured for complex planning"
        if planner_name == PLANNER_PROFILE and _valid_profile(profiles, PLANNER_PROFILE, PLANNER_PROVIDER)
        else f"Configure agent.planner as {PLANNER_PROFILE}",
    )
    model_ok = (
        _valid_profile(profiles, WORK_PROFILE, WORK_PROVIDER, WORK_MODEL)
        and _valid_profile(profiles, CHAT_PROFILE, CHAT_PROVIDER, CHAT_MODEL, CHAT_BASE_URL)
        and _valid_profile(profiles, PLANNER_PROFILE, PLANNER_PROVIDER, PLANNER_MODEL)
    )
    add(
        "profile:models",
        model_ok,
        "Configured hybrid Gemini + OpenRouter setup found"
        if model_ok
        else "One or more hybrid profile settings differ from expected defaults",
    )
    keys_ok = isinstance(profiles, dict) and all(
        isinstance(profiles.get(name), dict) and _key_present(profiles[name].get("apiKey"))
        for name in (WORK_PROFILE, CHAT_PROFILE, PLANNER_PROFILE)
    )
    add(
        "profile:api-key",
        keys_ok,
        "Key is present on active, chat and planner profiles"
        if keys_ok
        else "Key is missing on one or more profiles (or referenced env var is unset)",
    )

    voice = client.get("voice") if client else None
    stt = voice.get("stt") if isinstance(voice, dict) else None
    tts = voice.get("tts") if isinstance(voice, dict) else None
    wake = voice.get("wake") if isinstance(voice, dict) else None
    stt_local = stt.get("local") if isinstance(stt, dict) else None
    tts_local = tts.get("local") if isinstance(tts, dict) else None
    stt_ok = (
        isinstance(stt, dict)
        and stt.get("enabled") is True
        and stt.get("provider") == "local"
        and isinstance(stt_local, dict)
        and stt_local.get("model") == "gigaam-v3"
    )
    selected_tts_voice = tts_local.get("voice") if isinstance(tts_local, dict) else None
    tts_ok = (
        isinstance(tts, dict)
        and tts.get("enabled") is True
        and tts.get("provider") == "local"
        and selected_tts_voice in TTS_VOICE_FILES
    )
    wake_ok = isinstance(wake, dict) and wake.get("enabled") is True and wake.get("phrase") == "Тоша"
    add(
        "voice:stt-config",
        stt_ok,
        "Local GigaAM v3 speech recognition selected"
        if stt_ok
        else "Local GigaAM v3 speech recognition is not enabled",
    )
    add(
        "voice:tts-config",
        tts_ok,
        f"Local voice '{selected_tts_voice}' selected"
        if tts_ok
        else "Local Russian voice (Dmitri or Irina) is not enabled",
    )
    add(
        "voice:wake-config",
        wake_ok,
        "Russian wake word 'Тоша' enabled" if wake_ok else "Russian wake word 'Тоша' is not enabled",
    )

    model_root = game_dir / "friendai" / "models"
    tts_check_voice = selected_tts_voice if selected_tts_voice in TTS_VOICE_FILES else "ru_RU-dmitri-medium"
    for label, folder, required in (
        ("voice:stt-files", model_root / "stt" / "gigaam-v3", STT_FILES),
        ("voice:tts-files", model_root / "tts" / tts_check_voice, TTS_VOICE_FILES[tts_check_voice]),
    ):
        complete = all((folder / rel).is_file() and (folder / rel).stat().st_size > 0 for rel in required)
        add(
            label,
            complete,
            "Required local voice files found"
            if complete
            else "One or more required local voice files are missing or empty",
        )
    return rows


def main(argv=None):
    parser = argparse.ArgumentParser(description="Offline, secret-safe Tosha 0.506.0 installation check")
    parser.add_argument("--game-dir", type=Path, default=Path(__file__).resolve().parent / "instance")
    args = parser.parse_args(argv)
    rows = check_install(args.game_dir)
    failed = False
    for row in rows:
        print(("OK" if row["ok"] else "FIX") + "  " + row["check"] + " — " + row["detail"])
        failed |= not row["ok"]
    if not failed:
        print("\nOffline checks passed. Minecraft/Fabric/Java launcher versions and live audio/API still need a manual run.")
    else:
        print("\nSome offline checks need attention. No files were changed and no network request was made.")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
