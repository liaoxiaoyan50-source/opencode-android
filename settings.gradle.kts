// settings.gradle.kts — 根工程配置（功能块与 app/build.gradle.kts 头注释定稿一致；gradle wrapper 8.7+）
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.20" apply false   // Kotlin 2.0 Compose 编译器
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Match Robolectric's CI guidance: fetch its large Android SDK jars from Google's
        // Maven Central mirror first, then fall back to Maven Central if the mirror is not synced yet.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "MavenCentralGoogleMirror"
            content {
                includeModule("org.robolectric", "android-all")
                includeModule("org.robolectric", "android-all-instrumented")
            }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "OpenCodeMobile"
include(":app")
