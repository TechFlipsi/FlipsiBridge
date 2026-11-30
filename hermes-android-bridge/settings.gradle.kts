pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "hermes-android-bridge"
// W30 M0 (Lane 1): :wear-Modul (Uhr-App-Gerüst, Roadmap-WEAROS-v3 M0) —
// die Plugin-Versionen lösen weiterhin im Root-plugin-Block auf (AGP 8.9.1 /
// Kotlin 2.0.21 / Compose-Compiler-Plugin), das Modul selbst piniert nichts.
include(":app")
include(":wear")
