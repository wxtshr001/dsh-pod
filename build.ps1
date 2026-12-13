param([switch]$Probe, [switch]$Qnn, [switch]$AndroidOnly)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
if (!$env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr' }
$env:GRADLE_USER_HOME = "$HOME/.gradle"
$toolchain = "$env:ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/windows-x86_64/bin"
New-Item -ItemType Directory -Force build | Out-Null
$common = @('-std=c11','-O2','-fPIC','-Wall','-Wextra','-Werror','-Iubuntu/native')
$tasks = @(':app:assembleDebug', ':bridge:assembleRelease')
if ($Probe) {
    New-Item -ItemType Directory -Force build/probe-libs/x86_64 | Out-Null
    & "$toolchain/clang.exe" --target=x86_64-linux-android31 @common -shared app/src/main/cpp/host.c ubuntu/native/phonehw.c probe/media.c -landroid "-Wl,-z,max-page-size=16384" -o build/probe-libs/x86_64/libphonehw_host.so
    if ($LASTEXITCODE) { throw "Emulator JNI compile failed" }
    $tasks += ':probe:assembleDebug'
}
if ($Qnn) { $tasks += @('-PphonehwQnn=true','-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=768m','--stacktrace') }
& ./gradlew.bat --offline --console=plain @tasks
if ($LASTEXITCODE) { throw "Gradle build failed" }
Copy-Item bridge/build/outputs/aar/bridge-release.aar build/phonehw-release.aar
$apk = if ($Qnn) { "phonehw-qnn-debug.apk" } else { "phonehw-debug.apk" }
Copy-Item app/build/outputs/apk/debug/app-debug.apk "build/$apk"
if ($AndroidOnly) { return }

$sysroot = (Resolve-Path "../dsh-gpu-experiment/compute/build/sysroot").Path
$lib = "$sysroot/usr/lib/aarch64-linux-gnu"
$guest = @('--target=aarch64-linux-gnu',"--sysroot=$sysroot",'-isystem',"$sysroot/usr/include/aarch64-linux-gnu",'-idirafter',"$toolchain/../sysroot/usr/include/aarch64-linux-android",'-idirafter',"$toolchain/../sysroot/usr/include")
& "$toolchain/clang.exe" @guest @common -c ubuntu/native/phonehw.c -o build/client.o
if ($LASTEXITCODE) { throw "guest client compile failed" }
& "$toolchain/ld.lld.exe" -m aarch64elf -shared -soname libphonehw.so.3 --no-undefined build/client.o "$lib/libc.so.6" -o build/libphonehw.so.3
if ($LASTEXITCODE) { throw "guest link failed" }
& tar.exe --exclude=__pycache__ -czf build/phonehw-ubuntu-0.3.tar.gz -C ubuntu install.sh phonehw-cli phone_sensors.py phonehw.dsh.patch.yml README.md native phonehw -C ../build libphonehw.so.3 -C ../dsh-go ac-remote
if ($LASTEXITCODE) { throw "guest SDK archive failed" }
if ($Probe) {
    foreach ($test in @("guest", "plugin", "page")) {
        & "$toolchain/clang.exe" @guest @common -c "probe/$test.c" -o "build/$test.o"
        if ($LASTEXITCODE) { throw "guest test compile failed" }
        & "$toolchain/ld.lld.exe" -m aarch64elf -pie --dynamic-linker=/lib/ld-linux-aarch64.so.1 "$lib/Scrt1.o" "$lib/crti.o" "build/$test.o" build/libphonehw.so.3 "$lib/libc.so.6" "$lib/crtn.o" -o "build/$test"
        if ($LASTEXITCODE) { throw "guest test link failed" }
    }
}

