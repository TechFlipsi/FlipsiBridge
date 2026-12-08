package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W34 (Issue 9, Teil B): CallRingRules — Klingel-Kanal-Wahl und
 * Aktions-Zeichenketten. Beweist die Verträge aus der KDoc:
 * - Schleife läuft → stummer Schleifen-Kanal (fb_call_v2),
 * - Schleife läuft nicht → Rückfall-Kanal mit Kanalton (fb_call_beep),
 * - NEUE Kennungen statt „fb_call" (ein angelegter Kanal ist unveränderlich),
 * - je EINE Aktions-Zeichenkette für Annehmen/Ablehnen (EIN Ort für Sender
 *   und Empfänger — Sender/Empfänger-Parität hängt daran).
 */
class CallRingRulesTest {

    @Test
    fun schleife_laueft_liefert_stummen_schleifen_kanal() {
        assertEquals("fb_call_v2", CallRingRules.kanalId(true))
    }

    @Test
    fun fehlende_schleife_liefert_rueckfall_kanal_mit_kanalton() {
        assertEquals("fb_call_beep", CallRingRules.kanalId(false))
    }

    @Test
    fun beide_kennungen_sind_neu_und_untereinander_verschieden() {
        // Alter Kanal „fb_call" (RelayClient) darf NICHT wiederverwendet
        // werden — ein einmal angelegter Kanal lässt sich nicht mehr ändern.
        assertNotEquals("fb_call", CallRingRules.kanalId(true))
        assertNotEquals("fb_call", CallRingRules.kanalId(false))
        assertNotEquals(CallRingRules.kanalId(true), CallRingRules.kanalId(false))
    }

    @Test
    fun aktions_zeichenketten_sind_gepflegt_und_unterschiedlich() {
        assertTrue(CallRingRules.AKTION_ANNEHMEN.isNotBlank())
        assertTrue(CallRingRules.AKTION_ABLEHNEN.isNotBlank())
        assertEquals(
            CallRingRules.AKTION_ANNEHMEN,
            "com.hermesandroid.bridge.CALL_ACTION_ACCEPT",
        )
        assertEquals(
            CallRingRules.AKTION_ABLEHNEN,
            "com.hermesandroid.bridge.CALL_ACTION_DECLINE",
        )
        assertNotEquals(CallRingRules.AKTION_ANNEHMEN, CallRingRules.AKTION_ABLEHNEN)
    }
}
