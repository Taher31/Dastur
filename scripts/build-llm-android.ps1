# Rebuilds libdastur_llm.so (arm64-v8a) from the vendored llama.cpp b13805 source.
# Requirements: Android NDK r27+ (16 KB page support), CMake 3.22+, Ninja.
#   $env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\27.2.12479018"
#   .\scripts\build-llm-android.ps1
param(
    [string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$OutDir = ""
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) { $OutDir = Join-Path $root "app\src\main\jniLibs\arm64-v8a" }
if (-not $Ndk) {
    if ($env:ANDROID_HOME) { $Ndk = Join-Path $env:ANDROID_HOME "ndk\27.2.12479018" }
    if (-not $Ndk -or -not (Test-Path $Ndk)) { throw "NDK not found. Set ANDROID_NDK_HOME to an installed NDK (r27+)." }
}
$cmake = (Get-Command cmake -ErrorAction SilentlyContinue).Source
$ninja = (Get-Command ninja -ErrorAction SilentlyContinue).Source
if (-not $cmake -or -not $ninja) { throw "cmake and ninja must be on PATH (pip install cmake ninja)." }

$build = Join-Path $root "app\build\llm-arm64"
$src = Join-Path $root "app\src\main\cpp"
& $cmake -S $src -B $build -G Ninja `
    "-DCMAKE_TOOLCHAIN_FILE=$Ndk\build\cmake\android.toolchain.cmake" `
    "-DCMAKE_MAKE_PROGRAM=$ninja" `
    "-DANDROID_ABI=arm64-v8a" `
    "-DANDROID_PLATFORM=android-26" `
    "-DCMAKE_BUILD_TYPE=Release" `
    "-DGGML_NATIVE=OFF" `
    "-DGGML_OPENMP=OFF"
if ($LASTEXITCODE -ne 0) { throw "cmake configure failed" }
& $cmake --build $build --target dastur_llm -j 8
if ($LASTEXITCODE -ne 0) { throw "cmake build failed" }
New-Item -ItemType Directory -Force $OutDir | Out-Null
Copy-Item (Join-Path $build "out\libdastur_llm.so") (Join-Path $OutDir "libdastur_llm.so") -Force
Write-Host "Built $(Join-Path $OutDir 'libdastur_llm.so')"
