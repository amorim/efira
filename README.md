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

Efira needs Android 9 or newer.

| With | On | Efira reads |
|---|---|---|
| **Root** | Qualcomm, Samsung Exynos, Google Tensor, MediaTek, UNISOC | The modem's own diagnostics |
| **Shizuku**, no root | Many Samsung, Xiaomi, Motorola, OPPO, OnePlus, realme, vivo and UNISOC phones: [the list](#phones-read-without-root) | The modem's own log, live: carriers, speeds, signaling and calls |
| | Google Pixel 6 to 10 | The modem's signaling in batches, 11–25s late, and connection events within seconds |
| | Other phones | The carriers in use and radio events |
| **Neither** | Any phone | What Android reports, through [NetMonster Core](https://github.com/mroczis/netmonster-core) |

Shizuku also gives network type and band locks without root, and on some chips channel and cell locks. Editing the modem's
NV items and EFS on Snapdragon and Exynos needs root. Reading the log without root keeps the phone's own logger running,
so it uses more battery and storage.

## Phones read without root

With root you need no list: Efira reads the modem itself on phones with Snapdragon, Exynos, Tensor and MediaTek,
whatever the model.

Without root it depends on the maker: some leave a modem logger in the firmware, and Efira starts it through
[Shizuku](https://shizuku.rikka.app) and reads what it writes.

| Phones | Modem's log without root | Only with root |
|---|---|---|
| **Samsung** | Exynos and Snapdragon from 2018; MediaTek from 2019, some by hand and only up to Android 14 | |
| **Xiaomi, Redmi, POCO** | MediaTek from 2019; Snapdragon from 2018, on Android 10 or newer | Many budget Redmi and POCO on Snapdragon of 2024 and older, such as Redmi Note 12, Redmi 12 5G and Redmi Note 13 4G |
| **Motorola** | MediaTek and Snapdragon from 2022 | Snapdragon before 2022 |
| **OPPO, OnePlus, realme** | MediaTek from 2019 | Snapdragon |
| **vivo, iQOO** | Most on MediaTek from 2019 | Snapdragon |
| **Google Pixel** | Pixel 6 to 10, 11–25s late | Pixel 5a and older, on Snapdragon; Pixel 11 |
| **Other brands** | UNISOC and most MediaTek from 2019 | Snapdragon; most Nokia and Honor on MediaTek |

This is a rough guide: it comes mostly from the file lists of about 1,700 firmwares, not from phones in hand, and an
update can change it. Efira itself says what your phone offers. How the log starts, by maker, chip and year, and
which locks each chip holds are on [efira.app/phones](https://efira.app/phones).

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
| [`android/tools/asn1`](android/tools/asn1) | The 3GPP RRC schemas used by the signaling decoder |
| [`viewer`](viewer) | The web log viewer: a small Java service and its page |

## Licence

Efira is free software under the [GNU General Public License v3.0](LICENSE). Third-party libraries, data, fonts and
icons it includes are listed with their licences in [`android/app/src/main/assets/licenses`](android/app/src/main/assets/licenses).
