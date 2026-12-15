# Mark II smart bookmark: BLE protocol (confirmed 2026-12-15)

## Connection
- Advertises as "MARK". No bonding needed. Request MTU 247 (device accepts 240).
- Service 0xEE01. Write commands to 0xEE02 (Write No Response). Enable notifications on 0xEE03 (all replies and data).
- Disconnects after ~2 min idle. Device clock is never set by us (still ~4 months behind real time).

## Message format
- Byte 0 = class: 01 scan, 02 voice note, 03 device, 04 status. Byte 1 = operation. Multi-byte numbers little-endian.
- Commands: class, op, item id (u32). Short forms like `01-01` also work.

## Commands (phone -> device)
| Command | Meaning | Reply |
|---|---|---|
| `01-01` | Oldest unsynced scan header | 34-byte scan record |
| `01-03` + id | Download scan | `01-03-00-00-FF-FF`, then `01-02` data packets |
| `01-04` + id | Confirm/remove scan (queue moves on) | `01-04-00-00` |
| `01-05` + id | Unknown (accepted) | `01-05-00-00` |
| `02-01` | Oldest unsynced voice note header | 34-byte voice record |
| `02-03` + id | Download voice note | `02-03-00-00-FF-FF`, then `02-02` data packets |
| `02-04` + id | Confirm/remove voice note | `02-04-00-00` |
| `03-01` | Device info | MAC (reversed), versions?, "WTMark1", "260010108" |
| `03-02` | Some fixed state | always `03-02-01-01` |
Unknown commands are ignored or answered with device info. `03-03`..`03-06` gave no reply. Avoid `03-07`+ and classes >= 05 (possible firmware-update commands).

## Spontaneous messages (device -> phone)
- New scan/voice note: the same 34-byte record, flag byte = 01.
- `04-02-XX-01-01`: battery %, XX = percent.

## Item records (34 bytes)
- Scan: `01-01`, id u32, size u32, width u16 (grows with scan length; 140 = empty scan), height u16 (108), `01-0A`, unix time u32, packet count u16, CRC32 of the file u32, flag (01 live, 00 from backlog), 7 zero bytes.
- Voice: `02-01`, id u32, size u32, duration ms u32, unix time u32, `03-10-00-10-01-18-00` (format?), packet count u16, CRC32 of the file u32, flag, 2 zero bytes.
- Scans and voice notes have separate id counters.

## Data packets
- `cls-02`, item id u32, packet index u16, packet count u16, payload length u16, payload.
- Payloads concatenated = the file; total = size in the record.
- Scan file: greyscale JPEG, 108 px tall, width grows with scan length. It is a strip of overlapping camera frames, each turned 90 degrees (rotate 90 degrees counter-clockwise to read). The app is expected to stitch the frames and run OCR.
- Voice file: Ogg Opus, mono, 48 kHz playback (16 kHz input). Plays correctly.

## Sync loop (for the app)
connect -> notifications on -> MTU 247 -> `01-01` / `02-01` -> `x-03` id -> collect packets -> save -> `x-04` id -> repeat until no more items.
