# Mark Bridge

An Android app that syncs a Mark II smart bookmark (thinkwithmark.com) straight into an Obsidian vault, without the official iOS app.

- Pulls every waiting voice note and scan off the Mark over Bluetooth, checks each file's CRC, saves it, then confirms it so the Mark removes it from its queue.
- Voice notes are saved as `.ogg` (Opus) and play inside Obsidian. After each sync they are transcribed with Android's own speech recognizer (Android 13+, on-device when available), and the text goes under the audio in the note.
- Scans are saved as `.jpg`, rotated so the text reads normally. (The Mark stores a scan as a strip of overlapping camera frames; turning that into text is not done yet.)
- One note per day: `<vault>/Mark/YYYY-MM-DD.md`, with files in `<vault>/Mark/attachments/`.

## Use
1. Install `MarkBridge.apk` from the "latest" release.
2. Open the app, tap **Choose Obsidian vault folder** and pick your vault's folder.
3. Tap **Sync now** (it also syncs every time you open the app). Press a button on the Mark first if it's asleep.

## Notes
- The Mark's clock is never set, so its timestamps are off by months. The app corrects this once it sees a capture announced live (make a voice note or scan while the app is syncing). Until then, entries are stamped with the sync time and marked "(approx.)".
- Scans 140 px wide or less are empty captures (scanner not on the page) and are skipped.

## Protocol
See `PROTOCOL.md`.
