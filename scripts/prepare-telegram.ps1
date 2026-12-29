# Run after resolving the base Android project once (AndroidX annotations).
$ErrorActionPreference = 'Stop'
$zip = "$env:TEMP\dastur-tdlib-1.8.70.zip"
$sha = '2afded561d458183fe71de7a5cca37efda4e8f3e1b246ac6b62020729d20da8b'
if (!(Test-Path $zip)) {
    Invoke-WebRequest 'https://github.com/codaki-apps/tdlib-android/releases/download/tdlib-1.8.70-c8828d5/tdlib-android-tdlib-1.8.70-c8828d5.zip' -OutFile $zip
}
if ((Get-FileHash $zip).Hash -ne $sha) { throw 'TDLib release checksum mismatch' }
$dir = Join-Path $PSScriptRoot '..\app\.tdlib'
$stage = Join-Path $env:TEMP ("td-" + [guid]::NewGuid())
Expand-Archive -LiteralPath $zip -DestinationPath $stage
$annotations = Get-ChildItem "$HOME\.gradle\caches\modules-2\files-2.1\androidx.annotation\annotation-jvm" -Recurse -Filter 'annotation-jvm-*.jar' | Select-Object -First 1
if (!$annotations) { throw 'Missing androidx annotation-jvm in Gradle cache' }
$java = Get-ChildItem "$stage\java\org\drinkless\tdlib" -Filter '*.java'
New-Item -ItemType Directory -Force "$stage\classes","$dir\jniLibs\arm64-v8a","$dir\assets\licenses" | Out-Null
& javac -encoding UTF-8 --release 8 -nowarn -classpath $annotations.FullName -d "$stage\classes" $java.FullName
if ($LASTEXITCODE) {throw 'Failed to compile TDLib'}
& jar cf "$dir\tdlib.jar" -C "$stage\classes" .
if ($LASTEXITCODE) {throw 'Failed to create TDLib jar'}
Copy-Item -LiteralPath "$stage\jniLibs\arm64-v8a\libtdjni.so" -Destination "$dir\jniLibs\arm64-v8a"
Copy-Item "$stage\LICENSES\*" -Destination "$dir\assets\licenses"
Copy-Item -LiteralPath "$stage\BUILD-INFO.json" -Destination "$dir\assets\licenses"
