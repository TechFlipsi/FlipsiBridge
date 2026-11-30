package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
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
}
