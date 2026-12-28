<div align="center">

<a href="https://efira.app/#gh-light-mode-only"><img src=".github/assets/banner-light.svg" alt="Efira — Your network, in plain sight." width="305"></a><a href="https://efira.app/#gh-dark-mode-only"><img src=".github/assets/banner-dark.svg" alt="Efira — Your network, in plain sight." width="305"></a>

A mobile network monitor for Android that reads straight from the modem.

[efira.app](https://efira.app) &nbsp;·&nbsp; [Download](https://github.com/reyzzxx/efira/releases/latest) &nbsp;·&nbsp; [Log viewer](viewer) &nbsp;·&nbsp; [What's new](CHANGELOG.md) &nbsp;·&nbsp; [Telegram](https://t.me/mtbtoolapp/2606)

<br>

<a href="https://efira.app/#gh-light-mode-only"><img src=".github/assets/phones-light.webp" alt="Efira with root: 5G SA carrier aggregation carrier by carrier, the NR and LTE cell tables, a drive on the map" width="100%"></a><a href="https://efira.app/#gh-dark-mode-only"><img src=".github/assets/phones-dark.webp" alt="Efira with root: 5G SA carrier aggregation carrier by carrier, the NR and LTE cell tables, a drive on the map" width="100%"></a>

</div>

> [!NOTE]
> This is a fork of [Efira](https://github.com/reyzzxx/efira) that adds an optional **Anatel Licenciamento** cell site
> database, map overlay, and serving tower estimator for Brazil. All new code is isolated under
> [`android/app/src/main/java/com/efira/app/anatel`](android/app/src/main/java/com/efira/app/anatel) to keep upstream
> merges clean.

## Anatel Licenciamento (Brazil)

- **On-device state sync**: Download and process official Anatel Licenciamento per-state (UF) ZIP/CSV exports directly
  on the phone inside a foreground service (`dataSync`) with pipelined downloads and parallel multi-core CSV processing.
- **Spectrum & sector aggregation**: Combines contiguous licensed spectrum chunks into carrier bandwidths per
  `(station, technology, band)` and groups physical sector azimuths, beamwidths, heights, tilts, power, and homologated
  RRU/antenna equipment (with Massive MIMO detection via bundled `equipments.json`).
- **Interactive map layer (optional)**:
  - In-memory spatial-grid clustering across all 27 Brazilian states with animated cluster transitions and operator-colored
    tower pins.
  - Dynamic filtering (operators, technologies, bands with `n`/`B`/`BC` labels, 5G SA/NSA, equipment vendors, Massive
    MIMO, inactive sites) and station/city search.
  - Tap any site (or overlapping cluster of pins) to inspect merged carriers, sectors, and equipment; sector petals
    automatically follow the active technology tab with clamped relative sizing.
- **Serving tower estimation**: Uses live Timing Advance (strict TA annulus gate), selected SIM PLMN/RAT, primary &
  CA/NSA bands and bandwidths, SIB-fingerprinted RAN vendor, NR CSI-RS Massive MIMO ports, back-lobe azimuth checks, and
  optional low-accuracy multi-candidate display when multiple towers match.

## What it reads

| With | On | Efira reads |
|---|---|---|
| **Root** | Qualcomm, Samsung Exynos, Google Tensor, MediaTek; UNISOC(?) | The modem's own diagnostics |
| **Shizuku**, no root | Many Samsung, Xiaomi, Motorola, OPPO, OnePlus, realme, vivo and UNISOC phones: [the list](#phones-read-without-root) | The modem's own log, live: carriers, speeds, signalling and calls |
| | Google Pixel 6 to 10 | The modem's signalling in batches, 11–25s late, and connection events within seconds |
| | Other phones | The carriers in use and radio events |
| **Neither** | Any phone | What Android reports, through [NetMonster Core](https://github.com/mroczis/netmonster-core) |

Shizuku also gives network type, band and channel locks without root. Reading the log without root keeps the phone's own
logger running, so it uses more battery and storage.

## Phones read without root

With root you need no list: Efira reads the modem itself on phones with Snapdragon, Exynos, Tensor and MediaTek,
whatever the model. This is about phones without it, and only a rough guide: it differs from model to model.

Some makers leave a modem logger in the firmware. Through [Shizuku](https://shizuku.rikka.app) Efira starts it and reads
what it writes. **Bold** phones have been read this way. The rest comes from the file lists of about 1,700 firmwares, so
it should work but has not been tried on the phone. «Models» is roughly how many were looked at, and the examples are
only some of them: a phone missing here may work too, and Efira itself says what yours offers. Years are of the first
wide release. An update or a regional firmware can change it.

### Xiaomi, Redmi, POCO

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| Snapdragon, on Android 14 or newer | 2022–2026 | Automatically | ~41 | 2022: Xiaomi 12T Pro, 12S Pro<br>2023: Xiaomi 13 / 13 Pro / 13 Ultra, 14 Pro, POCO F5 / F5 Pro<br>2024: **Xiaomi 14** (LTE only so far), 14 Ultra, POCO F6 / F6 Pro, X6, Redmi Note 13 Pro 5G<br>2025: Xiaomi 15 / 15 Ultra, 17 / 17 Pro, POCO F7 / F7 Ultra, F8 Pro / F8 Ultra, Redmi Note 14 Pro+<br>2026: **Xiaomi 17 Ultra**, 18 / 18 Pro<br>etc. |
| Snapdragon, on Android 10 to 13 | 2018–2023 | Automatically, but the dialer opens for a second or two | ~55 | 2018: Mi 8, POCO F1<br>2019: Mi 9, 9T<br>2020: Mi 10, 10T, **10T Lite**, POCO F2 Pro<br>2021: Mi 11 / 11 Ultra, Xiaomi 11T Pro, POCO F3, X3 Pro, Redmi Note 10 Pro<br>2022: Xiaomi 12 / 12 Pro, POCO F4 / F4 GT, Redmi Note 11, 10C<br>2023: POCO X5 Pro<br>etc. |
| Snapdragon, budget Redmi and POCO on Android 16 or newer | 2023–2026 | Automatically | ~17 | Redmi 15 5G, Note 15 5G, Note 17 / 17 5G / 17 Pro 5G, Redmi 17 5G, etc.; those of the next row once updated |
| Snapdragon, budget Redmi and POCO before Android 16 | 2023–2025 | Only with root | ~9 | Redmi Note 12, Redmi 12 5G, POCO X5 5G, Redmi Note 13 4G, Redmi 13 5G, 14C 5G, etc. |
| MediaTek | 2019–2026 | Automatically; some ask for a tap or two in the logger's app | ~66 | 2019: Redmi Note 8 Pro<br>2020: **Redmi Note 9**, Redmi 9<br>2021: **Redmi Note 10 5G**, Note 10S, Xiaomi 11T<br>2022: Xiaomi 12T, Redmi Note 11 Pro, POCO X4 GT<br>2023: Xiaomi 13T / 13T Pro, Redmi Note 12 Pro 5G, Redmi 12, 13C<br>2024: Xiaomi 14T / 14T Pro, Redmi Note 13, POCO X6 Pro<br>2025: Xiaomi 15T / 15T Pro, Redmi Note 14 / 14 Pro, POCO X7 / X7 Pro<br>2026: **POCO X8 Pro**<br>etc. |
| Snapdragon, no logger app | 2018–2021 | Only with root | ~24 | Mi A2, Redmi Note 7, Note 8, Mi A3, Redmi Note 9S / 9 Pro, POCO X3 NFC, Redmi 9T, Note 10, etc. |

After an update to Android 14, those on Android 10 to 13 should start without the dialer too.

### Samsung

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| Exynos | 2018–2026 | Automatically, after you tap Authorize once | ~72 | Galaxy S9, S10e, A50, S20, A51, S21, **S22**, A54, **S24**, A55, S24 FE, A26, Z Flip7, S26, etc. |
| Snapdragon | 2018–2026 | Automatically, after you tap Authorize once | ~62 | Galaxy S9 (US), S10 (US), A71, A52, A52s, Z Fold3, S21 FE, **S23 Ultra**, Z Fold5, S24 Ultra, S25, A36, **S26 Ultra** (LTE only so far), etc. |
| MediaTek | 2019–2024, newer not checked yet | Automatically | ~8 | Galaxy A10s, A31, **A12**, A02, A22 4G, A32 4G (Android 11), M32, A16 5G (SM-A166P), etc. |
| MediaTek, no logger app | 2021–2024 | Manually: `*#9900#` → Silent log, up to Android 14 | ~14 | Galaxy A32 5G, A22 5G, A13 5G, A34, A24, A15, A06, M15, etc. |

On Android 11 and older Samsung's logger may first ask for Debug Level MID, which is set in the same `*#9900#` menu.
Where the log cannot be had, Efira reads the figures of Samsung's service mode, `*#0011#`.

### Motorola

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| Snapdragon | 2023–2026 | Automatically, through Motorola's log service | ~26 | ThinkPhone, edge 40 pro, razr 40 / 40 ultra, g84, g34, edge 50 pro / ultra / fusion, razr 50 ultra, g85, edge 70, signature, razr 70 ultra, **signature 27**, etc. |
| Snapdragon | 2022 | Manually: «Enable verbose vendor logging» in Developer options | ~14 | edge 30 / neo / fusion / pro / ultra, razr 2022, g82, g62, g52, g42, g32, etc. |
| MediaTek | 2022–2026 | Automatically, through Motorola's log service; the log is 6–14s late | ~18 | g72, g73, g54, g55, razr 50, edge 50 neo, edge 60 / 60 fusion, **g86**, razr 60, edge 70 pro, g87, etc. |
| Snapdragon | 2018–2021 | Only with root | ~39 | one, g7 plus, g8 power, g9 plus, g10, g30, g50, g60, g100, g51, g71, g200, etc. |

### OPPO, OnePlus, realme (ColorOS, OxygenOS, realme UI)

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| MediaTek | 2019–2026 | Automatically | ~84 | realme 3, 6, 7, 8 5G, GT Neo 3, 10 Pro+, 11 Pro+, GT 7; OnePlus Nord 2T, 10R, Nord CE5; OPPO Reno8, Find N3 Flip, Find X7, Reno12, Find X8 Pro, Reno14 Pro, Find X9 / X9 Pro, etc. |
| Snapdragon | | No modem log: the carriers in use, with their band and unsmoothed SINR from the phone's own log | | |

### vivo, iQOO

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| MediaTek | 2019–2026 | Automatically, 2–3s late where the firmware keeps the log's folder closed | ~36 | V15, Y17, Y19, Y20G, V21 5G, S12, X80 Pro (Dimensity), iQOO Neo7, vivo X90 / X90 Pro, X200, **X200 Pro**, X500, etc. |
| MediaTek, no logger app | 2021–2024 | Only with root | ~9 | Y72 5G, X70 Pro, V23 5G / V23 Pro, X100 / X100 Pro, etc. |
| Snapdragon | | Only with root | | |

### UNISOC and other brands

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| UNISOC | 2019–2026 | Automatically, with nothing to switch on | ~56 | Nokia C1, ZTE Blade L8, Nokia C20, realme C25Y, Galaxy A03, Nokia G21, G22, HMD Arc, POCO C71, **nubia Air**, Redmi A7 Pro, 15A 5G; also itel, Infinix, Motorola, etc. |
| MediaTek | 2019–2025, newer not checked yet | Automatically | ~139 | Infinix Note 30 VIP, GT 10 Pro, Nothing Phone (2a), CMF Phone 1, Phone 2 Pro; also Tecno, Umidigi, Lava, Cubot, Blackview, Ulefone, Unihertz, Doogee, Oukitel, etc. |
| MediaTek, no logger app | | Only with root | ~30 | Most Nokia and Honor phones |

### Google Pixel

| Phones | Years | How the log starts | Models | Examples |
|---|---|---|---|---|
| Tensor with an Exynos modem | 2021–2026 | Manually: «Enable verbose vendor logging» in Developer options; signalling 11–25s late, connection events within seconds on firmware of 2025 or newer | | Pixel 6 / 6 Pro / 6a, 7 / 7 Pro / 7a, Fold, 8 / 8 Pro / 8a, **9** / 9 Pro / 9 Pro XL / 9 Pro Fold / 9a, 10 / 10 Pro / 10 Pro XL / 10 Pro Fold / 10a |
| Tensor with a MediaTek modem | 2026 | Only with root | | Pixel 11 series |

A Pixel keeps its modem log closed even to Shizuku, but its bug reports have the log packed: Efira asks for one after
another and takes only the modem's part. Android turns the switch off by itself after three days.

### No modem log without root

Sony, Honor and Huawei, and the Snapdragon phones of brands other than Samsung, Xiaomi and Motorola.
Shizuku still gives the carriers in use, sessions, radio events and locks there.

Without root there is no editing of the modem's NV items and EFS on Snapdragon and Exynos, and locks depend on the chip:
Snapdragon holds bands, Exynos also channels, MediaTek a single cell too (not on Motorola), UNISOC only until the phone
moves on by itself.

## Features

- Serving and neighbour cells for 2G, 3G, LTE and 5G NSA and SA, with every aggregated carrier on its own row.
- With root or the modem's log, each carrier's configuration: bandwidth, bandwidth parts, TDD pattern, SSB, MIMO
  layers, modulation, MCS, BLER and throughput.
- LTE, NR and WCDMA RRC and NAS messages decoded field by field; handovers, radio link failures and RACH as events.
- Charts, session recording and playback.
- A map of the drive coloured by level or cell, with your own cell files ([CSV or CLF](android/docs/cell-file.md)) and
  indoor floor plans.
- Network type, band, channel and cell locks for each SIM, saved as templates.
- UE capability, carrier aggregation combinations with their peak rates, the modem's NV items and EFS.
- Speed tests (HTTP, FTP, iPerf, LibreSpeed) and scripted test sequences, calls included.
- Home-screen widgets, a car mode, and full-page screenshots with cell IDs hidden.

## Log viewer

[`viewer/`](viewer) opens Efira's modem logs and iPhone baseband traces in a browser on your computer, using the app's
own decoders.

```bash
docker run -p 127.0.0.1:8792:8792 ghcr.io/reyzzxx/efira-viewer
viewer/run.sh      # or from source: JDK 21, Python 3, the Android SDK
```

Then open http://127.0.0.1:8792/viewer. Details are in [`viewer/README.md`](viewer/README.md).

## Privacy

There is no account. Logs, tracks and cell files stay on the phone unless you share them. The app goes online only for
map tiles, speed tests, links you create and updates of official builds. A shared log can be an anonymous copy, with
cell IDs masked, locations removed and dates shifted.

## Build it

You need JDK 21, the Android SDK with platform 37, and the NDK, which builds the modem helpers.

```bash
git clone https://github.com/reyzzxx/efira.git
cd efira/android
./gradlew assembleDebug       # app/build/outputs/apk/debug/
./gradlew testDebugUnitTest
```

The SDK is found through `ANDROID_HOME` or `sdk.dir` in `android/local.properties`. Release builds use the separate
package ID `com.efira.app.anatel` (and debug builds `com.efira.app.anatel.debug`), so they install alongside an official
Efira build. On an emulator a debug build can play a scripted modem; see [android/README.md](android/README.md). Google
satellite imagery is only in official builds; the other base maps work in any build.

| Path | Contents |
|---|---|
| [`android/app`](android/app) | The app: Kotlin, Jetpack Compose, MapLibre |
| [`android/modemd`](android/modemd) | Helpers in C that read each modem family's diagnostics, as root or through Shizuku |
| [`android/docs`](android/docs) | File formats: cell files, TDD frames in peak rates |
| [`android/tools/asn1`](android/tools/asn1) | The 3GPP RRC schemas used by the signalling decoder |
| [`viewer`](viewer) | The web log viewer: a small Java service and its page |

## Sponsor

[Support the development of Efira](https://github.com/sponsors/reyzzxx): sponsorship goes towards AI tokens, test phones
and the server.

## Licence

Efira is free software under the [GNU General Public License v3.0](LICENSE). Third-party libraries, data, fonts and
icons it includes are listed with their licences in [`android/app/src/main/assets/licenses`](android/app/src/main/assets/licenses).
