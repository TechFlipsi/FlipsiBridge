// W30 M2 (Lane M2-K): :core — JVM-only Kernmodul nach Design-SSOT
// docs/w30-m2-core-extraction-design.md (§2 Modulgrenze, §4 Gradle-Wiring):
// PORTS-AND-ADAPTERS — alles, was Context/KeyStore/BuildConfig/R/Compose/Notifier
// braucht, bleibt Adapter im verbrauchenden App-Modul (§2). KEINE
// productFlavors, KEIN BuildConfig: das kotlin.jvm-Modul erzeugt EINE
// Artefakt-Linie für alle Varianten von :app/:wear (§4, Risiko 5).
//
// Plugin-Wiring exakt analog :wearcontract (bewiesene Vorlage): versionlose
// `id("org.jetbrains.kotlin.jvm")`-Deklaration — der Descriptor steckt im
// Root-Classpath-Artefakt (kotlin-gradle-plugin 2.0.21, W30-M1B-Beweis gegen
// den PC-Gradle-Cache: META-INF/gradle-plugins/org.jetbrains.kotlin.jvm.
// properties im kotlin-gradle-plugin-2.0.21-gradle85.jar). Der Root-Plugin-
// Block bleibt UNBERÜHRT (Muster M1).
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    // jvmTarget 17 — Parität zu app/wear/wearcontract (compileOptions 17).
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // SCOPES [K5] (Doc §4): Main-Code von :core nutzt gson (crypto/PhoneCryptoPeer,
    // client/CronAddRules) — daher MAIN-implementation, bewusst NICHT nur Test.
    implementation(libs.gson)
    // WS-/Spool-Kern ist Main-Code; okhttp-Literal analog dem okhttp-Literal in
    // :app (keine Katalog-Erweiterung), coroutines-core als Literal (Alias fehlt
    // im Katalog, Doc §4).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    // Nur Test-Scope (kein Main-Klasspfad): junit + coroutines-test. KEIN
    // robolectric — Robolectric-Tests bleiben in :app (Doc §6.4).
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
