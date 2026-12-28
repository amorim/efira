# Remote Snapdragon (Qualcomm) Implementation

Efira supports monitoring and controlling rooted Qualcomm/Snapdragon Linux devices (such as cellular hotspots, routers, and modems based on MDM9650, SDX20, SDX55, SDX62, SDX75, etc.) over Wi-Fi/LAN TCP.

Rather than streaming raw, high-bandwidth DIAG frames over the network, Efira runs its own compact C helper (`efira-diagd` with `efira-qmid` embedded) directly on the modem/hotspot as a standalone static Linux binary. The helper filters, aggregates, and summarizes DIAG logs locally on the device and exposes both **DIAG** and **QMI** over a single newline-delimited JSON TCP port (default `43555`).

---

## Architecture Overview

```text
Rooted Qualcomm Hotspot / Router (Linux armv7 / arm64)
  ├── /dev/diag  (or diag-router / QRTR)  ──▶ DIAG memory-device session (stats, L3, CA, EFS, NV, raw DIAG)
  ├── AF_QIPCRTR / AF_MSM_IPC             ──▶ Embedded efira-qmid (NAS, DMS, UIM, IMS, MBN, locks, scans)
  └── efira-diagd -tcp 43555              ──▶ Accepts up to 6 concurrent TCP clients (JSON-lines)
                                                    │
                    ┌───────────────────────────────┴───────────────────────────────┐
                    ▼ (TCP conn #1: DIAG)                                           ▼ (TCP conn #2: QMI)
             TcpHelperLink (diagLink)                                        TcpHelperLink (qmiLink)
                    └───────────────────────────────┬───────────────────────────────┘
                                                    ▼
                                          RemoteQualcommSource
                                                    │
                            ┌───────────────────────┴───────────────────────┐
                            ▼ ("qmi": true — full mode)                     ▼ ("qmi": false — fallback)
                 QualcommSource(remote = true)                      DIAG-only polling loop
                 ├── Live Data & Map                                (stats, l3, combos, 0xB0C2,
                 ├── Info (DMS, SIM, IMS, CA, MBN, EFS, NV)          plus EFS/NV commands)
                 └── Forcing (RAT, Band, Cell, PLMN locks & scans)
```

---

## Part 1: On-Device Helper (`android/modemd/`)

### 1. TCP Socket Support (`efira_socket.h`)
Added TCP helpers beside the existing abstract Unix socket helpers:
- `helper_listen_tcp(spec, backlog)`: parses `<port>` (binds `0.0.0.0`) or `<ip>:<port>` (binds a specific interface), enables `SO_REUSEADDR`.
- `helper_accept_tcp(listener)`: accepts connections with `SOCK_CLOEXEC`, `TCP_NODELAY`, and `SO_KEEPALIVE`.

### 2. Multi-Client TCP Mode & Embedded QMI (`efira-diagd.c`, `efira-qmid.c`)
- **CLI mode:** `efira-diagd -tcp <[ip:]port> [-md external|auto|<processor>|off]`.
- **No idle exit in TCP mode:** The local Android `WATCHDOG_MS` (15 s) inactivity timeout is skipped when `-tcp` is set so the daemon stays running on the hotspot between app reconnects.
- **Concurrent clients (`TCP_CLIENTS = 6`):** In local Unix mode only one client is held at a time; in TCP mode the poll loop keeps up to 6 simultaneous connections so Efira can hold its QMI link and DIAG link open side by side (and handle Info/Forcing requests concurrently). If all 6 slots are full, the oldest slot is evicted.
- **Embedded QMI (`-DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED`):**
  - `efira-qmid.c` is compiled into the same binary without its `main()`, exposing `efira_qmi_init()`, `efira_qmi_available()`, `efira_qmi_answer()`, `efira_qmi_turn()`, and `efira_qmi_shutdown()`.
  - `efira-diagd.c` routes `"qmi"`, `"later"`, `"taken"`, `"drop"`, and `"close"` JSON commands directly to `efira_qmi_answer()` and ticks long-running jobs (such as network scans) via `efira_qmi_turn()`.
  - Supports both modern **QRTR** (`AF_QIPCRTR`) and legacy **MSM IPC Router** (`AF_MSM_IPC`, used on older targets like MDM9650 / Nighthawk M1).
