package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * W30 M2 S4 (Test-Umzug an Subjekte gekoppelt [K3]): die 3 Label-Tests des
 * AgentDoneNotify-Verbands bleiben beim Label-Subjekt (Extension
 * AgentDoneNotifyRules.statusRes → R.string, :app) — der Parser-Test-Verband
 * zog mit dem Umzugs-Subjekt nach :core (client/AgentDoneNotifyRulesTest.kt,
 * 9 Tests). KEIN Test dupliziert; die Assertion-Zeilen sind byte-identisch zum
 * Vorher-Stand von app/src/test/.../client/AgentDoneNotifyRulesTest.kt.
 *
 * Status-Wort-Ressourcen der 3 Protokoll-Stufen (Unbekanntes = Roh-Wert).
 */
class AgentDoneNotifyLabelRulesTest {

    @Test
    fun contractStatusesMapToResources() {
        assertEquals(RRule.cron_sub_status_completed, AgentDoneNotifyRules.statusRes("completed"))
        assertEquals(RRule.cron_sub_status_interrupted, AgentDoneNotifyRules.statusRes("interrupted"))
        assertEquals(RRule.cron_sub_status_failed, AgentDoneNotifyRules.statusRes("failed"))
    }

    @Test
    fun caseAndWhitespaceDoNotBreakTheMapping() {
        assertEquals(RRule.cron_sub_status_completed, AgentDoneNotifyRules.statusRes("COMPLETED"))
        assertEquals(RRule.cron_sub_status_failed, AgentDoneNotifyRules.statusRes("  failed "))
    }

    @Test
    fun unknownStatusStaysRaw() {
        // Unbekanntes/Leeres → null: die Notif zeigt den Roh-Wert statt einer
        // erfundenen Übersetzung (ehrlich fail-soft).
        assertNull(AgentDoneNotifyRules.statusRes("aborted"))
        assertNull(AgentDoneNotifyRules.statusRes(""))
        assertNull(AgentDoneNotifyRules.statusRes(null))
    }
}

/** Test-eigene Konstanten-Spiegel (R.string-IDs sind plain Ints, W15c). */
object RRule {
    val cron_sub_status_completed = com.hermesandroid.bridge.R.string.cron_sub_status_completed
    val cron_sub_status_interrupted = com.hermesandroid.bridge.R.string.cron_sub_status_interrupted
    val cron_sub_status_failed = com.hermesandroid.bridge.R.string.cron_sub_status_failed
}
