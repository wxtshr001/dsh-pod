// Shared JNI target for the standalone APK and the DSH Go AAR.
val buildPhoneHw by tasks.registering(Exec::class) {
    val os = System.getProperty("os.name")
    val host = when {
        os.startsWith("Windows") -> "windows-x86_64"
        os.startsWith("Mac") -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    val clang = if (host.startsWith("windows")) "clang.exe" else "clang"
    val sdk = providers.environmentVariable("ANDROID_HOME")
        .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
        .orElse(providers.provider {
            val local = java.util.Properties()
            rootProject.file("local.properties").inputStream().use { local.load(it) }
            local.getProperty("sdk.dir") ?: error("Set ANDROID_HOME or sdk.dir")
        }).get()
    val compiler = file("$sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/$host/bin/$clang")
    val target = layout.buildDirectory.file("host/arm64-v8a/libphonehw_host.so").get().asFile
    inputs.files(compiler, "app/src/main/cpp/host.c", "ubuntu/native/wire.h")
    outputs.file(target)
    doFirst { target.parentFile.mkdirs() }
    commandLine(compiler, "--target=aarch64-linux-android31", "-std=c11", "-O2", "-fPIC",
        "-Wall", "-Wextra", "-Werror", "-Iubuntu/native", "-shared", "app/src/main/cpp/host.c",
        "-landroid", "-Wl,-z,max-page-size=16384", "-o", target)
}

val buildPluginRunner by tasks.registering(Exec::class) {
    val target = layout.buildDirectory.file("host/arm64-v8a/libphonehw_runner.so").get().asFile
    val compiler = buildPhoneHw.get().executable!!
    inputs.files(compiler, "app/src/main/cpp/runner.c", "app/src/main/cpp/session.c", "ubuntu/native/phonehw_plugin.h")
    outputs.file(target)
    doFirst { target.parentFile.mkdirs() }
    commandLine(compiler, "--target=aarch64-linux-android31", "-O2", "-fPIE", "-pie",
        "-Wall", "-Wextra", "-Werror", "-Iubuntu/native", "app/src/main/cpp/runner.c",
        "app/src/main/cpp/session.c", "-landroid", "-ldl", "-llog", "-Wl,-z,max-page-size=16384", "-o", target)
}
buildPhoneHw.configure { dependsOn(buildPluginRunner) }
