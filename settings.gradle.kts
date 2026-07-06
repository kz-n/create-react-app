pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
    // Versions are pinned here (not in the root build script) so that the
    // Android Gradle Plugin is only resolved when :app is actually included.
    plugins {
        id("com.android.application") version "8.5.2"
        id("org.jetbrains.kotlin.android") version "2.0.20"
        id("org.jetbrains.kotlin.jvm") version "2.0.20"
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "FlacSync"

include(":core")

// The :app module needs the Android SDK and Google's Maven repository.
// In restricted environments (no ANDROID_HOME and no local.properties) we still
// want `./gradlew :core:test` to work, so :app is only included when an SDK
// location is available (CI runners and Android Studio always have one).
val hasSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").let { it.exists() && it.readText().contains("sdk.dir") }

if (hasSdk) {
    include(":app")
} else {
    logger.lifecycle("Android SDK not found: building :core only. Set ANDROID_HOME to include :app.")
}
