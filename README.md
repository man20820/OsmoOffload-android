# OsmoOffloadAndroid

Lightweight Android app (Kotlin + Jetpack Compose) that copies videos from a DJI Osmo camera to the phone. It is a port of the protocol layer of `../OsmoOffload` (Windows, Python). It has no editing features and no extra dependencies beyond AndroidX, Compose and coroutines.

**Status: phase 1 (compatibility test build). Compiles; not yet run on a phone or camera.** Build with `scripts/setup-toolchain.ps1` once, then `scripts/build.ps1`; the APK lands in `app/build/outputs/apk/debug/`. The protocol code was verified only against the Osmo Pocket 4 Pro by the original project. Action 4 support is unconfirmed.

## Flow

1. **Scan** (BLE). Every DJI candidate is logged with its raw manufacturer data.
2. **Pick camera**. BLE pairing over GATT FFF3/FFF4/FFF5 with DUML frames. The first time, approve the pairing on the camera screen. The camera returns its WiFi SSID and password.
3. **Join WiFi** with `WifiNetworkSpecifier`. Android shows a confirmation dialog. The process is bound to that network.
4. **Datalink**. Optional tcp/7001 poke, then a UDP handshake on 9004 (or 10004), register, and enter playback mode. Then the file list request.
5. **Download** selected videos with `GET http://192.168.2.1/v2?storage=N&path=...`, with Range resume. Clips are saved to `Movies/OsmoOffload` through MediaStore (no storage permission).

## Build

1. Install Android Studio (it bundles a JDK) and open this folder. Gradle 8.7 is downloaded from `gradle/wrapper/gradle-wrapper.properties`. The wrapper jar is deliberately not included; Android Studio does not need it.
2. Run the `app` configuration on an Android 10+ phone (USB debugging on). Android 13+ asks for Nearby devices, Android 12 for Bluetooth, Android 10-11 for Location.

## If the Action 4 does not work

Tap **Copy log** in the app and send it. Useful details:

- the scan line with the manufacturer data (`mfr=...`) and the resolved model;
- the pairing replies (`07/45`, `07/46`);
- the datalink handshake result on 9004 or 10004;
- the raw list blob saved at `Android/data/com.osmooffload/files/debug/manifest-*.bin`, which lets the manifest parser be fixed offline.

## Not done yet (phase 2)

- Foreground service so transfers survive the screen turning off (the screen is kept on while busy).
- Photos, thumbnails, "newest N" paging beyond the first page, delete, history database.
- Saved camera and fast reconnect without scanning.
- Release signing.

Source map: `Duml.kt` (frames, CRC, BLE commands), `BleLink.kt`/`Pairing.kt`/`BleScanner.kt` (BLE), `WifiJoiner.kt`, `Datalink.kt`/`CameraSession.kt` (UDP session and file list), `Manifest.kt` (list decoder), `CameraHttp.kt` (downloads, MediaStore), `OffloadViewModel.kt`, `MainActivity.kt`.
