"""Apply the Tosha 0.506.0 dual-model profile to one stopped Friendai instance.

No downloads, provider calls or world edits. Python 3.10+, standard library only.
"""

import argparse
import copy
import datetime
import json
import os
from pathlib import Path
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
MOD_VERSION = "0.506.0-tosha.2"
CONFIGS = {"friendai-server.json": 32, "friendai-client.json": 11}


def merge(base, patch):
    result = copy.deepcopy(base)
    for key, value in patch.items():
        if isinstance(value, dict) and isinstance(result.get(key), dict):
            result[key] = merge(result[key], value)
        else:
            result[key] = copy.deepcopy(value)
    return result


def read_json(path):
    if path.stat().st_size > 8 * 1024 * 1024:
        raise ValueError("Configuration exceeds 8 MiB: " + path.name)
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(value, dict):
        raise ValueError("Configuration must be an object: " + path.name)
    return value


def verify_mod(game_dir):
    found = []
    for jar in (game_dir / "mods").glob("*.jar"):
        try:
            with zipfile.ZipFile(jar) as archive:
                metadata = json.loads(archive.read("fabric.mod.json"))
            if metadata.get("id") == "friendai":
                found.append(metadata.get("version"))
        except (KeyError, zipfile.BadZipFile):
            continue
    if found != [MOD_VERSION]:
        raise ValueError("Install exactly one Friendai " + MOD_VERSION + " jar first. No files changed.")


def atomic_write(path, data):
    handle, temporary = tempfile.mkstemp(prefix=path.name + ".", suffix=".tmp", dir=path.parent)
    try:
        with os.fdopen(handle, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def _existing_openrouter_key(existing):
    profiles = existing.get("profiles", {})
    if not isinstance(profiles, dict):
        return None
    for name in ("tosha-smart-work", "tosha-fast-chat", "kid-openrouter"):
        prof = profiles.get(name)
        if isinstance(prof, dict) and prof.get("provider") in (None, "openrouter"):
            key = prof.get("apiKey")
            if isinstance(key, str) and key.strip() and not key.startswith("env:"):
                return key
    for prof in profiles.values():
        if isinstance(prof, dict) and prof.get("provider") == "openrouter":
            key = prof.get("apiKey")
            if isinstance(key, str) and key.strip() and not key.startswith("env:"):
                return key
    return None


def _existing_gemini_key(existing):
    profiles = existing.get("profiles", {})
    if not isinstance(profiles, dict):
        return None
    for name in ("tosha-fast-chat", "tosha-gemini-free"):
        prof = profiles.get(name)
        if isinstance(prof, dict) and prof.get("provider") in ("openai_compat", "gemini"):
            key = prof.get("apiKey")
            if isinstance(key, str) and key.strip() and not key.startswith("env:"):
                return key
    for prof in profiles.values():
        if isinstance(prof, dict) and prof.get("provider") == "gemini":
            key = prof.get("apiKey")
            if isinstance(key, str) and key.strip() and not key.startswith("env:"):
                return key
    return None


def apply(game_dir):
    game_dir = game_dir.expanduser().resolve(strict=True)
    verify_mod(game_dir)
    config_dir = game_dir / "config"
    pending = []
    for name, version in CONFIGS.items():
        path = config_dir / name
        original = path.read_bytes() if path.exists() else None
        existing = read_json(path) if original is not None else {"version": version}
        if existing.get("version") != version:
            raise ValueError("Unsupported configuration version in " + name + ". No files changed.")
        patch = read_json(ROOT / "profile" / name)
        updated = merge(existing, patch)
        if name == "friendai-server.json":
            preserved_or_key = _existing_openrouter_key(existing)
            preserved_gemini_key = _existing_gemini_key(existing)
            new_profiles = updated.get("profiles", {})
            if isinstance(new_profiles, dict):
                for pname, prof in new_profiles.items():
                    if not isinstance(prof, dict):
                        continue
                    provider = prof.get("provider")
                    if preserved_or_key and provider == "openrouter":
                        if not prof.get("apiKey") or str(prof.get("apiKey", "")).startswith("env:") or pname in (
                            "tosha-smart-work",
                            "tosha-fast-chat",
                            "tosha-planner",
                            "tosha-flash",
                            "tosha-free",
                            "kid-openrouter",
                        ):
                            prof["apiKey"] = preserved_or_key
                    elif preserved_gemini_key and (
                        provider == "gemini"
                        or (provider == "openai_compat" and pname in ("tosha-fast-chat", "tosha-gemini-free"))
                    ):
                        prof["apiKey"] = preserved_gemini_key
            old_profiles = existing.get("profiles", {})
            new_profiles = updated.get("profiles", {})
            if isinstance(old_profiles, dict) and isinstance(new_profiles, dict):
                old_work = old_profiles.get("tosha-smart-work")
                new_work = new_profiles.get("tosha-smart-work")
                if isinstance(old_work, dict) and isinstance(new_work, dict):
                    old_model = old_work.get("model")
                    if isinstance(old_model, str) and old_model.strip():
                        new_work["model"] = copy.deepcopy(old_model)
        payload = (json.dumps(updated, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        pending.append((path, original, payload))

    config_dir.mkdir(exist_ok=True)
    suffix = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    for path, original, _ in pending:
        if original is not None:
            with path.with_name(path.name + ".before-tosha-" + suffix + ".bak").open("xb") as backup:
                backup.write(original)
    changed = []
    try:
        for path, original, payload in pending:
            atomic_write(path, payload)
            changed.append((path, original))
    except Exception:
        for path, original in reversed(changed):
            if original is None:
                path.unlink(missing_ok=True)
            else:
                atomic_write(path, original)
        raise
    vision_src = ROOT / "profile" / "tosha-vision.json"
    vision_dst = config_dir / "tosha-vision.json"
    if vision_src.is_file() and not vision_dst.exists():
        atomic_write(vision_dst, vision_src.read_bytes())
    jokes_src = ROOT / "profile" / "jokes.txt"
    jokes_dst = config_dir / "friendai" / "jokes.txt"
    if jokes_src.is_file() and not jokes_dst.exists():
        jokes_dst.parent.mkdir(parents=True, exist_ok=True)
        atomic_write(jokes_dst, jokes_src.read_bytes())
    return [path for path, _, _ in pending]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Apply the Tosha 0.506.0 profile; close Minecraft first.")
    parser.add_argument("--game-dir", type=Path, required=True)
    args = parser.parse_args()
    try:
        apply(args.game_dir)
    except (OSError, ValueError, zipfile.BadZipFile):
        print("Not installed. Check the folder, Friendai version, JSON format and config schema versions (32 / 11).")
        raise SystemExit(1)
    print("Tosha 0.506.0 dual-model profile installed. Original configs backed up.")
