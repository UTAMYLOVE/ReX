# ReX

[繁體中文](README.md) | English

An Android/iOS real-time dashboard, data recorder and live-tuning app for aRacer RC X series ECUs.

**Unofficial** third-party tool, not affiliated with aRacer. It only reads (connecting does set which data the ECU broadcasts) unless you press a dashboard control, start live tuning yourself, or confirm a tuning password change or the QB full flash (experimental) yourself.

<img src="docs/screenshots/landscape.webp" alt="Advanced landscape dashboard" width="960">

| Advanced | Cruise | Monitor |
| :---: | :---: | :---: |
| <img src="docs/screenshots/advanced.webp" alt="Advanced" width="250"> | <img src="docs/screenshots/cruise.webp" alt="Cruise" width="250"> | <img src="docs/screenshots/monitor.webp" alt="Monitor" width="250"> |

<details>
<summary>More screenshots</summary>

| Multi-channel scope | Channel list |
| :---: | :---: |
| <img src="docs/screenshots/scope.webp" alt="Multi-channel scope" width="300"> | <img src="docs/screenshots/channels.webp" alt="Channel list" width="300"> |

| Dark theme | Light theme |
| :---: | :---: |
| <img src="docs/screenshots/red.webp" alt="Dark theme" width="300"> | <img src="docs/screenshots/light.webp" alt="Light theme" width="300"> |

| Recordings | Settings |
| :---: | :---: |
| <img src="docs/screenshots/recordings.webp" alt="Recordings" width="300"> | <img src="docs/screenshots/settings.webp" alt="Settings" width="300"> |

| Live tuning | Table list |
| :---: | :---: |
| <img src="docs/screenshots/tune.webp" alt="Live tuning" width="300"> | <img src="docs/screenshots/tables.webp" alt="Table list" width="300"> |

</details>

## Features

- Three dashboard layouts, six-channel scope, channel list and trouble codes
- `.loga` recording (XTune-compatible) with offline playback
- Dashboard controls MAP / AT / Pit / LC / TC / EB (depending on ECU model and licensing)
- Live tuning: maps, single values and switches, written about 1.2 s after you stop editing and read back to confirm; the map shows where the engine is running
- Function pages: idle, TPS learning, quick shifter, eBoost, backfire, auto warm-up, auto tune and more (depending on ECU model)
- Two ways to get a tuning pack (the table definitions): import your own XTune package and let the phone make it (from the official stock file when one for the ECU's exact version can be fetched, otherwise from the XTune template plus the IO configuration read from the ECU), or pair and sync with the desktop app [XenoBrex](https://github.com/xeno-hf/XenoBrex) (encrypted connection, also uploads recordings; sync is Android-only for now)
- Restore the stock tune (only when the tuning pack was made from the official stock file), change the tuning password, save what was read from the ECU as a tune file (a new file every time; its IO configuration comes from the tuning pack's template, not from a fresh read)
- QB full flash (experimental): flashes aRacer's official firmware, IO configuration and stock tune into the ECU
- Automatic ECU discovery, reconnection, phone GPS speed
- English, Traditional Chinese, Simplified Chinese, Japanese

## Get started

1. Download the Android APK or unsigned iOS IPA from [Releases](https://github.com/xeno-hf/ReX/releases/latest). For iOS, use a tool such as AltStore or Sideloadly to sign and install it with your own Apple ID. No compilation is required; the IPA cannot be installed by opening it directly.
2. Join the ECU Wi-Fi, open ReX and tap Connect. Or import a `.loga` for offline playback.

ReX includes common monitoring channels for each model and switches automatically to match the connected ECU, so no files are needed. To see every channel, you can import your own ControlFile XML in Settings.

Live tuning needs a tuning pack (the table definitions). Either import your own XTune package (the Android `.xapk` / `.apks`) on the Tuning page and let the phone make it, or install XenoBrex on a computer, import your own definition files, then pair and sync from More → Sync to computer. ReX ships no definition files or keys.

Requires Android 10+ / iOS 15+ (iPhone/iPad). Pairing and syncing with XenoBrex is Android-only for now. Monitoring and dashboard controls have been tested on a real vehicle only with the Android version and a Mini X; iOS vehicle connectivity, other models and **every tuning function that writes to the ECU (live tuning, restore, stock tune restore, tuning password change, QB flash) have not been tested on a real vehicle; use them at your own risk**.

## Guides

[Install, connect, dashboard, recording, tuning](docs/guides/getting-started.en.md). Questions and ideas are welcome in [Discussions](https://github.com/xeno-hf/ReX/discussions).

## Build

Requires JDK 17+ and the Android SDK (Platform 37.2).

```sh
./gradlew :app:assembleRelease
```

The default release build uses a debug key unless you configure your own signing.

iOS requires macOS and Xcode and produces an unsigned IPA; sign it with your own Apple ID:

```sh
./rx-ios/app/build.sh device
```

## Safety

- Every outgoing frame passes a write gate (`rx-session/src/commonMain/kotlin/rx/session/WriteGate.kt`). Normally only reads and dashboard controls pass; tuning-pack tables and function-page commands pass only after you start live tuning. A tuning password change passes only as the one frame you confirmed, once; the QB flash passes only the frames of the plan you confirmed, in order, each once. Any other firmware or whole-image write is always blocked.
- Starting live tuning first reads the whole calibration back from the ECU; writes are enabled only after the backup has been saved and read back. If the backup cannot be saved, tuning does not start.
- The tuning pack's platform, version (V/C) and vehicle code (Table ID) must all match the ECU. Disconnecting, reconnecting or switching ECUs revokes write access immediately; start tuning again to continue.
- Tables the ECU refuses are no longer sent. Restore first switches off the ECU's self-learning (auto tune, Pro auto tune, wideband closed loop) and confirms it is off, re-reads every table backed up at the start, rewrites the ones that differ or are uncertain and reads them back, then returns self-learning to its backed-up setting. As soon as one step fails (self-learning cannot be switched off, or a table cannot be read, is refused, cannot be written or reads back differently) it stops, writes nothing more and shows how many tables it could not restore and the first few of them; part of the backup may already have been written by then and self-learning may be left off. Restoring the stock tune works the same way.
- Changing tables changes how the engine runs. Tune somewhere safe with the vehicle stopped; you are responsible for your settings.
- The QB flash erases the ECU and then writes the official firmware and stock tune; the tuning password goes back to the factory 888888. If it is interrupted or fails, the ECU may need to be flashed again before it will boot. The plan is bound to the connection it was prepared on: it does not start if the connection dropped or another ECU answered since, and it stops if the connection is replaced during the flash (after the firmware stage, when the ECU restarts by itself, its identity is not confirmed again). ReX does not disconnect by itself during a flash, but the system closing the app, an empty battery or leaving Wi-Fi range still interrupts it; the plan and its progress live only in memory, so after the app was closed it cannot be resumed and must be prepared and flashed again from the start.
- A tuning password change is sent only on the connection that was open when you opened the confirmation. If the ECU does not answer after it was sent, ReX says the result is unknown, keeps the old password stored and does not resend.
- Connecting configures the ECU's broadcast channels; XTune restores its own on next connect.
- Use at your own risk. Keep your eyes on the road while riding.

## License

GPL-3.0; see [LICENSE](LICENSE). The Oxanium font is under the SIL Open Font License. See [NOTICE.md](NOTICE.md) for trademark notices.
