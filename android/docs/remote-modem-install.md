# Installing & Running Remote Modems with Efira

This guide covers setting up a **Qualcomm/Snapdragon Linux hotspot or router** (using `efira-diagd` over TCP) and a **MediaTek 5G CPE/router** (using `emdlogger1` over TCP), then connecting Efira to them.

---

## Part 1: Qualcomm / Snapdragon Linux Hotspots & Routers

On rooted Qualcomm Linux devices (e.g. MDM9650, SDX20, SDX55, SDX62, SDX75 hotspots/routers), Efira runs a single static binary (`efira-diagd`) directly on the device. It reads `/dev/diag` and QMI (`AF_QIPCRTR` / `AF_MSM_IPC`) locally and exposes compact JSON diagnostics + control over TCP (default port `43555`).

> **Note:** How you obtain a root shell differs by device (telnet, SSH, ADB, serial/UART, etc.). The steps below assume you already have root shell access to the hotspot.

### 1. Get the Static Linux Binary

#### Option A — Download Pre-Built Binaries (Recommended)

Every GitHub Release includes pre-built standalone static binaries (with embedded QMI enabled) alongside the APK:
- `efira-diagd-linux-armv7` (+ `.sha256`) — for **32-bit ARM** hotspots (`armv7l`, e.g. MDM9650, SDX20, SDX55)
- `efira-diagd-linux-arm64` (+ `.sha256`) — for **64-bit ARM** hotspots (`aarch64`, e.g. newer SDX62, SDX65, SDX75 Linux devices)

To check which architecture your hotspot runs, execute `uname -m` in its root shell:
- `armv7l` / `armv7*` → download `efira-diagd-linux-armv7`
- `aarch64` / `arm64` → download `efira-diagd-linux-arm64`

#### Option B — Build from Source

On Linux or WSL (Ubuntu/Debian), install the cross-compiler(s) matching your hotspot's CPU architecture:

- **32-bit ARM (`armv7l`):**
  ```bash
  sudo apt-get update && sudo apt-get install -y gcc-arm-linux-gnueabi
  ```
- **64-bit ARM (`aarch64`):**
  ```bash
  sudo apt-get update && sudo apt-get install -y gcc-aarch64-linux-gnu
  ```

Run the remote build script from the repository root:

```bash
./android/modemd/build-remote.sh
```

This produces standalone static binaries (no shared library dependencies, with embedded QMI enabled) under `android/modemd/out/`:
- `android/modemd/out/efira-diagd-linux-armv7`
- `android/modemd/out/efira-diagd-linux-arm64`

### 2. Copy the Binary to the Modem

Choose a writable persistent directory on the hotspot (commonly `/data/`, `/opt/`, or `/tmp/` for temporary testing). Use whichever transfer method your hotspot supports:

#### Option A — `scp` (if the hotspot has SSH)
```bash
scp android/modemd/out/efira-diagd-linux-armv7 root@<hotspot-ip>:/data/efira-diagd
```

#### Option B — `adb push` (if the hotspot exposes ADB over USB)
```bash
adb push android/modemd/out/efira-diagd-linux-armv7 /data/efira-diagd
```

#### Option C — Local HTTP server + `wget`/`curl` (works over a plain telnet root shell)
On your PC (in `android/modemd/out/`):
```bash
python3 -m http.server 8080
```
On the hotspot's root shell:
```sh
wget -O /data/efira-diagd http://<your-pc-ip>:8080/efira-diagd-linux-armv7
```

#### Option D — Raw `nc` transfer (if the hotspot has BusyBox `nc` but no `wget`/`scp`)
On the hotspot:
```sh
nc -l -p 9999 > /data/efira-diagd
```
On your PC:
```bash
nc <hotspot-ip> 9999 < android/modemd/out/efira-diagd-linux-armv7
```

### 3. Start `efira-diagd` on the Modem

Make it executable and test it in the foreground first:

```sh
chmod +x /data/efira-diagd
/data/efira-diagd -tcp 43555
```

You should see output similar to:
```text
efira-diagd efira-147 listening on TCP 43555 (QMI: on)
```

Once verified, press `Ctrl+C` (which cleanly releases `/dev/diag` back to USB mode) and start it in the background:

```sh
nohup /data/efira-diagd -tcp 43555 >/dev/null 2>&1 &
```

#### Useful CLI Options
- **Bind only to the LAN/Wi-Fi interface** (recommended if the hotspot also has a WAN interface):
  ```sh
  /data/efira-diagd -tcp 192.168.40.1:43555
  ```
- **Memory-device mode override** (rarely needed; automatic by default):
  ```sh
  /data/efira-diagd -tcp 43555 -md auto     # or: external | <processor-id> | off
  ```
- **Clean stop:** Always stop with `SIGTERM` (`kill <pid>`, not `kill -9`) so `efira-diagd` restores `/dev/diag` back to USB mode:
  ```sh
  kill $(pidof efira-diagd)
  ```

### 4. Verify the Daemon (Optional)

