# Downloads a command-line Android toolchain (no Android Studio) into %USERPROFILE%\android-dev.
# JDK 17 (Temurin), Gradle 8.7, Android cmdline-tools, platform 34, build-tools 34.0.0. About 1 GB.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$root = Join-Path $env:USERPROFILE 'android-dev'
New-Item -ItemType Directory -Force $root | Out-Null
$dl = Join-Path $root 'downloads'
New-Item -ItemType Directory -Force $dl | Out-Null

function Get-Zip($url, $name, $dest) {
    if (Test-Path $dest) { Write-Host "have $name"; return }
    $zip = Join-Path $dl $name
    if (-not (Test-Path $zip)) { Write-Host "downloading $name"; Invoke-WebRequest -Uri $url -OutFile $zip }
    Write-Host "extracting $name"
    Expand-Archive -Path $zip -DestinationPath $dest -Force
}

Get-Zip 'https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse' 'jdk17.zip' (Join-Path $root 'jdk')
Get-Zip 'https://services.gradle.org/distributions/gradle-8.7-bin.zip' 'gradle-8.7-bin.zip' (Join-Path $root 'gradle')
Get-Zip 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' 'cmdline-tools.zip' (Join-Path $root 'cmdtmp')

$sdk = Join-Path $root 'sdk'
$latest = Join-Path $sdk 'cmdline-tools\latest'
if (-not (Test-Path $latest)) {
    New-Item -ItemType Directory -Force (Split-Path $latest) | Out-Null
    Move-Item (Join-Path $root 'cmdtmp\cmdline-tools') $latest
}

$jdk = (Get-ChildItem (Join-Path $root 'jdk') -Directory | Select-Object -First 1).FullName
$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = $sdk
$sdkmanager = Join-Path $latest 'bin\sdkmanager.bat'
'y','y','y','y','y','y','y','y' | & $sdkmanager --licenses | Out-Null
& $sdkmanager 'platform-tools' 'platforms;android-34' 'build-tools;34.0.0'
Write-Host "JAVA_HOME=$jdk"
Write-Host "ANDROID_HOME=$sdk"
Write-Host "GRADLE=$((Get-ChildItem (Join-Path $root 'gradle') -Directory | Select-Object -First 1).FullName)\bin\gradle.bat"
