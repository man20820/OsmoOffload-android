# Handoff notes (2026-12-29)

## Goal
A small Android app that only transfers videos from a DJI Osmo camera (target: Osmo Action 4) to the phone. DJI Mimo is too large. The protocol comes from `OsmoOffload` (Windows, Python, https://github.com/intermittech/OsmoOffload), which credits KonradIT/osmosis for the reverse engineering. That source was read and judged safe (no obfuscation, only a GitHub release check as network call).

## State
- Phase 1 code **compiles** (`assembleDebug` succeeds with the command-line toolchain from `scripts/setup-toolchain.ps1`; build with `scripts/build.ps1`). It has **not been run on a phone or the camera yet**.
- The upstream code was verified only on the Osmo Pocket 4 Pro. The Action 4 is not in its supported list (README says "decent chance").

## Python to Kotlin map
| Python (`OsmoOffload/src/osmooffload`) | Kotlin (`app/src/main/java/com/osmooffload`) |
|---|---|
| `duml/crc.py`, `duml/frame.py`, `duml/commands.py` | `Duml.kt` |
| `ble/link.py` | `BleLink.kt` |
| `ble/pairing.py` | `Pairing.kt` |
| `ble/scanner.py` | `BleScanner.kt` |
| `net/wifi.py` (netsh) | `WifiJoiner.kt` (`WifiNetworkSpecifier`, process bound to the camera network) |
| `net/datalink.py` | `Datalink.kt` |
| `camera/session.py` | `CameraSession.kt` |
| `camera/manifest.py` | `Manifest.kt` |
| `net/downloader.py` | `CameraHttp.kt` (HttpURLConnection, Range resume; MediaStore publisher) |
| `ui/controller.py` flow | `OffloadViewModel.kt` |

Dropped: Qt UI, tray, report, hook, updater, USB ingest, history DB, delete, blake2b hashing.

## Protocol summary
1. BLE GATT: subscribe FFF4 and FFF5, write `01 00` to FFF4 (with response), then DUML frames on FFF5 (write without response, 100 ms spacing).
2. Session open `00/2b 04 00`, pairing PIN `07/45`, camera sends `07/46` after the user approves, we ACK. Keepalive `00/2b 01 01` at 1 Hz. Wake `53/10`. Then `07/07` SSID, `07/0e` password.
3. Join the camera AP. Camera is `192.168.2.1`.
4. Datalink: optional tcp/7001 poke, UDP handshake on 9004 (10004 for Action 5 Pro / Xtra Edge Pro), register, enter playback, request list `00/26`, reassemble `00/27` chunks, decode manifest.
5. Download: `GET /v2?storage=N&path=<DCIM/...>` with Range. Probe storage 1 then 0 with HEAD.

## Next steps
1. Install the toolchain (see below), open the folder in Android Studio, fix compile errors.
2. Run on a phone against the Action 4. Copy the in-app log. Check, in order: scan line and `mfr=` bytes, pairing status, handshake on 9004/10004, list count, first download.
3. If the list is empty or wrong on the Action 4, inspect the saved `debug/manifest-*.bin` and adjust `Manifest.kt`.
4. Phase 2: foreground service, saved camera and fast reconnect, photos, nicer UI, release signing.

## Toolchain size (estimates, first-time download)
- Android Studio route: about 2 to 3 GB. Studio itself ~1.2 GB (bundles a JDK), SDK Platform 34 + build-tools + platform-tools ~250 MB, Gradle 8.7 ~130 MB, Gradle dependency cache (AGP, Kotlin, Compose, AndroidX) ~500 to 800 MB.
- Command-line route (no Studio): about 1 to 1.3 GB. JDK 17 ~200 MB, SDK command-line tools + platform 34 + build-tools ~250 MB, Gradle ~130 MB, dependencies ~500 MB.
- Not needed: emulator and system images (several GB). Test on a real phone, because BLE and the camera hotspot cannot be emulated.

## Trim before download (added 2026-12-29)
- Tap **Trim** on a clip. The app opens it through `RangeDataSource` (HTTP Range reads in 1 MiB blocks, 12-block LRU) so `MediaMetadataRetriever` and `MediaExtractor` fetch only what they need: the MP4 index and a few keyframes.
- Preview is two small keyframe thumbnails (start and end, max 480 px). The start picture is the previous keyframe, which is where a lossless cut really begins. List thumbnails come from the camera's own thumbnail files.
- **Download trimmed** copies the samples between start and end into a new MP4 with `MediaMuxer` (no re-encode, video and audio tracks only). Only that byte range is fetched from the camera. **Download full** uses the normal resumable download.
- Code: `Trim.kt` (`RangeDataSource`, `TrimSession`, `Trimmer`), `CameraHttp.readRange/fetchSmall`, trim state in `OffloadViewModel.kt`, `TrimScreen` in `MainActivity.kt`.
- Untested on the camera. Things to check: preview speed on a 4K clip, that the camera accepts many small Range requests, trimmed file plays and keeps audio, rotation is right, and that DJI metadata tracks are not needed.

## Fixes and features (2026-12-29, evening)
- **List thumbnails were missing.** The manifest thumb path has no extension; the Windows app tries `<path>.scr`, `<path>.thm`, then the bare path, and keeps only JPEG data. The Android app only tried the bare path. Now it uses the same order. Clips with no camera thumb get a keyframe from the LRF proxy (or the original) through Range reads. The log prints a summary line `thumbs: X from camera files, Y from video keyframes, Z missing`, plus the file extensions in the list and the first video's thumb path.
- **Video playback in the trim screen** (Media3 ExoPlayer, streams over HTTP with Range). If the camera recorded a low-res `.LRF` proxy with the same name, the player uses it; otherwise it streams the original. Buttons: Start here, End here, Play cut (plays start to end, then pauses). Moving a slider handle seeks the player there. Thumbnail loading pauses while the trim screen is open, to keep WiFi free for the player.
- The trimmed download still cuts the original file losslessly; the LRF is used only for preview.

## Field results (Osmo Action 4, 2026-12-29)
- BLE pairing, WiFi join, datalink and file list work on the Action 4.
- List thumbnails show after the `.scr`/`.thm` fix.
- The Action 4 records `.LRF` proxies, so the trim preview can play the low-res file.
- Still to confirm: the trim screen label reads "preview: low-res LRF", playback is smooth, and a trimmed download plays with audio and correct rotation.

## Action 4 log findings and fixes (2026-12-29, 21:12 log)
- Advert: `OsmoAction4-3B72`, mfr `08aa:1400fa4c43f6e83b73`, so the model byte is `0x14`. Added as "Osmo Action 4" (and name prefix `OsmoAction4`).
- Pairing: `07/45` answered `00 01` (already paired). Wake `53/10` answered `e0` (non-fatal). MTU 510.
- Datalink: udp/9004 after the tcp/7001 poke, handshake on attempt 1.
- Playback: `0x02/0x0C` did nothing for ~3.5 s; `0x01/0x01` worked after 7 frames. Model `0x14` now tries `0x01/0x01` first.
- List: 45 records (21 MP4, rest JPG), SD only. **LRF files are not in the list.** The app now probes `GET/HEAD /v2?...path=<media path>.LRF` directly when opening Trim.
- Preview of the original 4K MP4 stalled at times (1.5 GB clips). Player now has a bigger buffer, more HTTP retries, and auto-recovery after errors.
- In-app log: keepalive TX and periodic camera pushes now go to logcat only.

## SD card listing from the user (Action 4)
- `DCIM/DJI_001/` holds `DJI_<timestamp>_<nnnn>_D.MP4` with a matching `.LRF` in the same folder, same base name. The LRF is about 1/6 of the MP4 (e.g. 27.6 MB vs 175.6 MB for a 22 s clip, about 10 Mbit/s). Some clips have an `.AAC` sidecar instead. Photos are `.JPG`.
- This matches the probe path `<media path>.LRF`. The probe now falls back to a 1-byte Range GET when HEAD is refused.
- **Open issue:** the card has about 60 MP4s, but the app listed 21 videos (45 records). `queryNewestPage` reads only the newest page. Paging with the list cursor is not implemented yet.

## Pagination, sort, filter (2026-12-29, night)
- Protocol source: KonradIT/osmosis `MEDIA_PROTOCOL.md`, "Paginate the full library". One query returns the newest 45 files. An older page needs playback mode and three frames: `query(cursor=1)`, release (`4a040e10 <ctr>...`), `query(cursor=page)`. The cursor is the oldest video handle (>= 0x40000000) on the previous page. Pages overlap by one file (dedup by media path).
- `CameraSession.queryPage(cursor, variant)` implements it. Which list counter an SD-only body answers on is unconfirmed (on the first page the Action 4 answered counter 1 and left counter 2 empty), so it tries three counter layouts, remembers the one that worked (`pageVariant` pref), and re-opens the datalink once if no layout answers.
- End of library: a page with no new media paths, or no video handle below the cursor.
- UI: "Load older" (one page) and "Load all" (up to 40 pages) at the end of the list. Sort: Newest, Oldest, Largest, Smallest (time from the `DJI_<yyyyMMddHHmmss>_` name). Show: All, Not on phone, On phone. Day filter from file names. "Select new" selects only what the filter shows. Selection is keyed by media path.
- Untested on the camera. Check the log lines `page cursor=... variant=... -> N records` and `next page cursor`.

## Photos (0.6.0-photos)
- Paging confirmed working on the Action 4 (user report, 0.5.0-paging2).
- The list now includes photos (`JPG`, `JPEG`, `DNG`), not only `MP4`/`MOV`. "Type" filter: All, Videos, Photos. Trim is shown only for videos.
- Photos are saved to `Pictures/OsmoOffload` (MediaStore Images); videos stay in `Movies/OsmoOffload`. "On phone" checks the matching collection.
- Photo thumbnails come from the camera thumb files only (no keyframe fallback, which is video-only).

## Camera falls asleep after ~1 min (0.7.0-awake, unverified)
- Report: the Action 4 sleeps about 1 minute into a session, even while the trim player streams over HTTP. So HTTP traffic does not reset its idle timer.
- Mitigations: playback re-assert (`0x02/0x0C 01010001`) every 10 s, in-place re-registration (device info + presence) every 30 s, and a watchdog that re-opens the datalink when the keepalive died or the camera is silent for 8 s. BLE drop is logged as a warning.
- Diagnostics in the log: `datalink health: age Ns, last rx Ns ago, playback=..., battery=...%` every 15 s, `camera playback mode: a -> b`, `keepalive died` (now a warning), `datalink ... re-opening`.
- Workaround to test the theory: set the camera's Auto Power Off to a longer time or Never.
