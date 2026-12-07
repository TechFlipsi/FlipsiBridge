package com.hermesandroid.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33 L20 (Kind 1) plainer Einheitstest der Vorlese-Warteschlange (ohne
 * Robolectric — :core ist JVM-only): FIFO-Ordnung, Cap (der ÄLTERE Eintrag
 * fliegt), Timeout ~8 s (zu alte Einträge fallen, frische bleiben) und
 * leeren räumt alles. Die Android-Bindung (Halten während „Initializing",
 * Nachsprechen bei „Ready") beweist der Robolectric-Test in :app
 * (ChatSpeechSpeakerErsterBausteinHaltenTest).
 */
class SpeechBausteinWarteschlangeTest {

    private fun eintrag(messageId: Long, eingeliefertMs: Long) =
        SpeechBausteinEintrag(messageId, "Antwort $messageId", false, eingeliefertMs)

    @Test
    fun `abholen liefert FIFO-Ordnung und leert die Schlange`() {
        val warte = SpeechBausteinWarteschlange()
        warte.anbieten(eintrag(1, 0))
        warte.anbieten(eintrag(2, 10))
        warte.anbieten(eintrag(3, 20))

        val heraus = warte.abholen(100)
        assertEquals(listOf(1L, 2L, 3L), heraus.map { it.messageId })
        assertTrue(warte.istLeer())
    }

    @Test
    fun `Vollheit - der aeltere Eintrag fliegt, der juengste bleibt`() {
        val warte = SpeechBausteinWarteschlange()
        repeat(SPEECH_WARTE_MAX) { warte.anbieten(eintrag(it.toLong(), 0)) }
        assertEquals(SPEECH_WARTE_MAX, warte.groesse())

        warte.anbieten(eintrag(99, 0))

        val heraus = warte.abholen(1)
        assertEquals(SPEECH_WARTE_MAX, heraus.size)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, 99L), heraus.map { it.messageId })
    }

    @Test
    fun `Timeout - aelter als 8 s fällt, frische bleiben`() {
        val warte = SpeechBausteinWarteschlange()
        warte.anbieten(eintrag(1, 0))
        warte.anbieten(eintrag(2, 7_200))

        val heraus = warte.abholen(8_000)

        assertEquals(listOf(2L), heraus.map { it.messageId })
        assertTrue(warte.istLeer())
    }

    @Test
    fun `leeren räumt alles - kein Baustein wartet weiter`() {
        val warte = SpeechBausteinWarteschlange()
        warte.anbieten(eintrag(1, 0))
        warte.anbieten(eintrag(2, 0))

        warte.leeren()

        assertTrue(warte.istLeer())
        assertEquals(emptyList<SpeechBausteinEintrag>(), warte.abholen(10_000))
    }
}
