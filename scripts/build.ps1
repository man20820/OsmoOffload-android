# Builds the debug APK with the toolchain from setup-toolchain.ps1.
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build.ps1 [gradle args]
$root = Join-Path $env:USERPROFILE 'android-dev'
$env:JAVA_HOME = (Get-ChildItem (Join-Path $root 'jdk') -Directory | Select-Object -First 1).FullName
$env:ANDROID_HOME = Join-Path $root 'sdk'
$gradle = Join-Path (Get-ChildItem (Join-Path $root 'gradle') -Directory | Select-Object -First 1).FullName 'bin\gradle.bat'
Set-Location (Split-Path $PSScriptRoot -Parent)
"sdk.dir=" + ($env:ANDROID_HOME -replace '\\', '/') | Set-Content local.properties -Encoding ascii
[string[]]$gradleArgs = if ($args.Count) { $args } else { @('assembleDebug') }
& $gradle @gradleArgs --no-daemon
