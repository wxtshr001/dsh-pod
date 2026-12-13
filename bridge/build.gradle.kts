plugins { id("com.android.library") version "8.10.1" }
android {
    namespace = "io.github.localsensorbridge"
    compileSdk = 36
    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.srcDir("../app/src/main/java")
        jniLibs.srcDir("../build/host")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild") { dependsOn(rootProject.tasks.named("buildPhoneHw")) }
