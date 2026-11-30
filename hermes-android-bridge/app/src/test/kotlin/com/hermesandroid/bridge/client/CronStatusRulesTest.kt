package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
import com.hermesandroid.bridge.ui.dashboard.DashboardRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W29 (SUB-F) — Kappen-Verband [CronStatusRules.jobsTruncated] +
 * [CronStatusRules.replaceAgentTruncated], JVM-pur-Test (kein Robolectric).
 *
 * Strohmann-Garde (immer-on GSON-ASBOOLEAN-KOERZION): der Gson koerziert
 * einen String-Primitiv still zu bool — "true" (→ Boolean.parseBoolean)
 * zählt hier NICHT, nur ein ECHTES JSON-true.
 */
class CronStatusRulesTest {

    private fun frame(vararg pairs: Pair<String, Any>): JsonObject {
        val json = JsonObject()
        for ((k, v) in pairs) {
            when (v) {
                is Boolean -> json.addProperty(k, v)
                is Number -> json.addProperty(k, v)
                is String -> json.addProperty(k, v)
                is JsonObject -> json.add(k, v)
            }
        }
        return json
    }

    // ── jobsTruncated — strikt ──────────────────────────────────────────────

    @Test fun `echtes true zählt`() =
        assertTrue(CronStatusRules.jobsTruncated(frame("jobs_truncated" to true)))

    @Test fun `abwesend heißt vollständig`() =
        assertFalse(CronStatusRules.jobsTruncated(frame()))

    @Test fun `boolesches false heißt vollständig`() =
        assertFalse(CronStatusRules.jobsTruncated(frame("jobs_truncated" to false)))

    @Test fun `String-primitive true wird NICHT koerziert (Strohmann-Garde)`() =
        assertFalse(CronStatusRules.jobsTruncated(frame("jobs_truncated" to "true")))

    @Test fun `Zahl wird nicht koerziert`() =
        assertFalse(CronStatusRules.jobsTruncated(frame("jobs_truncated" to 1)))

    @Test fun `Objekt-Feld heißt vollständig (fail-soft)`() {
        val json = frame()
        json.add("jobs_truncated", JsonObject())
        assertFalse(CronStatusRules.jobsTruncated(json))
    }

    // ── replaceAgentTruncated — REPLACE je Frame ────────────────────────────

    @Test fun `Flag markiert den Agenten`() {
        val next = CronStatusRules.replaceAgentTruncated(emptySet(), "agent-a", true)
        assertEquals(setOf("agent-a"), next)
    }

    @Test fun `Merker bleibt idempotent je wiederholtem Frame`() {
        val next = CronStatusRules.replaceAgentTruncated(setOf("agent-a"), "agent-a", true)
        assertEquals(setOf("agent-a"), next)
    }

    @Test fun `Frame ohne Flag räumt NUR DESSEN Agenten-Merker`() {
        val next = CronStatusRules.replaceAgentTruncated(
            setOf("agent-a", "agent-b"), "agent-a", false)
        assertEquals(setOf("agent-b"), next)
    }

    @Test fun `Store sinkt unter Cap — Merker geht ehrlich zurück`() {
        val next = CronStatusRules.replaceAgentTruncated(setOf("agent-a"), "agent-a", false)
        assertEquals(emptySet<String>(), next)
    }

    @Test fun `leerer Träger (Fallback-Gruppen-Eimer) ist erlaubter Merker`() {
        val next = CronStatusRules.replaceAgentTruncated(emptySet(), "", true)
        assertEquals(setOf(""), next)
    }

    // ── effectiveTruncated (W29-G2, ODER-Verknüpfung je Kappungs-Ursache) ────

    @Test fun `Adapter-Flag allein markiert ehrlich`() =
        assertTrue(CronStatusRules.effectiveTruncated(frameFlag = true, jobsSize = 5))

    @Test fun `App-Kappung allein markiert ehrlich (Cross-Layer-Lücke zu)`() {
        // DER Fund: Adapter sendet 40 (Cap-Flag erst oberhalb 32 am ADAPTER-
        // Store), die APP kappt die Anzeige — vorher blieb der Hinweis aus.
        assertTrue(CronStatusRules.effectiveTruncated(frameFlag = false, jobsSize = 33))
    }

    @Test fun `24-Job-Realfall bleibt ohne Merker (alles sichtbar)`() =
        assertFalse(CronStatusRules.effectiveTruncated(frameFlag = false, jobsSize = 24))

    @Test fun `Grenzfall exakt Cap bleibt ohne Merker`() =
        assertFalse(CronStatusRules.effectiveTruncated(frameFlag = false, jobsSize = 32))

    @Test fun `beide Ursachen zusammen bleiben ein Merker (idempotent)`() =
        assertTrue(CronStatusRules.effectiveTruncated(frameFlag = true, jobsSize = 40))

    // W30-M1B-Compile-Fix: K2 lehnt '.' innerhalb des Backtick-Testnamens ab
    // („Name contains illegal characters“) — Bindestrich statt Punkt.
    @Test fun `Cap ist ableitbar aus DashboardRules-CRON_ROW_CAP (Kopplung)`() {
        // W30-M1B-Compile-Fix: JUnit4 assertEquals kennt (String-message, long, long)
        // — (Int, Int, String) trifft keinen Overload; Object-Paar + Kommentar
        // transportiert die Kopplungs-Aussage (CRON_ROW_CAP = 32, Adapter-Frame-Cap
        // _CRON_STATUS_JOBS_MAX=32).
        assertEquals(
            DashboardRules.CRON_ROW_CAP,
            32,
        ) // App-Cap muss am Adapter-Frame-Cap (_CRON_STATUS_JOBS_MAX=32) hängen
        assertTrue(CronStatusRules.effectiveTruncated(
            frameFlag = false, jobsSize = DashboardRules.CRON_ROW_CAP + 1))
        assertFalse(CronStatusRules.effectiveTruncated(
            frameFlag = false, jobsSize = DashboardRules.CRON_ROW_CAP))
    }
}
