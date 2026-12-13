plugins { id("com.android.application") version "8.10.1" }
android {
    namespace = "io.github.phonehwvalidation.ipc3"
    compileSdk = 36
    defaultConfig { minSdk = 31; targetSdk = 28 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].jniLibs.srcDir("../../dsh-gpu-experiment/.cache/jniLibs")
    sourceSets["main"].jniLibs.srcDir("../build/probe-libs")
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.keepDebugSymbols.add("**/*.so")
}
dependencies { implementation(project(":bridge")) }
