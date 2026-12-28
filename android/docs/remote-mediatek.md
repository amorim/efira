# Remote MediaTek Implementation

Efira can monitor a remote MediaTek cellular device (such as a 5G CPE or router) over Wi-Fi/LAN TCP without requiring root on the Android phone and without installing a custom daemon on the router.

Instead, Efira connects directly to the MediaTek modem's built-in diagnostic logger (`emdlogger1` in Wi-Fi/TCP mode, `md_save_mode=4`, default port `10001`), speaks the bidirectional `0x10EFCAAC` logging-agent protocol in pure Kotlin, and feeds the decoded ICD, Engineering Mode (EM), RACH, and over-the-air (OTA) signalling records into Efira's existing MediaTek decoders.

---

## Architecture Overview

```text
MediaTek Router / CPE (emdlogger1, md_save_mode=4)
  └── TCP :10001  (raw 0x10EFCAAC binary frame stream)
         │
         ▼
RemoteMtkClient            (background socket thread, reconnect backoff, handshake)
  └── MtkFrameParser       (thread-safe binary framing, ICD/EM/OTA/RTP/raw-DIAG buffers)
         │
         ▼
RemoteMediatekSource       (1 Hz poll loop → synthetic single-SIM RadioSnapshot)
  ├── MediatekSource.*     (reuses built-in NR/LTE/WCDMA/GSM/CDMA ICD & EM decoders)
  ├── MtkSignal / MtkRach  (OTA signalling & RACH events → ModemMonitor signal sink)
  └── DiagRecord.MEDIATEK  (optional raw DIAG recording)
         │
         ▼
ModemMonitor → Live Data / Map / Signalling UI
```

---

## Key Components

| File | Responsibility |
|---|---|
| `android/app/src/main/java/com/efira/app/remotemtk/RemoteMtkClient.kt` | Background TCP worker, reconnect backoff, `emdlogger1` agent handshake, and `MtkFrameParser` |
| `android/app/src/main/java/com/efira/app/remotemtk/RemoteMtkIds.kt` | Default sorted MediaTek filter tables (`EVENT_IDS`, `RECORD_IDS`, `OTA_IDS`) mirrored from `android/modemd/efira-mtkd-ids.h` |
| `android/app/src/main/java/com/efira/app/remotemtk/RemoteMediatekSource.kt` | Polls `MtkFrameParser`, invokes Efira's MediaTek decoders, and emits `Reading.Cells` + signalling/raw-DIAG callbacks |
| `android/app/src/main/java/com/efira/app/remotemodem/RemoteDevice.kt` | `RemoteDevice` model (`RemoteDeviceType.MEDIATEK`, default port `10001`) and `RemoteModemStatus.fromMtk(...)` adapter |
| `android/app/src/main/java/com/efira/app/remotemodem/RemoteModemSettings.kt` | Multi-device Settings UI and header device switcher (`RemoteDeviceSwitcher`) |
| `android/app/src/main/java/com/efira/app/modem/ModemMonitor.kt` | Routes telemetry, signalling, raw DIAG, and status flows to `remoteMediatek` when a MediaTek device is active |
| `android/app/src/test/java/com/efira/app/remotemtk/RemoteMtkClientTest.kt` | Unit tests for endpoint parsing, frame assembly/parsing, handshake requests, and record extraction |

---

## Wire Protocol & Handshake (`RemoteMtkClient.kt`)

### Framing
Outbound and inbound packets share MediaTek's `0x10EFCAAC` frame envelope (matching `android/modemd/efira-mtkd.c`):

- **Header (16 bytes, little-endian):**
  - `0..3`: Magic `0x10EFCAAC`
  - `4..7`: `payloadLen`
  - `8..11`: Flags (`0xA010` for outbound agent requests)
  - `12..15`: Header checksum `payloadLen ^ flags ^ 0x10EFCAAC`
- **Outbound agent requests (`buildRequestFrame`):**
  - 8-byte sync/marker record: `0x00000817` + `0xE5CFDBAC`
  - Record `0x12` header: `w0 = 0x12 | (total << 8)`, `w1 = (type << 16) | (seq << 8)`, `w2 = w0 + w1`, followed by the request payload.

### Startup Handshake
On every TCP connect (with `TCP_NODELAY` and a 256 KB receive buffer):

