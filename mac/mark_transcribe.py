#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# dependencies = [
#   "mlx-whisper>=0.4; platform_machine == 'arm64'",
#   "faster-whisper>=1.0; platform_machine != 'arm64'",
# ]
# ///
"""
Transcribe Mark voice notes in an Obsidian vault with Whisper running locally.

The Mark Bridge phone app puts voice notes in <vault>/Mark/YYYY-MM-DD.md as
`![[... voice N.ogg]]`. This finds the ones with no text under them yet,
transcribes the audio and writes the text right below the embed.

  mark_transcribe.py setup ~/path/to/vault   remember the vault (and check ffmpeg)
  mark_transcribe.py run                     transcribe whatever is pending, once
  mark_transcribe.py install                 run automatically every 5 minutes (launchd)
  mark_transcribe.py uninstall               stop running automatically
"""
from __future__ import annotations

import argparse
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

CONFIG = Path("~/.config/mark-bridge/config.json").expanduser()
LOG_FILE = Path("~/Library/Logs/mark-transcribe.log").expanduser()
PLIST = Path("~/Library/LaunchAgents/io.ffsilva.mark-transcribe.plist").expanduser()
LABEL = "io.ffsilva.mark-transcribe"

MODEL = os.environ.get("MARK_WHISPER_MODEL") or (
    "mlx-community/whisper-large-v3-turbo" if platform.machine() == "arm64" else "large-v3-turbo")

EMBED = re.compile(r"^!\[\[(.+\.ogg)\]\]$")
NO_SPEECH = "*(no speech recognised)*"
SETTLE_SECONDS = 30  # skip audio that changed very recently (may still be syncing)


def log(msg: str):
    print(f"{datetime.now():%Y-%m-%d %H:%M:%S}  {msg}", flush=True)


def load_config() -> dict:
    return json.loads(CONFIG.read_text()) if CONFIG.exists() else {}


def save_config(cfg: dict):
    CONFIG.parent.mkdir(parents=True, exist_ok=True)
    CONFIG.write_text(json.dumps(cfg, indent=2))


# --- Notes ---------------------------------------------------------------

def has_text_below(lines: list[str], i: int) -> bool:
    """True if a non-blank line follows line i before the next heading."""
    for line in lines[i + 1:]:
        s = line.strip()
        if s.startswith("#"):
            return False
        if s:
            return True
    return False


def pending(mark_dir: Path) -> list[tuple[Path, str]]:
    out = []
    for note in sorted(mark_dir.glob("*.md")):
        lines = note.read_text(encoding="utf-8").splitlines()
        for i, line in enumerate(lines):
            m = EMBED.match(line.strip())
            if m and not has_text_below(lines, i):
                out.append((note, m.group(1)))
    return out


def insert_text(note: Path, audio_name: str, text: str) -> bool:
    # Re-read right before writing, so we don't overwrite entries the phone just added.
    lines = note.read_text(encoding="utf-8").splitlines()
    for i, line in enumerate(lines):
        if line.strip() == f"![[{audio_name}]]" and not has_text_below(lines, i):
            lines[i + 1:i + 1] = ["", text]
            tmp = note.with_name(note.name + ".tmp")
            tmp.write_text("\n".join(lines) + "\n", encoding="utf-8")
            tmp.replace(note)
            return True
    return False


# --- Whisper -------------------------------------------------------------

_fw_model = None


def transcribe(path: Path, language: str) -> str:
    if platform.machine() == "arm64":
        import mlx_whisper
        r = mlx_whisper.transcribe(str(path), path_or_hf_repo=MODEL, language=language)
        return r["text"].strip()
    global _fw_model
    from faster_whisper import WhisperModel
    if _fw_model is None:
        _fw_model = WhisperModel(MODEL, device="cpu", compute_type="int8")
    segments, _ = _fw_model.transcribe(str(path), language=language)
    return " ".join(s.text.strip() for s in segments).strip()


def run(cfg: dict, transcriber=transcribe) -> int:
    vault = Path(cfg["vault"])
    mark_dir, att = vault / "Mark", vault / "Mark" / "attachments"
    if not mark_dir.is_dir():
        return 0
    done = 0
    for note, name in pending(mark_dir):
        audio = att / name
        if not audio.exists() or time.time() - audio.stat().st_mtime < SETTLE_SECONDS:
            continue  # not synced to this Mac yet, or still arriving
        log(f"Transcribing {name}")
        try:
            text = transcriber(audio, cfg.get("language", "en"))
        except Exception as e:
            log(f"Failed on {name}: {e}")
            if "ffmpeg" in str(e).lower() or isinstance(e, FileNotFoundError):
                log("Whisper needs ffmpeg to read audio: run `brew install ffmpeg`")
            break
        if insert_text(note, name, text or NO_SPEECH):
            done += 1
    if done:
        log(f"Transcribed {done} voice note(s)")
    return done


# --- launchd -------------------------------------------------------------

def install(every_min: int):
    uv = shutil.which("uv")
    if not uv:
        sys.exit("Install uv first: `brew install uv`")
    script = Path(__file__).resolve()
    path_env = ":".join(dict.fromkeys(
        [str(Path(uv).parent), "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin"]))
    PLIST.parent.mkdir(parents=True, exist_ok=True)
    LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
    PLIST.write_text(f"""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>{LABEL}</string>
  <key>ProgramArguments</key>
  <array>
    <string>{uv}</string><string>run</string><string>--script</string><string>{script}</string><string>run</string>
  </array>
  <key>StartInterval</key><integer>{every_min * 60}</integer>
  <key>RunAtLoad</key><true/>
  <key>EnvironmentVariables</key>
  <dict><key>PATH</key><string>{path_env}</string></dict>
  <key>StandardOutPath</key><string>{LOG_FILE}</string>
  <key>StandardErrorPath</key><string>{LOG_FILE}</string>
</dict>
</plist>
""")
    subprocess.run(["launchctl", "unload", str(PLIST)], capture_output=True)
    subprocess.run(["launchctl", "load", str(PLIST)], check=True)
    log(f"Installed: runs every {every_min} min. Log: {LOG_FILE}")


def uninstall():
    if PLIST.exists():
        subprocess.run(["launchctl", "unload", str(PLIST)], capture_output=True)
        PLIST.unlink()
    log("Uninstalled")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("setup", help="remember your vault folder")
    s.add_argument("vault")
    s.add_argument("--language", default="en", help="spoken language (default: en)")
    sub.add_parser("run", help="transcribe pending voice notes once")
    i = sub.add_parser("install", help="run automatically in the background")
    i.add_argument("--every", type=int, default=5, help="minutes between runs (default 5)")
    sub.add_parser("uninstall", help="stop running automatically")
    a = ap.parse_args()

    if a.cmd == "setup":
        v = Path(a.vault).expanduser().resolve()
        if not v.is_dir():
            sys.exit(f"Not a folder: {v}")
        save_config({"vault": str(v), "language": a.language})
        log(f"Vault: {v}")
        if platform.machine() == "arm64" and not shutil.which("ffmpeg"):
            log("Also run `brew install ffmpeg` (Whisper uses it to read the audio files)")
    elif a.cmd == "run":
        cfg = load_config()
        if "vault" not in cfg:
            sys.exit("Run `mark_transcribe.py setup /path/to/vault` first")
        run(cfg)
    elif a.cmd == "install":
        if "vault" not in load_config():
            sys.exit("Run `mark_transcribe.py setup /path/to/vault` first")
        install(a.every)
    elif a.cmd == "uninstall":
        uninstall()


if __name__ == "__main__":
    main()