From your PC (or another device on the hotspot's Wi-Fi/LAN), send a version handshake:

```bash
printf '{"cmd":"version"}\n' | nc <hotspot-ip> 43555
```

Expected reply:
```json
{"ok":true,"version":"efira-147","qmi":true,"host":"mdm9650","kernel":"3.18.44 armv7l","hardware":"Qualcomm Technologies, Inc MDM9650"}
```

- `"qmi": true` confirms embedded QMI (IPC Router / QRTR) is working — Efira will enable full **Live Data, Map, Info, Forcing, EFS, and NV**.
- `"qmi": false` means only DIAG is available — Efira will automatically run in DIAG-only mode.

### 5. Optional: Auto-Start on Boot

Because embedded Linux hotspots vary in init systems (`SysV /etc/init.d`, `systemd`, read-only squashfs root with writable `/data` or `/etc/rc.local`), auto-start depends on your firmware. For example, on hotspots with a writable `/etc/init.d/` or `/etc/rc.local`, add:

```sh
/data/efira-diagd -tcp 43555 >/dev/null 2>&1 &
```

> **Tip (Netgear Nighthawk M1 / MR1100):** The M1 uses an `armv7l` MDM9650 kernel (`3.18.x`) with writable `/data` and legacy `AF_MSM_IPC` for QMI. Deploy `efira-diagd-linux-armv7` to `/data/efira-diagd` and run `nohup /data/efira-diagd -tcp 43555 >/dev/null 2>&1 &` (or bind `-tcp 192.168.40.1:43555`).
>
> **Tip (Intelbras GX 3000 — `IPQ5018` + `SDX62`):** See [remote-gx3000-install.md](remote-gx3000-install.md) for using the custom OpenWrt fork with built-in Efira diagnostics support.

---

## Part 2: MediaTek 5G CPEs & Routers

MediaTek routers do **not** need a custom binary installed. Efira connects directly to the router's built-in `emdlogger1` service when it is running in **Wi-Fi / TCP mode (`md_save_mode=4`)**.

1. Enable MediaTek modem logging in Wi-Fi/TCP mode (`md_save_mode=4`) on the router using your router's vendor debug menu, AT command, or root shell (`emdlogger1` typically listens on **TCP port `10001`**).
2. Verify from your PC that the port is reachable on the router's LAN IP (e.g. `192.168.91.1:10001`):
   ```bash
   nc -zv <router-ip> 10001
   ```
3. Efira automatically handles the `0x10EFCAAC` sync, version query, and ICD/EM/OTA filter setup upon connecting.

---

## Part 3: Adding & Using the Modem in Efira

1. Connect your Android phone to the hotspot/router's Wi-Fi (or ensure the phone can route to the modem's IP).
2. Open Efira → **Settings** → **Remote Modems** → tap **Add**.
3. Fill in:
   - **Name:** Any label you want (e.g. `Nighthawk M1`, `5G CPE`) — this is shown in the top header bar.
   - **Type:** **Qualcomm** (default port `43555`) or **MediaTek** (default port `10001`).
   - **Host / IP:** The hotspot/router's IP address (e.g. `192.168.40.1` or `192.168.91.1`).
   - **Port:** `43555` (Qualcomm) or `10001` (MediaTek), or your custom port.
4. Tap **Save**, then tap the device row in **Remote Modems** to activate it (or switch at any time using the **device switcher pill** in the top bar of **Live Data**, **Map**, **Info**, or **Forcing**).
5. To switch back to your phone's internal modem, tap the header switcher pill and choose **This phone**.

---

## Troubleshooting

- **Efira stays on "Offline" or times out connecting:**
  - Verify the phone is on the same Wi-Fi/subnet as the hotspot and can reach `<ip>:<port>`.
  - Check whether the hotspot's firewall (`iptables`) blocks incoming LAN connections to port `43555` (or `10001`). If so, allow it on the LAN bridge (e.g. `iptables -I INPUT -p tcp --dport 43555 -j ACCEPT`).
- **`cannot listen on TCP 43555: Address already in use`:**
  - Another instance of `efira-diagd` is already running (`ps | grep efira-diagd`). Stop it with `kill <pid>` before starting a new one.
- **Connected, but no live LTE/NR metrics (DIAG session refused):**
  - Another process on the hotspot (e.g. a vendor logger or QPST/USB DIAG session) may be holding `/dev/diag`. Stop the competing logger or disconnect USB DIAG tools and restart `efira-diagd`.
- **USB DIAG stopped working after running `efira-diagd`:**
  - `efira-diagd` switches `/dev/diag` into memory-device mode while active and switches it back to USB mode on clean exit (`SIGTERM`/`SIGINT`). If it was killed with `kill -9`, restart and cleanly stop `efira-diagd` (or reboot the hotspot).
- **`QMI: unavailable` at startup:**
  - Confirm `efira-diagd` was built with `./build-remote.sh` (which sets `-DEFIRA_WITH_QMI -DEFIRA_QMI_EMBED`) and is running as `root`. Older kernels require `AF_MSM_IPC` (supported automatically); newer kernels require `AF_QIPCRTR`.
