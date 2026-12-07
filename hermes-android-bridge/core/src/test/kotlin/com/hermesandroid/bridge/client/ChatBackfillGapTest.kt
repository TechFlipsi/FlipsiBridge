package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-SE6 (S2) — Verlauf-Nachfordern bei gerissener Lieferung: früher wurde
 * der Verlauf NUR bei leerem Handy-Speicher angefordert
 * (shouldRequest = !hasHistory); eine während der Offline-Zeit unzustellbar
 * verworfene Antwort riss damit eine Lücke, die nie nachgefordert wurde.
 *
 * NUR GESCHRIEBEN (JVM-Tests, keine Android-Abhängigkeit; am Repo-Host kein
 * Gradle — Ausführung später beim Koordinator). Ohne die Korrektur scheitert
 * `bestandMitLieferlückeWirdNachgefordert`, weil shouldRequest(true, true)
 * den Bestand nie überstimmt.
 */
class ChatBackfillGapTest {

    @Test
    fun leererBestandWirdWeiterAngefordert() {
        assertTrue(ChatBackfillRules.shouldRequest(false))
        assertTrue(ChatBackfillRules.shouldRequest(false, deliveredGap = false))
    }

    @Test
    fun bestandOhneLückeBleibtUnangetastet() {
        // Alter Vertrag (Kap. 4.1) unverändert: Bestand vorhanden → kein Request.
        assertFalse(ChatBackfillRules.shouldRequest(true))
        assertFalse(ChatBackfillRules.shouldRequest(true, deliveredGap = false))
    }

    @Test
    fun bestandMitLieferlückeWirdNachgefordert() {
        assertTrue(ChatBackfillRules.shouldRequest(true, deliveredGap = true))
    }

    @Test
    fun gapGateReArmErmächtigtGenauEinRequest() {
        val requested = HashSet<String>()
        // Erstversand: einmalig je Connect — Erfolg.
        assertTrue(ChatBackfillRules.mayRequestOnce(requested, "agent1"))
        // Wiederhohlung ohne neuen Connect: geblockt (DoS-Schild bleibt).
        assertFalse(ChatBackfillRules.mayRequestOnce(requested, "agent1"))
        // W33-SE6: eine verworfene Antwort re-armt das Gate GENAU EINMAL —
        // das Nachfordern (Gap) läuft, die Rate-Limiter-Disziplin bleibt.
        ChatBackfillRules.unmarkRequested(requested, "agent1")
        assertTrue(ChatBackfillRules.mayRequestOnce(requested, "agent1"))
        assertFalse(ChatBackfillRules.mayRequestOnce(requested, "agent1"))
    }
}
