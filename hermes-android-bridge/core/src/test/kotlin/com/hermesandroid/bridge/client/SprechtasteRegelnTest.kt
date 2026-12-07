package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-L21 Sprechtaste nach scheiternder Spracherkennung — Regeln, Muster
 * CallCommitRulesTest.
 *
 * OHNE KORREKTUR ROT (am Code hergeleitet, Kotlin läuft am Server nicht):
 * CallActiveStrip wählte GENAU auf den Modus (`if (handsFree)` — Nachbau in
 * SprechtasteRegeln.alteSchrankeZeigtFreihand), OHNE Blick auf die Ausfall-
 * merkmal — der Fall „Freihand aktiv UND sttFailed“ zeigte die „Hands-free“-
 * Pill ohne Hervorhebung und VERDRÄNGTE die Sprechtaste, um die der Hinweis
 * bittet. Die Ausfall-fall-Tests verforderten die Regel — gegen die alte
 * Schranke sind sie unvereinbar; die UI zeigt die Taste erst mit der
 * Korrektur da (am Stand-PC zu beweisen).
 */
class SprechtasteRegelnTest {

    // ── Ausfall: die Sprechtaste ist DA und hervorgehoben, egal welcher Modus ─

    @Test
    fun ausfall_mit_aktiver_freihand_hand_verdringt_die_sprechtaste_nicht_mehr() {
        // Der Befund-Fall: Hinweis bittet um die Sprechtaste, gleichzeitig
        // aktiv Freihand → die Freihand-Pill MUSS weichen, die hervorgehobene
        // Sprechtaste MUSS da sein.
        assertFalse(SprechtasteRegeln.freihandTasteZeigen(handsFree = true, sttGescheitert = true))
        assertTrue(SprechtasteRegeln.sprechTasteHervorheben(sttGescheitert = true))
    }

    @Test
    fun ausfall_bei_push_to_talk_bleibt_hervorgehobene_sprechtaste() {
        assertFalse(SprechtasteRegeln.freihandTasteZeigen(handsFree = false, sttGescheitert = true))
        assertTrue(SprechtasteRegeln.sprechTasteHervorheben(sttGescheitert = true))
    }

    // ── Ohne Ausfall: bestehendes Verhalten unangetastet ─────────────────────

    @Test
    fun freihand_ohne_ausfall_zeigt_weiter_die_freihand_pill() {
        assertTrue(SprechtasteRegeln.freihandTasteZeigen(handsFree = true, sttGescheitert = false))
        assertFalse(SprechtasteRegeln.sprechTasteHervorheben(sttGescheitert = false))
    }

    @Test
    fun push_to_talk_ohne_ausfall_zeigt_die_sprechtaste_ohne_hervorhebung() {
        assertFalse(SprechtasteRegeln.freihandTasteZeigen(handsFree = false, sttGescheitert = false))
        assertFalse(SprechtasteRegeln.sprechTasteHervorheben(sttGescheitert = false))
    }

    // ── Rot-Nachweis: die alte Schranke widerspricht GENAU im Befund-Fall ────

    @Test
    fun ohne_korrektur_verdrang_die_alt_schranke_die_sprechtaste() {
        // Alte Schranke (nur der Modus): im Befund-Fall zeigte sie die
        // „Hands-free“-Pill — die Sprechtaste fehlte, OBWOHL sttFailed stand.
        assertTrue(SprechtasteRegeln.alteSchrankeZeigtFreihand(handsFree = true))
        // Die Regel widerspricht GENAU dort:
        assertFalse(SprechtasteRegeln.freihandTasteZeigen(handsFree = true, sttGescheitert = true))
        // In allen anderen Fällen stimmen alt und Regel überein:
        assertEquals(
            SprechtasteRegeln.alteSchrankeZeigtFreihand(handsFree = false),
            SprechtasteRegeln.freihandTasteZeigen(handsFree = false, sttGescheitert = true),
        )
        assertEquals(
            SprechtasteRegeln.alteSchrankeZeigtFreihand(handsFree = false),
            SprechtasteRegeln.freihandTasteZeigen(handsFree = false, sttGescheitert = false),
        )
        assertEquals(
            SprechtasteRegeln.alteSchrankeZeigtFreihand(handsFree = true),
            SprechtasteRegeln.freihandTasteZeigen(handsFree = true, sttGescheitert = false),
        )
    }
}
