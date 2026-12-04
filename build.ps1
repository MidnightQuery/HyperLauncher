# Windows equivalent of build.sh (no git-bash needed). Same inputs, same output: build/module.apk
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $MyInvocation.MyCommand.Path)

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME }
       elseif ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
       else { Join-Path $env:USERPROFILE 'Android\Sdk' }
$bt = Join-Path $sdk 'build-tools\36.0.0'
$platVer = if ($env:ANDROID_PLATFORM) { $env:ANDROID_PLATFORM } else { '36' }
$plat = Join-Path $sdk "platforms\android-$platVer\android.jar"
if (-not (Test-Path $plat)) {
    $newest = Get-ChildItem (Join-Path $sdk 'platforms') -Directory -ErrorAction SilentlyContinue |
        Sort-Object Name | Select-Object -Last 1
    if ($newest) { $plat = Join-Path $newest.FullName 'android.jar' }
}
if (-not (Test-Path $plat)) { throw "android.jar not found under $sdk\platforms" }
if (-not (Test-Path $bt)) { throw "build-tools not found: $bt" }

function Tool($name) {
    $p = Join-Path $bt $name
    if (Test-Path $p) { return $p }
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "tool not found: $name"
}

Remove-Item -Recurse -Force build -ErrorAction SilentlyContinue
New-Item -ItemType Directory build\classes, build\dex, build\stubs | Out-Null

# javac writes its warnings to stderr; build.sh filters the known ones too. Keep parity and do not
# let PowerShell turn a warning into a terminating error.
$stubs = Get-ChildItem stubs -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Set-Content -Encoding ASCII build\stubs.args ($stubs | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' })
$out = cmd /c "javac --release 17 -Xlint:-options -cp `"$plat`" -d build\stubs @build\stubs.args 2>&1"
$code = $LASTEXITCODE
$out | Where-Object { $_ -notmatch 'unknown enum|class file for|^warning:|^Note:' } | ForEach-Object { Write-Host $_ }
if ($code -ne 0) { throw 'javac stubs failed' }

& (Tool 'aapt2.exe') compile --dir res -o build\res.zip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }
& (Tool 'aapt2.exe') link -o build\base.apk -I $plat --manifest AndroidManifest.xml --min-sdk-version 34 --target-sdk-version 35 build\res.zip
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

$src = Get-ChildItem src -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Set-Content -Encoding ASCII build\src.args ($src | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' })
$cp = "build\stubs;$plat;libs\xposed-api.jar;libs\annotation.jar"
$out = cmd /c "javac --release 17 -Xlint:-options -cp `"$cp`" -d build\classes @build\src.args 2>&1"
$code = $LASTEXITCODE
$out | Where-Object { $_ -notmatch 'unknown enum|class file for|^warning:|^Note:' } | ForEach-Object { Write-Host $_ }
if ($code -ne 0) { throw 'javac src failed' }

$classes = Get-ChildItem build\classes -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& (Tool 'd8.bat') --release --min-api 34 --lib $plat --output build\dex $classes
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Copy-Item build\base.apk build\unsigned.apk
Push-Location build\dex
& jar uf ..\unsigned.apk classes.dex   # d8 may emit several dex files
Get-ChildItem *.dex | Where-Object { $_.Name -ne 'classes.dex' } |
    ForEach-Object { & jar uf ..\unsigned.apk $_.Name }
Pop-Location
Push-Location meta
& jar uf ..\build\unsigned.apk META-INF
Pop-Location

& (Tool 'zipalign.exe') -f -p 4 build\unsigned.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

if (-not (Test-Path debug.jks)) {
    & keytool -genkeypair -keystore debug.jks -storepass android -keypass android -alias k `
        -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=dev' | Out-Null
}
& (Tool 'apksigner.bat') sign --ks debug.jks --ks-pass pass:android --key-pass pass:android `
    --out build\module.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }
Write-Host 'built build/module.apk'
