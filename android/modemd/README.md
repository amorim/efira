# Modem helpers

Small programs in C (and one dex) that the app starts to read the modem's own diagnostics: as root, or without root as
the shell user, through Shizuku. As root a helper talks to the app over a local socket (`efira_*`), as the shell user
over its stdin and stdout. It sends what it read as compact records; the app decodes and lays them out.

| Helper | Modems | What it reads |
|---|---|---|
| `efira-diagd.c` | Qualcomm | DIAG logs and events: as one more consumer of the vendor's diag library, else in the modem's own memory-device session (`/dev/diag` or the vendor's diag router), or as command packets over QRTR |
| `efira-qlogd.c` | Qualcomm in Samsung, Xiaomi and Motorola phones, without root | The same DIAG logs, taken out of the trace that the phone's own modem logger writes and put through the readers of `efira-diagd.c` |
| `efira-qmid.c` | Qualcomm | QMI: passes the app's requests to the modem's services and their answers back, byte for byte (scans, locks, radio settings are built and read by the app) |
| `efira-sdmd.c` | Samsung Shannon (Exynos, Google Tensor) | The diagnostic monitor on `/dev/umts_dm0`, in Samsung's SDM framing; over the same port, the modem's service menu for phones without the radio HAL's (keys only: no number entry). Without root, on Samsung phones, the files of Samsung's own modem logger |
| `efira-mtkd.c` | MediaTek Dimensity and Helio | The modem's log: through the vendor's `md_monitor` where it is, else through the phone's own logger; without root, that logger's files |
| `efira-unisocd.c` | UNISOC | The modem's log node, and AT commands |
| `efira-unisocat.c` | UNISOC, without root | AT commands through the phone's log service (the app reads the logger's files itself) |
| `eng/` → `efira-engd.dex` | Samsung Shannon | The modem's service menu, through the radio HAL |

The headers beside them are parts of the helpers:

- the way to the modem — `diag_md.h` (the memory-device session), `diag_qrtr.h` (command packets over QRTR),
  `diag_modem.h` (commands to the modem), `diag_second.h` (a separate 5G modem beside the chip's),
  `efira_socket.h` (the socket every helper serves the app on);
- the phone's own logger, without root — `samsung_logger.h` (Samsung's, started, followed and stopped), `silent_log.h`
  (what it writes on Exynos), `xiaomi_logger.h` and `xiaomi_folders.h` (Xiaomi's), `qdss_log.h` (DIAG packets out of a
  Qualcomm trace);
- reading logs — `diag_read.h` and the per-version tables of `diag_layouts.h`, then `diag_lte.h`, `diag_nr.h`,
  `diag_nbiot.h`, `diag_wcdma.h`, `diag_gsm.h`, `diag_cdma.h`, `diag_ims.h` and `layer_stats.h` by technology;
- calls whose messages are not in the modem's log — `sip_cap.h` (SIP out of the phone's network stack), `ims_log.h`
  (what a Pixel's IMS service logs);
- what is kept and answered — `diag_model.h`, `diag_stats.h` (a second's figures, carrier by carrier), `diag_keep.h`
  (signaling and combinations as they came), `diag_raw.h` and `stream_ring.h` (the raw stream for saved logs);
- `diag_efs.h` — the modem's file system and NV items;
- MediaTek — `efira-mtkd-ids.h` (the log IDs turned on by default), `mtk_mddb.h` (the modem's database where there is no
  logging agent);
- UNISOC — `unisoc_proto.h` (the wire format of its log and diagnostics), `unisoc_start.h` (how its nodes are taken).

`read/` holds the mains of the raw log readers: the same helpers' code run over a file, for the app's own import and the
log viewer. `build-readers.sh` builds them.

## Building

```bash
./build.sh [out dir]      # default: ./out
```

It needs the Android NDK (`ANDROID_NDK_HOME`, else the newest one under `$ANDROID_HOME/ndk`). The arm64 helpers are
built for API 28, as the app; the MediaTek and UNISOC ones also for 32-bit ARM, which older phones run. The app's build
runs this script itself and puts the helpers into the APK.

`layouts/diag_layouts.txt` says where each version of a Qualcomm log keeps the values `efira-diagd` reads;
`layouts/gen_layouts.py` turns it into `diag_layouts.h`. Both are committed, so building needs no Python.

### Standalone Linux (wireless hotspots & routers)

To run `efira-diagd` directly on a rooted Qualcomm Linux hotspot (e.g. MDM9650, SDX55, SDX62, SDX75) and expose only
Efira's compact JSON diagnostics over TCP instead of raw DIAG:

```bash
./build-remote.sh [out dir]   # builds static efira-diagd-linux-armv7 (and arm64 if toolchain installed)
```

Copy the binary to the hotspot and run it as root:

```sh
chmod +x efira-diagd-linux-armv7
./efira-diagd-linux-armv7 -tcp 43555
```

Then add the device in Efira under **Settings → Remote Modems** (type: **Qualcomm**, IP: hotspot IP, port: `43555`).
You can also bind a specific interface with `-tcp <ip>:<port>` (e.g. `-tcp 192.168.40.1:43555`). On `SIGTERM`/`SIGINT`,
the helper cleanly restores `/dev/diag` back to USB mode.

## Tests

The tests in `test/` run on a computer, no phone needed. Each file's header has its command, for example (from the
repository's root):

```bash
cc -w -I android/modemd/test/host -o /tmp/diag_stream_test android/modemd/test/diag_stream_test.c -lm && /tmp/diag_stream_test
```

`test/host` stands in for the few Android headers the helpers include. `test/mtkd/run.sh` runs `efira-mtkd` against a
made-up logger on a rooted phone of any make.
