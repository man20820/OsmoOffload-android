# OsmoOffload for Android

A small Android app (Kotlin + Jetpack Compose) that copies videos and photos from a DJI Osmo camera to your phone. You can trim a clip before you download it. It is meant as a lightweight alternative to DJI Mimo when all you want is to get media off the camera. It has no editing tools, no account and no cloud. The app only talks to the camera.

It is a port of the protocol layer of [OsmoOffload](https://github.com/intermittech/OsmoOffload) (Windows, Python). That project builds on the reverse-engineered DJI protocol documented by [KonradIT/osmosis](https://github.com/KonradIT/osmosis).

> Unofficial. Not affiliated with DJI. The protocol is reverse engineered and camera firmware updates can break it. Use at your own risk.

## Download

Get the APK from [Releases](https://github.com/man20820/OsmoOffload-android/releases) and install it on the phone (allow installs from unknown sources). Releases are debug-signed builds for sideloading.

Needs Android 10 or later and Bluetooth LE.

## Camera support

| Camera | Status |
|---|---|
| Osmo Action 4 | Tested: pairing, WiFi, file list, paging, thumbnails, download, trim |
| Osmo Pocket 4 Pro | Verified by the upstream Windows project, not yet tested with this app |
| Other Osmo bodies (Action 5/6, Nano, Pocket 3) | Same protocol family, untested here |

## Features

- **Connect:** BLE pairing (approve once on the camera screen), then the app joins the camera's WiFi. Android shows a confirmation dialog for the WiFi join.
- **Browse:** thumbnails from the camera's own thumbnail files. **Load older** and **Load all** page through the whole card, 45 files at a time.
- **Sort and filter:** sort by newest, oldest, largest or smallest. Filter by type (videos or photos), by status (not on phone or on phone) and by day.
- **Download:** resumable downloads of the selected files. Videos go to `Movies/OsmoOffload` and photos to `Pictures/OsmoOffload` through MediaStore, so no storage permission is needed. Files already on the phone are marked.
- **Trim before download:** play the clip, pick start and end with the slider or with **Start here** and **End here**, then download only that part. Preview uses the low-res `.LRF` proxy when the camera recorded one, so it loads fast. The cut is lossless (no re-encode), so it starts at the keyframe just before your chosen start.
- **Log:** an in-app log with **Copy log**, for troubleshooting.

## Known issues

- **Camera goes to sleep after about a minute** (Action 4). 0.7.0-awake adds periodic re-registration and a watchdog to keep the datalink alive. This is not yet confirmed to fix it. Workaround: set the camera's Auto Power Off to a longer time or Never.
- Transfers need the screen on (the app keeps it on while busy). There is no background service yet.
- No delete, history database or saved-camera fast reconnect yet.

## How it works

1. **BLE:** GATT service `fff0` (characteristics FFF3/FFF4/FFF5) carries DJI DUML frames. These handle the pairing PIN, the camera's approval, the keepalive and a wake command, and return the camera's WiFi SSID and password.
2. **WiFi:** `WifiNetworkSpecifier` joins the camera hotspot, and the app process is bound to it. The camera is at `192.168.2.1`.
3. **Datalink:** a tcp/7001 poke, then a UDP handshake on port 9004 (10004 on some bodies), registration and playback mode. Then the file list request (`0x00/0x26`). The answer is a chunked manifest, which is decoded into records. Older pages use a handle cursor.
4. **Media:** `GET /v2?storage=N&path=DCIM/...` with HTTP Range. Range requests drive resumable downloads, the trim preview and the lossless cut (`MediaExtractor` + `MediaMuxer`).

## Build from source

The scripts set up a command-line toolchain without Android Studio (about 1 GB download, installed in `%USERPROFILE%\android-dev`):

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup-toolchain.ps1   # once: JDK 17, Gradle 8.7, Android SDK 34
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build.ps1             # debug APK
```

The APK lands in `app/build/outputs/apk/debug/app-debug.apk`. Android Studio also works: open the folder and run `app`. The Gradle wrapper jar is deliberately not checked in.

To publish a release: bump `versionName` in `app/build.gradle.kts`, build, sign in once with `gh auth login`, then run `scripts\release.ps1`.

## Troubleshooting

Tap **Copy log** and include it in an issue. The most useful lines:

- `found ... mfr=...`: the camera's BLE advert and resolved model
- `pairing status=...`: the pairing result
- `handshake reply on attempt N`: the datalink came up
- `list: N records, ...` and `page cursor=... -> N records`: the file list and paging
- `datalink health: ...`, `keepalive died`, `BLE link ... dropped`: the camera going to sleep

The raw file list of each connection is saved on the phone at `Android/data/com.osmooffload/files/debug/manifest-*.bin`, which lets the list decoder be fixed offline for a new camera.

## Source map

| File | Role |
|---|---|
| `Duml.kt` | DUML frames, CRC8/CRC16, BLE command builders |
| `BleScanner.kt`, `BleLink.kt`, `Pairing.kt` | BLE scan, GATT link, pairing and WiFi credentials |
| `WifiJoiner.kt` | Join and bind to the camera hotspot |
| `Datalink.kt`, `CameraSession.kt` | UDP transport, session, keepalive, file list and paging |
| `Manifest.kt` | File list (manifest) decoder |
| `CameraHttp.kt` | HTTP Range client, downloads, MediaStore publisher |
| `Trim.kt` | Range-backed media source, lossless trim |
| `OffloadViewModel.kt`, `MainActivity.kt` | App state and Compose UI |

More detail on decisions, field results and open items: [docs/HANDOFF.md](docs/HANDOFF.md).

## Credits

- [KonradIT/osmosis](https://github.com/KonradIT/osmosis): reverse-engineered DJI Osmo media protocol (`MEDIA_PROTOCOL.md`)
- [intermittech/OsmoOffload](https://github.com/intermittech/OsmoOffload): Windows app this port is based on
