package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-SE1/M7: Chat-Sende-Route OHNE stillen Klartext-Rückfall.
 *
 * Befund: sendChat fiel ohne aktive verschlüsselte E2E-Session still auf
 * unverschlüsseltes Senden zurück (RelayClient, /chat im Klartext). Neuer
 * Vertrag: OHNE aktive Session wird NICHT gesendet — warten und sichtbar
 * hinweisen ([ChatSendRoute.WAIT_VISIBLE]).
 */
class ChatSendSecurityRulesTest {

    @Test
    fun mit_aktiver_session_wird_verschluesselt_gesendet() {
        assertEquals(ChatSendRoute.ENCRYPTED, chatSendRoute(true))
    }

    @Test
    fun ohne_aktive_session_kein_kauflichtext_rueckfall() {
        // SE1-Kern: der Rückfall auf unverschlüsseltes Senden existiert nicht mehr.
        assertEquals(ChatSendRoute.WAIT_VISIBLE, chatSendRoute(false))
    }

    @Test
    fun sichtbarer_hinweis_leitet_zum_warten_und_neu_senden() {
        val msg = chatSendWaitError()
        assertNotNull(msg)
        assertTrue(msg.isNotBlank())
        assertTrue("Hinweis nennt die Ursache 'verschlüsselt'", msg.contains("verschlüsselt"))
        assertTrue("Hinweis nennt das Warten", msg.contains("warten") || msg.contains("Warte"))
    }
}