1. **Sync preamble:** Sends the 4-byte sync sequence `AC DB CF E5`.
2. **Version / identity query (`type = 1`, expects answer `2`):** Reads modem software string (e.g. `MOLY.NR15...`, bytes `20..83`), hardware string (e.g. `MT6890`, bytes `84..147`), and UPS value (bytes `148..149`). Retries up to 3 times.
3. **Filter programming (4 filter kinds):**
   - `kind = 3` (**trace**): all disabled (`IntArray(0)`) to cut unnecessary bandwidth.
   - `kind = 4` (**OTA**): enables `RemoteMtkIds.OTA_IDS`.
   - `kind = 0` (**event**): enables `RemoteMtkIds.EVENT_IDS`.
   - `kind = 1` (**record**): enables `RemoteMtkIds.RECORD_IDS`.
   - For each kind, Efira queries supported ID ranges with `type = 5` (expects `9`) and uploads per-range bitmaps with `type = 7` (expects `8`).
4. **Start logging (`type = 3`, payload `[0]`, expects `4`).**

If the TCP stream drops or cannot connect, `RemoteMtkClient` closes the socket, updates `RemoteMtkStatus` with the error message, and retries with exponential backoff (`1 s` up to `5 s`).

---

## Stream Parsing & Buffering (`MtkFrameParser`)

`MtkFrameParser` runs on the TCP reader thread while `RemoteMediatekSource` pulls snapshots from a coroutine on `Dispatchers.IO`:

- **Record reassembly:** Uses a 256 KB reassembly buffer (`RBUF_SIZE`), matching `efira-mtkd.c`.
- **Latest ICD & EM snapshots:** Keyed by `(type << 16) | code`. Multi-carrier LTE/NR ICD records (`0x7xxx`, `0x9xxx`) keep a per-carrier ring history (48 slots for `0x9009`, `0x900C`, `0x700A`; 16 slots for others) so secondary carriers are not overwritten between 1 Hz ticks.
- **Streamed rings:**
  - `recentRing` (1024 entries): streamed events/records such as RACH, RRC state, and SIP (`0x2000`, `0x7006`, `0x9006`, `0x7082`, `0x9082`, `0x7105`).
  - `otaRing` (512 entries): over-the-air signalling PDUs unwrapped from `0x15` / `0x14` trace records.
- **RTP tracking:** Tracks active RTP streams (SSRC, payload type, packet/byte counts, sequence wrap cycles) from record `0x2300`.
- **Raw DIAG capture:** When `rawDiagLevel() > 0`, buffers `[u8 kind][u8 0][i64 wallMs][u32 len][bytes]` chunks so Efira's raw log recorder works identically to local MediaTek devices.

---

## Integration with Efira (`RemoteMediatekSource` & `ModemMonitor`)

1. **Synthetic single-SIM isolation:** Instead of merging with the Android phone's `TelephonyManager` state, `RemoteMediatekSource.pollRound()` constructs a fresh `RadioSnapshot(source = SourceKind.MEDIATEK, sims = [SimRadio(slot = 0, ...)])` seeded only with `lastPrimary` when ICD records are present. This prevents the phone's own cellular modem from mixing into the remote router's data.
2. **Decoder reuse:** Passes the pulled ICD and EM records through `MediatekSource.withRecords(...)`, `seedLegacy(...)`, `withGsm(...)`, `withWcdma(...)`, `withCdma(...)`, and `MtkPlaces.fill(...)`.
3. **Signalling & RACH:** Drains `otaRing` and `recentRing` each tick, decodes OTA channels via `MtkSignal` and RACH events via `MtkRach`, and emits `QcLogRaw` items into `ModemMonitor`'s signalling sink (`onLogs`).
4. **Status & UI:** `ModemMonitor.remoteStatus` converts `RemoteMtkStatus` into the unified `RemoteModemStatus` (showing hardware/software, live throughput in B/s–MB/s, record count, and OTA count) for both **Settings → Remote Modems** and the top header device switcher.

---

## Capabilities & Scope

- **Supported:** Live Data (5G NR, LTE, WCDMA, GSM, CDMA, CA carriers, PHY metrics, RTP/VoLTE), Map cell tracking, L3/OTA signalling & RACH logs, Raw DIAG capture, multi-device switching.
- **Not applicable over `emdlogger1`:** Interactive modem control (Info/Forcing/EFS/NV/band locking) is not part of MediaTek's read-only `emdlogger1` stream.
