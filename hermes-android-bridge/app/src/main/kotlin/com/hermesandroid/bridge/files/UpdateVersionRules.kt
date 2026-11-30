package com.hermesandroid.bridge.files

/**
 * W29 (P2d) — lexikografische Versions-Regel des Update-Checks, JVM-pur
 * (kein android.*-Import, rein-int-Kette) und damit unit-testbar ohne
 * Gradle/Robolectric (§JVM-Unit-Tests, UpdateVersionRulesTest).
 *
 * Verband (W29-Befund am UpdateCheck.performCheck): der alte Vergleich
 *     newest[0] <= installed[0] && newest[1] <= installed[1] && newest[2] <= installed[2]
 * ist KEIN lexikografischer Vergleich. installed 2.1.0 vs. newest 2.0.9:
 * die UND-Kette bricht an patch (9 <= 0 = false) → kein stiller Ausgang
 * → ein Update wird GEMELDET bei einer ÄLTEREN Version (false positive am
 * Down). Diese Fibel vergleicht major/minor/patch GETRENNT in
 * lexikografischer Kette.
 *
 * Das Suffix von versionName („X.Y.Z-flipsi“) ist hier NICHT Verband —
 * UpdateCheck.parseTriplet schneidet das erste d+.d+.d-Triplet heraus,
 * bevor diese Fibel die int[3]-Stellung sieht.
 */
object UpdateVersionRules {

    /**
     * true = [newest] ist WIRKLICH neuer als [installed] (lexikografisch):
     * major> | (major== && minor>) | (major== && minor== && patch>) —
     * Gleichstand in JESEM Anteil = false (keine eigene Version nachmelden).
     */
    fun isNewer(newest: IntArray, installed: IntArray): Boolean =
        newest[0] > installed[0] ||
            (newest[0] == installed[0] && newest[1] > installed[1]) ||
            (newest[0] == installed[0] && newest[1] == installed[1] &&
                newest[2] > installed[2])
}
