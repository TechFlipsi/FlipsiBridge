package com.hermesandroid.bridge.i18n

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * W33 P7 a (GitHub-Issue 9, Punkt 1) — Sprachwahl des Vorlesens als
 * JVM-Vertrag (pur, kein Android-Dep):
 *
 * - italienisches und englisches Gerät sprechen NICHT Deutsch (das war
 *   der alte Fehler: Locale.GERMANY stecken blieb);
 * - deutsches Gerät bleibt Deutsch;
 * - unbekannte/leere Systemsprache fällt auf Englisch zurück, nicht Deutsch;
 * - sonstige Systeme behalten ihre Sprache.
 */
class ChatSpeechLanguageTest {

    @Test
    fun italienischesSystemSprichtItalienischNichtDeutsch() {
        val ziel = VoiceLanguage.sprechSprache(Locale.ITALY)
        assertEquals("it", ziel.language)
        assertNotEquals("de", ziel.language)
    }

    @Test
    fun italienischOhneLandSprichtItalienischNichtDeutsch() {
        val ziel = VoiceLanguage.sprechSprache(Locale("it"))
        assertEquals("it", ziel.language)
        assertNotEquals("de", ziel.language)
    }

    @Test
    fun englischesSystemSprichtEnglischNichtDeutsch() {
        val ziel = VoiceLanguage.sprechSprache(Locale.US)
        assertEquals("en", ziel.language)
        assertNotEquals("de", ziel.language)
    }

    @Test
    fun englischesSystemOhneLandSprichtEnglischNichtDeutsch() {
        val ziel = VoiceLanguage.sprechSprache(Locale("en"))
        assertEquals("en", ziel.language)
        assertNotEquals("de", ziel.language)
    }

    @Test
    fun deutschesSystemBleibtDeutsch() {
        assertEquals("de", VoiceLanguage.sprechSprache(Locale.GERMANY).language)
    }

    @Test
    fun leereSystemspracheFaelltAufEnglischNichtDeutsch() {
        val ziel = VoiceLanguage.sprechSprache(Locale.ROOT)
        assertEquals("en", ziel.language)
        assertNotEquals("de", ziel.language)
    }

    @Test
    fun unbekannteSpracheBehaeltIhreSprache() {
        assertEquals("fr", VoiceLanguage.sprechSprache(Locale.FRANCE).language)
        assertEquals("es", VoiceLanguage.sprechSprache(Locale("es", "MX")).language)
    }
}
