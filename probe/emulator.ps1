param([string]$Serial="emulator-5592")
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot/..
if ($Serial -notmatch '^emulator-\d+$') { throw 'Emulator only' }
$adb = "$env:ANDROID_HOME/platform-tools/adb.exe"
$pkg = 'io.github.phonehwvalidation.ipc3'
if ((& $adb -s $Serial shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'Emulator only' }
if ((& $adb -s $Serial shell pm list packages -u --user 0) -contains "package:$pkg") { throw "Already installed" }
./build.ps1 -Probe -AndroidOnly
& $adb -s $Serial install -t probe/build/outputs/apk/debug/probe-debug.apk
if ($LASTEXITCODE) { throw 'Install failed' }
try {
    & $adb -s $Serial shell pm grant $pkg android.permission.CAMERA
    & $adb -s $Serial shell pm grant $pkg android.permission.RECORD_AUDIO
    $result = & $adb -s $Serial shell am instrument -w -r -e media emulator "$pkg/io.github.localsensorbridge.Probe"
    $result
    if (($result -join ' ') -notmatch 'PASS AudioRecord') { throw 'Media test failed' }
} finally {
    & $adb -s $Serial uninstall $pkg
}
