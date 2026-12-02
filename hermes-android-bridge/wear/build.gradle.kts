import java.util.Properties

// W30 M0 (Lane 1): :wear-Modul — Chat-Only-Uhr-App (Roadmap-WEAROS-v3, Runde 3).
// Plugin-Setup 1:1 gespiegelt aus app/build.gradle.kts; die Plugin-Versionen lösen
// im Root-Plugin-Block auf (AGP 8.9.1, Kotlin 2.0.21, Compose-Compiler via
// org.jetbrains.kotlin.plugin.compose). KEINE Edition-Flavors: die DUAL-EDITION ist
// eine Handy-Angelegenheit, die Uhr-APK läuft GitHub-/Sideload-Route.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.hermesandroid.bridge.wear"
    compileSdk = 36

    defaultConfig {
        // APPID ≠ NAMESPACE (Brief M0-Lane1 §A): applicationId analog Handy-App
        // (at.flipsi.bridge.wear), Code lebt unter com.hermesandroid.bridge.wear.
        applicationId = "at.flipsi.bridge.wear"
        minSdk = 30
        // Bewusst 34 wie die Handy-GitHub-Edition (targetSdk-Sprünge werden pro
        // App getrennt gezogen; compileSdk 36 ist nur für Bibliotheksauswahl).
        targetSdk = 34
        // W30 M0: EIGENSTÄNDIGER Uhr-Zähler — der Handy-versionCode (vc61/124) wird
        // NICHT angerührt (Brief: kein app-version bump).
        versionCode = 2
        versionName = "0.1.1"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Release-Signierung nur, wenn der Keystore lokal vorhanden ist —
            // exists-Gate-Muster 1:1 aus app/build.gradle.kts. Die Props liegen
            // außerhalb des Repos (/root/keystores/flipsibridge.signing.properties;
            // kibot-agnostisch geschrieben — am PC löst der Pfad relativ zum
            // Projekt auf C:\root\keystores auf) und werden NIEMALS committet.
            // Ohne Keystore: Release bleibt unsigniert, aber baut durch.
            val signingPropsFile = file("/root/keystores/flipsibridge.signing.properties")
            if (signingPropsFile.exists()) {
                val signingProps = Properties().apply {
                    signingPropsFile.inputStream().use { load(it) }
                }
                signingConfig = signingConfigs.create("release") {
                    storeFile = file(signingProps["storeFile"] as String)
                    storePassword = signingProps["storePassword"] as String
                    keyAlias = signingProps["keyAlias"] as String
                    keyPassword = signingProps["keyPassword"] as String
                }
            }
        }
    }

    // APK-Name analog app: `flipsibridge-wear-<version>.apk` statt des Defaults
    // `wear-release-unsigned.apk` / `wear-debug.apk` — gleiche Konvention wie das
    // Handy-Artefakt (kein Flavor-Suffix, weil das Uhr-Modul keine Editionen hat).
    applicationVariants.all {
        val variant = this
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                .outputFileName = "flipsibridge-wear-${variant.versionName}.apk"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    // W30 Welle 9 (Runde 2): lintVitalRelease-Alt-Stand registriert via
    // lint-baseline (Gradle-Vorschlags-Route aus dem lintVital-Bau-Log).
    // Alt-Fall: InvalidFragmentVersionForActivityResult @ MainActivity:122
    // (registerForActivityResult + Fragment < 1.3.0, nicht Wellen-9-Code).
    // Neue Lint-Vital-Fälle bleiben deadly (Baseline deckt nur den Alt-Stand).
    lint {
        baseline = file("lint-baseline.xml")
    }
}

dependencies {
    // Compose-Stack — identischer BOM-Pin wie das App-Modul (compat-Kette aus dem
    // Versionskatalog: Kotlin 2.0.21 + BOM 2024.09.03 + wear-compose 1.4.1).
    implementation(platform(libs.compose.bom))
    // Wear-Material (M0: EIN Screen) + Wear-Foundation über dieselbe 1.4.1-Linie.
    implementation(libs.wear.compose.material)
    implementation(libs.wear.compose.foundation)
    // Wear-Preview-Tooling nur für den Debug-IDE-Hinblick (M1 baut @Preview ein).
    debugImplementation(libs.wear.compose.ui.tooling.preview)
    // DataLayer (MessageClient/CapabilityClient) — dieselbe API wie auf der
    // Handy-Seite; Query-Pfade im Versionskatalog piniert.
    implementation(libs.play.services.wearable)
    // ComponentActivity als Compose-Host (MainActivity).
    implementation(libs.activity.compose)
    // Coroutines (StateFlows + Tasks.await in Hintergrund-Koroutinen).
    implementation(libs.kotlinx.coroutines.android)

    // W30 M1 (Lane C1): :wearcontract — JVM-only Sync-Vertrag (Frames,
    // WearTransport, Zustands-/PIN-/TCP-Frame-Regeln; Design-SSOT
    // docs/w30-wear-sync-contract.md). Die Nutzung folgt in Welle 2
    // (Drill-Auswahl → DataLayerTransportWatch/TcpClientTransport).
    implementation(project(":wearcontract"))

    // W30 M2 S7 (Lane M2-K): :wear hängt an :core — JVM-only Kernmodul
    // (crypto/, client/Regelschicht, HistorySeal-Spool, Engine-Ports;
    // Design-SSOT docs/w30-m2-core-extraction-design.md §5 S7/§4). Der
    // Compile-Nachweis ist Gate G3 der PC-Bau-Welle (gradlew :wear:assembleDebug);
    // der Nutzungscode (Watch-Transport über :core-Klassen) ist Welle 2 von M2.
    implementation(project(":core"))
    // w30-w11 Fix-R1: okhttp-Classpath-Lücke der :core-Client-API (WearRelayOkHttpWire
    // exponiert okhttp3-Typen in Signaturen; :wear compileDebugKotlin brach mit
    // „Cannot access class okhttp3.OkHttpClient" an WearChatViewModel.kt:277).
    // Literal analog :core (:core/build.gradle.kts) — PC-Bau-Welle-Beweis.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // w30-w13 Fix-R1: gson-Classpath-Lücke im :wear-TEST-Quellstand (Welle 12
    // H-2-Test WearOwnModeStartTest implementiert WearRelayWire.getJson ->
    // JsonObject-Signatur aus :core; :core gson ist implementation-internal,
    // :wear compileDebugUnitTestKotlin brach mit 'Unresolved reference gson'
    // an WearOwnModeStartTest.kt:7/85). Katalog-Testanalog (2.10.1 = :core-Pin).
    testImplementation(libs.gson)
    testImplementation(libs.junit)
}
