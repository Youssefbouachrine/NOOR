# Build libnoor_core.so for Android and copy into android/app/src/main/jniLibs/
#
# Prerequisites (run once):
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
#   cargo install cargo-ndk
#   Install Android NDK in Android Studio (SDK Manager -> SDK Tools -> NDK)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$jniLibs = Join-Path $scriptDir "..\android\app\src\main\jniLibs"

Push-Location $scriptDir
try {
    cargo ndk `
        -t arm64-v8a `
        -t armeabi-v7a `
        -t x86_64 `
        -o $jniLibs `
        build --release
    Write-Host "Built libnoor_core.so into $jniLibs" -ForegroundColor Green
} finally {
    Pop-Location
}
