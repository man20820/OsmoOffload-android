# Publishes the current debug APK as a GitHub release tagged v<versionName>.
# Needs the GitHub CLI signed in once: gh auth login
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot -Parent)
$gh = 'C:\Program Files\GitHub CLI\gh.exe'
$version = (Select-String -Path app\build.gradle.kts -Pattern 'versionName = "([^"]+)"').Matches[0].Groups[1].Value
$tag = "v$version"
$apk = "app\build\outputs\apk\debug\app-debug.apk"
$asset = "app\build\outputs\apk\debug\OsmoOffload-$version.apk"
Copy-Item $apk $asset -Force
$notes = @"
OsmoOffload for Android $version (debug-signed APK, for sideloading).

Transfers videos and photos from a DJI Osmo camera (tested on the Osmo Action 4) over BLE + the camera's WiFi.
Trim before download, LRF preview, paging, sort and filter. See docs/HANDOFF.md for status and known issues.
"@
& $gh release create $tag $asset --repo man20820/OsmoOffload-android --title "OsmoOffload $version" --notes $notes --target main
