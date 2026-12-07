package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33 Anruf-Regularien (M8/N3/M9) — JVM-reine Regeln, [com.hermesandroid.
 * bridge.client.RelayClient] wendet sie nur an. Muster: CallRulesW23OutboundTest.
 */
class CallCommitRulesTest {

    /** Eingehender Klingel-Anruf (Form nach Parität Adapter). */
    private fun ringing(callId: String = "a1b2c3d4e5f6a7b8c9d0e1f2") = CallRules.CallSession(
        callId = callId,
        agentId = "alpha",
        chatId = "chat-aaaa-1111",
        kind = "voice",
        reason = "",
        phase = CallRules.Phase.RINGING,
        ringingSinceMs = 1_000_000L,
    )

    /** Klingel-Timeout → ENDED/verpasst (wie scheduleRingTimeout sie baut). */
    private fun endedTimedOut() = CallRules.ringTimeout(ringing(), 1_045_000L)!!

    // ── M8: Call-Aktionen gelten nur mit gesendetem Signal als erledigt ─────

    @Test
    fun signal_gesendet_aktion_gilt_als_erledigt() {
        assertEquals(CallActionResult.COMMITTED, callActionCommit(signalSent = true))
    }

    @Test
    fun signal_nicht_gesendet_aktion_bleibt_offen() {
        // M8-Kern: kein stiller „scheintoter“ Zustand — Annehmen/Ablehnen/
        // Auflegen werden NICHT unter falschem Vorzeichen umgeschaltet.
        assertEquals(CallActionResult.KEEP_OPEN, callActionCommit(signalSent = false))
    }

    // ── N3: Räumung beendeter Anrufe unabhängig von der Verbindung ──────────

    @Test
    fun geraiumt_wird_nur_beendete_session() {
        assertTrue(clearEndedCall(endedTimedOut()))
    }

    @Test
    fun aktive_und_klingelnde_sessions_bleiben_stehen() {
        assertFalse(clearEndedCall(ringing()))
        assertFalse(clearEndedCall(null))
    }

    // ── M9: Platten-Spur je verpasstem Anruf ohne Benachrichtigung ──────────

    @Test
    fun ohne_benachrichtigung_sucht_spur_den_verlauf() {
        val record = CallRules.callRecordFor(endedTimedOut(), recordEnabled = true)
        assertTrue(
            "Klingel-Timeout ist verpasst (missed, eingehend, Dauer 0)",
            record != null && record.missed && !record.direction.isBlank(),
        )
        assertTrue(
            "M9-Kern: keine gezeigte Klingel → Platten-Spur",
            missedCallNeedsTrace(ringNotificationShown = false, record = record),
        )
    }

    @Test
    fun mit_gezeigter_benachrichtigung_keine_zweite_spur() {
        val record = CallRules.callRecordFor(endedTimedOut(), recordEnabled = true)
        assertFalse(
            "ChatScreen-Pfad bleibt allein zuständig (kein Doppel-Eintrag)",
            missedCallNeedsTrace(ringNotificationShown = true, record = record),
        )
    }

    @Test
    fun schalter_aus_hinterlaesst_wie_versprochen_keine_spur() {
        // Settings „Anruf-Verlauf aufzeichnen“ aus → callRecordFor null → keine Spur.
        val record = CallRules.callRecordFor(endedTimedOut(), recordEnabled = false)
        assertTrue(record == null)
        assertFalse(
            missedCallNeedsTrace(ringNotificationShown = false, record = record),
        )
    }
}