- **Handshake metadata (`init_host_info`):** At startup, `efira-diagd` reads `uname()` (`nodename`, `release`, `machine`) and `/proc/cpuinfo` (`Hardware`) once. Answering `{"cmd":"version"}` returns:
  ```json
  {"ok":true,"version":"efira-147","qmi":true,"host":"mdm9650","kernel":"3.18.44 armv7l","hardware":"Qualcomm Technologies, Inc MDM9650"}
  ```
- **No `libdiag.so` dependency (`-DEFIRA_NO_LIBDIAG`):** Standalone Linux builds skip `dlopen("libdiag.so")` and talk directly to `/dev/diag` (or `diag-router` / QRTR) in memory-device mode (`diag_md.h`).
- **Clean shutdown:** On `SIGTERM` / `SIGINT`, `efira-diagd` shuts down QMI clients, exits the MD reader child, and restores `/dev/diag` back to USB mode before closing sockets.

### 3. Static Cross-Compilation (`android/modemd/build-remote.sh`)
Builds zero-dependency static Linux binaries using standard GNU cross-compilers:
- `efira-diagd-linux-armv7` via `arm-linux-gnueabi-gcc ... -DEFIRA_NO_LIBDIAG -DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED -static`
- `efira-diagd-linux-arm64` via `aarch64-linux-gnu-gcc ... -DEFIRA_NO_LIBDIAG -DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED -static`

---

## Part 2: Android App (`android/app/`)

### Key Files

| File | Responsibility |
|---|---|
| `android/app/src/main/java/com/efira/app/remotemodem/TcpHelperLink.kt` | `HelperLink` implementation over TCP JSON-lines (`ensure`, `request`, `requestLine`, `requestBytes`), handshake metadata, byte counter |
| `android/app/src/main/java/com/efira/app/remotemodem/RemoteQualcommSource.kt` | Manages dual TCP links (DIAG + QMI), reconnect backoff, full `QualcommSource` delegation or DIAG-only fallback, live rate/status tracking |
| `android/app/src/main/java/com/efira/app/modem/qc/QualcommSource.kt` | Accepts injected `qmiLink`, `diagLink`, and `remote = true` flag; disables local-phone-only hooks when remote |
| `android/app/src/main/java/com/efira/app/modem/qc/HelperLink.kt` | Shared transport abstraction implemented by both `RootHelper` (local Unix socket) and `TcpHelperLink` (remote TCP) |
| `android/app/src/main/java/com/efira/app/remotemodem/RemoteDevice.kt` | Persistent `RemoteDevice` list model (`QUALCOMM` default port `43555`, `MEDIATEK` default port `10001`) and unified `RemoteModemStatus` |
| `android/app/src/main/java/com/efira/app/remotemodem/RemoteModemSettings.kt` | **Settings → Remote Modems** CRUD UI and reusable top-bar `RemoteDeviceSwitcher` dropdown pill |
| `android/app/src/main/java/com/efira/app/modem/ModemMonitor.kt` | Routes Live Data, Info, Forcing, EFS, NV, MBN, scans, and `activeFamily()` to `remoteQualcomm.activeSource` when active |
| `android/app/src/main/java/com/efira/app/ui/modem/{ModemScreen,ModemMapPage,ModemPages,CapsPage,CapsParts,CapsEfs,CapsEfsSnapshots,ForcingPage}.kt` | Renders the header device switcher across all modem tabs and hides local-phone Android/root info when viewing a remote modem |
| `android/app/src/test/java/com/efira/app/remotemodem/RemoteQualcommSourceTest.kt` | Unit tests covering TCP handshake, DIAG polling, reconnect handling, and `RemoteDevice` serialization |

