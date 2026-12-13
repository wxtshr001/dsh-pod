#requires -Version 7.4
param(
    [string]$Aar = 'bridge/build/outputs/aar/bridge-release.aar',
    [string]$Python = "$HOME/miniforge3/envs/slidelingua/python.exe",
    [string]$Keystore = "$HOME/.android/debug.keystore"
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-Location -LiteralPath "$PSScriptRoot/../.."
$bt = "$env:ANDROID_HOME/build-tools/36.0.0"
$android = "$env:ANDROID_HOME/platforms/android-36/android.jar"
$stock = 'build/dsh-original.apk'
$out = 'build/dsh-side'
New-Item -ItemType Directory -Force "$out/page-dex" | Out-Null
& "$env:ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer.bat" manifest print $stock > "$out/stock.xml"
& "$bt/aapt2.exe" dump resources $stock > "$out/appres.txt"
& "$bt/aapt2.exe" dump resources $android > "$out/sysres.txt"
& $Python -X utf8 "$PSScriptRoot/link.py"
tar.exe -xf $Aar -C $out classes.jar jni/arm64-v8a/libphonehw_host.so jni/arm64-v8a/libphonehw_runner.so
& "$bt/d8.bat" --min-api 31 --lib $android --output "$out/page-dex" "$out/classes.jar"
if (Test-Path "$out/page-dex/classes2.dex") { throw 'Expected a single bridge DEX' }
& $Python -X utf8 "$PSScriptRoot/pack.py"
& "$bt/zipalign.exe" -P 16 -f 4 "$out/dsh-unsigned.apk" "$out/dsh-aligned.apk"
& "$bt/apksigner.bat" sign --ks $Keystore --out "$out/DSH-Go-PhoneHW.apk" "$out/dsh-aligned.apk"
& "$bt/apksigner.bat" verify "$out/DSH-Go-PhoneHW.apk"
Get-FileHash $stock, $Aar, "$out/DSH-Go-PhoneHW.apk" | Format-List Path, Hash
