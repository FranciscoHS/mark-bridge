# Mark voice-note transcription on the Mac

The phone app puts voice notes into your vault. This script, running on the Mac,
finds voice notes in `Mark/` with no text under them, transcribes them with
Whisper running locally, and writes the text below the audio.

## Setup (once)

```sh
brew install uv ffmpeg
cd mark-bridge/mac
uv run --script mark_transcribe.py setup "/path/to/your/vault"
uv run --script mark_transcribe.py run        # first run downloads the Whisper model (~1.6 GB)
uv run --script mark_transcribe.py install    # then run automatically every 5 minutes
```

- Apple Silicon uses `mlx-whisper` with `whisper-large-v3-turbo`; Intel Macs use `faster-whisper`.
  Set `MARK_WHISPER_MODEL` to use another model.
- Log: `~/Library/Logs/mark-transcribe.log`. Stop with `uninstall`.
- If the vault is in Documents, Desktop or iCloud Drive and the log shows "Operation not permitted",
  give `uv` access in System Settings › Privacy & Security › Files and Folders (or Full Disk Access).
- Audio changed in the last 30 seconds is skipped until the next run, so half-synced files aren't read.
