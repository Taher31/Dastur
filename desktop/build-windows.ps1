# Builds the portable Windows app "دستور نسخه دسکتاپ" (DasturDesktop.exe) with PyInstaller.
# Usage: .\desktop\build-windows.ps1 -Python <python.exe> [-Version 1.2.0] [-SkipInstall]
param(
    [string]$Python = "python",
    [string]$Version = "1.2.0",
    [switch]$SkipInstall
)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent $here
$modelSrc = Join-Path $root 'app\src\main\assets\shenava'
$stageModels = Join-Path $here 'build\stage\models\shenava'
$distPath = Join-Path $here 'build\dist'
$workPath = Join-Path $here 'build\work'
$specPath = Join-Path $here 'build'
$outDir = Join-Path $distPath 'DasturDesktop'

$need = 'encoder.int4.onnx', 'decoder.int8.onnx', 'joiner.int8.onnx', 'tokens.txt', 'LICENSE-model.txt'
foreach ($f in $need) {
    if (-not (Test-Path (Join-Path $modelSrc $f))) { throw "Model file missing: $modelSrc\$f" }
}
New-Item -ItemType Directory -Force $stageModels | Out-Null
foreach ($f in $need) { Copy-Item (Join-Path $modelSrc $f) (Join-Path $stageModels $f) -Force }

if (-not $SkipInstall) {
    & $Python -m pip install --disable-pip-version-check -r (Join-Path $here 'requirements.txt') pyinstaller
    if ($LASTEXITCODE -ne 0) { throw "pip install failed" }
}

if (Test-Path $workPath) { Remove-Item $workPath -Recurse -Force }
if (Test-Path $distPath) { Remove-Item $distPath -Recurse -Force }

$args = @(
    '-m', 'PyInstaller',
    '--noconfirm', '--clean', '--windowed',
    '--name', 'DasturDesktop',
    '--icon', (Join-Path $here 'assets\dastur.ico'),
    '--version-file', (Join-Path $here 'version_info.txt'),
    '--distpath', $distPath,
    '--workpath', $workPath,
    '--specpath', $specPath,
    '--add-data', "$stageModels;models\shenava",
    '--add-data', "$(Join-Path $here 'assets');assets",
    '--collect-all', 'sherpa_onnx',
    '--collect-all', 'sounddevice',
    '--collect-submodules', 'pystray',
    '--collect-submodules', 'keyboard',
    '--hidden-import', 'PIL.ImageTk',
    '--hidden-import', 'PIL._tkinter_finder',
    '--hidden-import', 'PIL.ImageDraw',
    (Join-Path $here 'dastur_desktop.py')
)
& $Python @args
if ($LASTEXITCODE -ne 0) { throw "PyInstaller failed" }

# Documentation and license next to the exe
Copy-Item (Join-Path $root 'LICENSE') (Join-Path $outDir 'LICENSE.txt') -Force
Copy-Item (Join-Path $here 'README.fa.md') (Join-Path $outDir 'README-FA.txt') -Force

# Publish into the repo's dist/ folder and zip it.
$distRoot = Join-Path $root 'dist'
New-Item -ItemType Directory -Force $distRoot | Out-Null
$publicDir = Join-Path $distRoot 'DasturDesktop'
$existingExe = Join-Path $publicDir 'DasturDesktop.exe'
$locked = $false
if (Test-Path $existingExe) {
    try {
        $fs = [System.IO.File]::Open($existingExe, 'Open', 'ReadWrite', 'None')
        $fs.Close()
    } catch {
        $locked = $true
    }
}
if ($locked) {
    $publicDir = Join-Path $distRoot "DasturDesktop-$Version"
    if (Test-Path $publicDir) { Remove-Item $publicDir -Recurse -Force }
    Copy-Item $outDir $publicDir -Recurse -Force
    Write-Warning "dist\DasturDesktop is in use (running exe); published to $publicDir instead."
} else {
    if (Test-Path $publicDir) { Remove-Item $publicDir -Recurse -Force }
    Copy-Item $outDir $publicDir -Recurse -Force
}
$zipPath = Join-Path $distRoot "DasturDesktop-$Version-win64.zip"
if (Test-Path $zipPath) { Remove-Item $zipPath -Force }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($outDir, $zipPath, [System.IO.Compression.CompressionLevel]::Optimal, $true)
Write-Host "Built: $outDir"
Write-Host "Published: $publicDir"
Write-Host "Zip: $zipPath ($([math]::Round((Get-Item $zipPath).Length / 1MB, 1)) MB)"
