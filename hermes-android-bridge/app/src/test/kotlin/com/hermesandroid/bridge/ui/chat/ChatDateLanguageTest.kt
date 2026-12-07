package com.hermesandroid.bridge.ui.chat

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33 P7 a (GitHub-Issue 9, Punkt 1) — Datums-Labels des Datum-Chips je
 * App-/Systemsprache (pur): italienisch und englisch ergeben NICHT das
 * deutsche „Heute/Gestern“-Gefüge, das ausgeschriebene Datum folgt der
 * Sprache. Der Legacy-3-Argument-Vertrag bleibt deterministisch Deutsch
 * (ChatDateRulesTest deckt ihn ab) — die App ruft die Locale-Variante.
 */
class ChatDateLanguageTest {

    @Test
    fun italienischesSystemZeigtOggiUndItalienischesDatum() {
        assertEquals("Oggi", ChatDateRules.dayLabel("2026-11-11", "2026-11-11", "2026-11-10", Locale.ITALY))
        val label = ChatDateRules.dayLabel("2026-11-08", "2026-11-11", "2026-11-10", Locale.ITALY)
        assertNotNull(label)
        assertTrue("italienisch ausgeschrieben", label!!.contains("novembre"))
    }

    @Test
    fun englischesSystemZeigtTodayUndEnglischesDatum() {
        assertEquals("Yesterday", ChatDateRules.dayLabel("2026-11-10", "2026-11-11", "2026-11-10", Locale.US))
        val label = ChatDateRules.dayLabel("2026-11-08", "2026-11-11", "2026-11-10", Locale.US)
        assertNotNull(label)
        assertTrue("englisch ausgeschrieben", label!!.contains("November"))
    }

    @Test
    fun legacyVertragBleibtDeutsch() {
        assertEquals("Heute", ChatDateRules.dayLabel("2026-11-11", "2026-11-11", "2026-11-10"))
    }

    @Test
    fun unbrauchbareSpracheFaelltAufEnglischNichtDeutsch() {
        assertEquals("Today", ChatDateRules.dayLabel("2026-11-11", "2026-11-11", "2026-11-10", Locale.ROOT))
    }

    @Test
    fun datumChipBeschreibungFolgtDerSprache() {
        assertEquals("Datum 1. Mai", ChatDateRules.chipBeschreibung("1. Mai", Locale.GERMANY))
        assertEquals("Date May 1", ChatDateRules.chipBeschreibung("May 1", Locale.US))
        assertEquals("Data 1 maggio", ChatDateRules.chipBeschreibung("1 maggio", Locale.ITALY))
    }
}
