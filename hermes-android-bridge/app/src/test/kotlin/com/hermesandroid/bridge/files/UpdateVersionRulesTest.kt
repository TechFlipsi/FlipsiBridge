package com.hermesandroid.bridge.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W29 (P2d) — lexikografische Versions-Kette [UpdateVersionRules.isNewer],
 * JVM-pur-Test (kein Robolectric): je Anteil getrennt, Down-/Gleich-/Up-Fälle.
 *
 * Die Alte-Verband-Fälle dokumentieren den W29-Befund:
 * die FÄLSCHLICHE Kette (UND über <= aller Anteile) meldete am Down
 * (installed 2.1.0 vs. newest 2.0.9) fälschlich Update — die neue Kette
 * verlangt WIRKLICHE lexikografische Neuerheit.
 */
class UpdateVersionRulesTest {

    /** int[3]-Kurzform je Testfall. */
    private fun v(vararg t: Int): IntArray = t

    // ── echte lexikografische Fälle ─────────────────────────────────────────

    @Test fun `newer je Major`() = assertTrue(UpdateVersionRules.isNewer(v(2, 0, 0), v(1, 9, 9)))

    @Test fun `newer je Minor`() = assertTrue(UpdateVersionRules.isNewer(v(2, 1, 0), v(2, 0, 9)))

    @Test fun `newer je Patch`() = assertTrue(UpdateVersionRules.isNewer(v(2, 0, 1), v(2, 0, 0)))

    @Test fun `gleiche Version meldet kein Update`() = assertFalse(UpdateVersionRules.isNewer(v(2, 1, 0), v(2, 1, 0)))

    @Test fun `Down am Major ist still`() = assertFalse(UpdateVersionRules.isNewer(v(1, 0, 9), v(2, 0, 0)))

    @Test fun `Down am Minor ist still`() = assertFalse(UpdateVersionRules.isNewer(v(2, 0, 9), v(2, 1, 0)))

    // ── W29-Befund: der FÄLSCHE Alte-Verband-Fall (false positive am Down) ──

    @Test fun `Down am Patch (2_1_0 zu 2_0_9) bleibt still — Bug-Fall`() =
        assertFalse(UpdateVersionRules.isNewer(v(2, 0, 9), v(2, 1, 0)))

    @Test fun `gleiches Format 0_0_0 bleibt still`() =
        assertFalse(UpdateVersionRules.isNewer(v(0, 0, 0), v(0, 0, 0)))

    /** Die FÄLSCHE Formel (Vergleichs-Fibel vor dem Fix) — beweist den Bug. */
    @Test fun `alte UND-Kette meldete am Down fälschlich (Bug-Nachweis)`() {
        fun oldIsNewerLike(newest: IntArray, installed: IntArray): Boolean =
            !(newest[0] <= installed[0] && newest[1] <= installed[1] && newest[2] <= installed[2])
        // installed 2.1.0, newest 2.0.9 → alt meldete fälschlich Update:
        assertTrue(oldIsNewerLike(v(2, 0, 9), v(2, 1, 0)))
        // die neue Kette hält dieselbe Stellung still:
        assertFalse(UpdateVersionRules.isNewer(v(2, 0, 9), v(2, 1, 0)))
        assertEquals(
            "alt ≠ neu genau am Bug-Fall",
            oldIsNewerLike(v(2, 0, 9), v(2, 1, 0)),
            !UpdateVersionRules.isNewer(v(2, 0, 9), v(2, 1, 0)),
        )
    }
}
