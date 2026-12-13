# Run from the repository root against an unlocked, debug-signed DSH Go test device.
param(
    [string]$Python = "$HOME/miniforge3/python.exe",
    [ValidateSet('motion','sensors','imaging','gpu','mixed','audio','preview','desktop')]
    [string[]]$Suites = @('motion','sensors','imaging','gpu','mixed','audio','preview')
)
$ErrorActionPreference = 'Stop'
$pkg = 'io.github.ccch1mneyyy.dsh_app.test'
$test = 'io.github.phonehwvalidation.check5'
$guest = 'files/runtime/rootfs/tmp/phonehw-check5'
$tmp = '/data/local/tmp/' + [guid]::NewGuid().ToString('N')
$dir = 'build/hwdiag'
$bt = "$env:ANDROID_HOME/build-tools/36.0.0"
$sdk = "$env:ANDROID_HOME/platforms/android-36/android.jar"
$ndk = "$env:ANDROID_HOME/ndk/27.2.12479018"
$java = "$env:JAVA_HOME/bin"
function Assert-DeviceCheck([string]$step) {
    if ($LASTEXITCODE) { throw "Hardware check failed at $step" }
}

adb shell "run-as $pkg test -f files/runtime/rootfs/opt/phonehw/libphonehw.so.3"
Assert-DeviceCheck 'DSH Go test package with Ubuntu SDK'
if (adb shell "pm path $test") { throw 'Test instrumentation already present' }
New-Item -ItemType Directory -Force "$dir/classes" | Out-Null
tar.exe -xf build/phonehw-release.aar -C $dir classes.jar
Assert-DeviceCheck 'bridge classes'
& "$ndk/shader-tools/windows-x86_64/glslc.exe" tests/hardware/yuv.comp -o "$dir/yuv.spv"
Assert-DeviceCheck 'shader'
& $Python tests/hardware/prepare.py
Assert-DeviceCheck 'YUV kernel'
foreach ($entry in @{'gpu'='plugins/examples/gpu/plugin.c';'yuv'="$dir/yuv.c"}.GetEnumerator()) {
    & "$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe" --target=aarch64-linux-android31 -Iubuntu/native -std=c11 -O2 -fPIC -Wall -Wextra -Werror -shared $entry.Value -lvulkan '-Wl,--no-undefined' '-Wl,-z,max-page-size=16384' -o "$dir/$($entry.Key).so"
    Assert-DeviceCheck $entry.Key
}
& "$java/javac.exe" -encoding UTF-8 -cp "$sdk;$dir/classes.jar" --release 17 -d "$dir/classes" tests/hardware/HardwareCheck.java
Assert-DeviceCheck 'javac'
& "$java/jar.exe" cf "$dir/check.jar" -C "$dir/classes" .
Assert-DeviceCheck 'jar'
& "$bt/d8.bat" --lib $sdk --classpath "$dir/classes.jar" --min-api 31 --output $dir "$dir/check.jar"
Assert-DeviceCheck 'd8'
& "$bt/aapt2.exe" link -I $sdk --manifest tests/hardware/AndroidManifest.xml -o "$dir/raw.apk"
Assert-DeviceCheck 'manifest'
& "$java/jar.exe" uf "$dir/raw.apk" -C $dir classes.dex
Assert-DeviceCheck 'bundle'
& "$bt/zipalign.exe" -f 4 "$dir/raw.apk" "$dir/aligned.apk"
Assert-DeviceCheck 'align'
& "$bt/apksigner.bat" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$dir/test.apk" "$dir/aligned.apk"
Assert-DeviceCheck 'sign'
tar.exe --exclude=__pycache__ -cf "$dir/guest.tar" -C ubuntu phonehw -C ../tests/hardware check.py -C ../../build/hwdiag gpu.so yuv.so -C ../../dsh-go/skills/phonehw-native/assets/camera/assets filter.glsl
Assert-DeviceCheck 'guest archive'

adb shell "run-as $pkg mkdir -m 700 $guest"
Assert-DeviceCheck 'new guest directory'
$installed = $false
try {
    adb push "$dir/guest.tar" $tmp
    Assert-DeviceCheck 'upload'
    adb shell "cat $tmp | run-as $pkg tar xf - -C $guest"
    Assert-DeviceCheck 'unpack'
    adb install --user 0 --no-incremental -t "$dir/test.apk"
    Assert-DeviceCheck 'install'
    $installed = $true
    foreach ($suite in $Suites) {
        adb shell input keyevent 224
        $log = adb shell "am instrument -w --user 0 -e suite $suite $test/io.github.localsensorbridge.HardwareCheck"
        $log | Tee-Object -FilePath "$dir/$suite.log"
        if ($LASTEXITCODE -or !($log -match '^PASS ') -or $log -match 'FAIL|INSTRUMENTATION_') {
            throw "Check $dir/$suite.log"
        }
    }
} finally {
    adb shell "rm -f $tmp"
    adb shell "run-as $pkg rm -rf $guest"
    if ($installed) { adb uninstall $test }
}