### Connection & Dual-Mode Operation (`TcpHelperLink` + `RemoteQualcommSource`)
1. When a Qualcomm `RemoteDevice` is selected, `RemoteQualcommSource.readings(host, port)` opens two `TcpHelperLink` instances (`diagLink` and `qmiLink`) pointing to `host:port`.
2. `diagLink.ensure()` connects (4 s connect timeout, 5 s read timeout, `TCP_NODELAY`, `SO_KEEPALIVE`) and sends `{"cmd":"version"}`.
3. Based on the handshake's `"qmi"` flag:
   - **`"qmi": true` (Full Mode):** Instantiates `QualcommSource(context, rawDiag, qmiLink, diagLink, remote = true)` and collects `qc.readings(intervalMs)`. This reuses the entire Qualcomm stack — **Live Data, Map, Signalling, Info (DMS, SIM, IMS, CA combos, MBN, EFS, NV), and Forcing (RAT/band/cell/PLMN locks, network scans)**.
   - **`"qmi": false` (DIAG-Only Fallback):** Closes `qmiLink` and runs a lightweight DIAG polling loop (`stats`, `l3`, `combos`, and `0xB0C2` cell info) while still exposing EFS/NV/DIAG commands via `activeSource`.
4. **Non-destructive disconnect:** `TcpHelperLink.stop()` only closes the client TCP socket and never sends `"stop"` to the remote daemon, so the helper stays alive on the hotspot ready for reconnection.
5. **Auto-reconnect:** Any socket error updates `RemoteModemStatus` with the error text, emits an empty reading, and retries with exponential backoff (`1 s` → `5 s`).

### Isolating Remote Modem Info from the Local Phone
Several guards ensure the Android phone's own baseband/system properties do not leak into the remote modem's screens when `remote = true`:
- **`QualcommSource`:**
  - Skips local `rf_front_end` `SharedPreferences` caching for the GNSS transceiver lookup (`gnssTransceiver()`).
  - Skips `RootShell.run(ModemRestartLevel.PROBE)` in `restartCheck()` (returns `"remote"` instead of probing the phone's kernel).
  - Skips Android `SimControl.dataSlot(context)` when building `"stats"` requests.
- **`ModemMonitor`:**
  - `qc` / `qcOrNull` dynamically return `remoteQualcomm.activeSource` whenever a remote Qualcomm device is selected, so Info, Forcing, EFS, NV, MBN, and Scans all talk to the remote modem automatically.
  - `activeFamily()` returns `SourceKind.QUALCOMM` or `SourceKind.MEDIATEK` based on the selected remote device instead of the phone's own chipset (allowing, for example, an Exynos or MediaTek phone to show full Qualcomm Info & Forcing screens for a remote Snapdragon hotspot).
- **UI (`CapsPage`, `CapsParts`, `ForcingPage`, `ModemScreen`, `ModemMapPage`):**
  - Displays `RemoteDeviceSwitcher` in the header bar across **Live Data**, **Map**, **Info**, and **Forcing**, showing the user-chosen device name and live connection dot (green/amber/muted), with a tap-to-switch menu between **This phone** and any saved remote modem.
  - On the **Info** screen, replaces the Android phone's model/build/kernel rows with the remote device's handshake metadata (`host`, `kernel`, `hardware`) and hides Android-local-only sections (such as phone TelephonyManager/Build info).

---

## Multi-Device Configuration (`Settings.kt`, `RemoteDevice.kt`, `RemoteModemSettings.kt`)

- Stored in `Settings` as a JSON array (`remoteDevices`) plus the selected device UUID (`activeRemoteDeviceId`, or `null` for the local phone).
- Each device stores: `id`, `name` (displayed in the top header), `type` (`qualcomm` or `mediatek`), `host`, and `port` (auto-defaults to `43555` for Qualcomm and `10001` for MediaTek).
- Legacy single-endpoint MediaTek settings are automatically migrated on load if present.
