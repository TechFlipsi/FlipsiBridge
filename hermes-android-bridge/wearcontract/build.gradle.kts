// W30 M1 (Lane C1): :wearcontract — JVM-only Sync-Vertragsmodul nach Design-SSOT
// (docs/w30-wear-sync-contract.md): Frames als reine data classes, Transport-
// Interface, Zustands-/PIN-/TCP-Frame-Regeln. KEINE Android-Abhängigkeit, keine
// UI-Strings; der Haupt-Quellbereich bleibt serialisierungs-frei (Gson nur für
// die Tests, die App-Spiegel serialisieren).
//
// Plugin-Wiring analog Bestand (app/wear lösen ihre Plugin-Versionen im Root-
// auf), mit einer bewussten Ausnahme: der Root-Plugin-Block trägt nur AGP +
// kotlin.android + compose — KEIN kotlin-jvm. Der Brief (git add NUR die
// Wire-Pfade) schließt eine Root-Gradle-Änderung aus, deshalb pinnt DAS Modul
// die JVM-Plugin-Version selbst — exakt auf die Repo-Linie Kotlin 2.0.21
// (root/build.gradle.kts), damit keine zweite Kotlin-Metadaten-Linie entsteht.
// Der Versionskatalog (gradle/libs.versions.toml) wird ohne explizite Erklärung
// bereitgestellt (Gradle-Konvention, wie in app/wear).
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    // W30-M1B-Compile-Fix: versionlose Deklaration analog app/wear — das
    // kotlin.jvm-Descriptor steckt im kotlin-gradle-plugin-Artefakt, das der
    // Root-Block (org.jetbrains.kotlin.android 2.0.21, apply false) bereits auf
    // den Buildscript-Classpath bringt. Die versionspinnte Modul-Deklaration
    // scheiterte an Gradles Kompatibilitäts-Check („already on the classpath
    // with an unknown version"). Beweis: Probe gegen den PC-Gradle-Cache
    // (META-INF/gradle-plugins/org.jetbrains.kotlin.jvm.properties im
    // kotlin-gradle-plugin-2.0.21-gradle85.jar).
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    // jvmTarget 17 — Parität zu app/wear (compileOptions/kotlinOptions = 17).
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Brief-Bestand: Tests nutzen den BESTEHENDEN Versionskatalog-Alias junit
    // (4.13.2) und den BESTEHENDEN gson-Alias (2.10.1 — Pin lag bereits im
    // Katalog aus der app-Nutzung; kein neuer Pin nötig).
    testImplementation(libs.junit)
    testImplementation(libs.gson)
}
