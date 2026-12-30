# Efira for Android

The app: Kotlin, Jetpack Compose, MapLibre Native. Its interface is in English.

## Building

JDK 21, the Android SDK with platform 37 and the NDK. The SDK comes from `ANDROID_HOME` or `sdk.dir` in
`local.properties` (never committed).

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/
./gradlew testDebugUnitTest    # unit tests: decoders, logs, maps, speed tests
./gradlew assembleRelease      # unsigned without a key
```

The modem helpers in [`modemd/`](modemd) are built with the NDK as part of every build (the `buildModemd` task) and go
into the APK's assets.

- **Debug builds** are their own app, `com.efira.app.debug`, so they install beside an official build.
- **Release builds** are signed when `keystore.properties` beside this file names a key (`storeFile`, `keyAlias`,
  `storePassword`, `keyPassword`); without it they come out unsigned. A build made from this source takes no updates.
- **The version** shown in the app is `versionLabel` in `app/build.gradle.kts`; the build number (`versionCode`) is the
  number of commits.

## A modem on the emulator

An emulator has no modem worth reading. A debug build plays a script instead when it finds
`files/modem_script.json`: frames of readings, round and round (the format is in
[`modem/ScriptSource.kt`](app/src/main/java/com/efira/app/modem/ScriptSource.kt)).

```bash
adb push modem_script.json /data/local/tmp/
adb shell "run-as com.efira.app.debug cp /data/local/tmp/modem_script.json files/modem_script.json"
```

Without the file — and in release builds always — the real modem is read.

## Where things are

| Package (`app/src/main/java/com/efira/app`) | What it does |
|---|---|
| `core/` | Settings and their file, cell files, networks and their looks |
| `modem/` | Reading the modem: Android's telephony, the root helpers, logs, events, sessions |
| `modem/qc`, `modem/sec`, `modem/mtk`, `modem/unisoc` | Qualcomm, Samsung Shannon, MediaTek and UNISOC: their diagnostics, locks, capabilities |
| `modem/shizuku` | Without root: the helpers run as the shell user, the makers' own modem loggers, locks |
| `modem/moto`, `modem/pixel` | Without root: Motorola's log service and recorder, a Pixel's bug reports |
| `modem/asn1` | The RRC and NAS decoders behind the Signaling page |
| `modem/log` | Recording, playing back and the anonymous copy of modem logs |
| `map/`, `ui/map` | The map: the track, handovers, the person's own cell files |
| `speedtest/`, `ui/speedtest` | Speed tests and scripts |
| `ui/modem` | The modem pages, Forcing and Info |
| `ui/files` | Cell files: adding, searching, editing |
| `ui/settings`, `ui/shot`, `ui/splash` | Settings, the app's own screenshots, the launch animation |
| `ui/main`, `ui/components`, `ui/filters`, `ui/glass`, `ui/statistics`, `ui/theme` | The main screen and the parts the pages share |
| `links/` | Links on efira.app: settings, scripts, combinations, modem logs |
| `remote/` | Tests and logs controlled from a computer over USB |
| `update/` | Updates of official builds |
| `widget/` | Home-screen widgets |

Formats the app reads are described in [`docs/`](docs): [cell files](docs/cell-file.md) and
[TDD frames in peak rates](docs/tdd-frames.md).
