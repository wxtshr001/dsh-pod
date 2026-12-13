plugins {
    id("com.android.application") version "8.10.1"
}

android {
    namespace = "io.github.localsensorbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.localsensorbridge"
        minSdk = 31
        targetSdk = 35
        versionCode = 3
        versionName = "0.3"
    }

    sourceSets["main"].jniLibs.srcDir("../build/host")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

if (providers.gradleProperty("phonehwQnn").orNull == "true") {
    apply(from = rootProject.file("compute/qnn.gradle"))
}

tasks.named("preBuild") { dependsOn(rootProject.tasks.named("buildPhoneHw")) }
android.packaging.jniLibs.useLegacyPackaging = true
