pluginManagement {
    resolutionStrategy.eachPlugin {
        if (requested.id.id in listOf("com.android.application", "com.android.library"))
            useModule("com.android.tools.build:gradle:8.10.1")
    }
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "PhoneSensorBridge"
include(":app", ":bridge", ":probe")


