package com.hermesandroid.bridge.i18n

import java.util.Locale

/**
 * W33 P7 a (GitHub-Issue 9, Punkt 1): Sprech-Sprachwahl als REINE Funktion —
 * Vorher setzte ChatSpeechSpeaker die TTS-Sprache fest auf Locale.GERMANY,
 * ActionExecutor liess die Engine auf ihrem Voreinstellungs-Laufwerk (meist
 * Deutsch). Das Vorlesen sprach also IMMER Deutsch, auch bei italienischem/
 * englischem Gerät.
 *
 * Quelle der Systemsprache: Locale.getDefault() — AppLanguageGate richtet es
 * bei App-Wahl DE/EN auf die App-Sprache, ohne Wahl gilt die Systemsprache
 * (z. B. Italienisch). Ziel: das Gerät spricht, was das Gerät spricht.
 *
 * Rein (kein Android-Dep): ChatSpeechLanguageTest prüft Italienisch/Englisch
 * direkt am JVM-Vertrag.
 */
object VoiceLanguage {

    /**
     * Systemsprache → Sprechsprache: dieselbe Sprache als Sprech-Locale,
     * mit sinnvoller Landesschwarm für die häufigsten Sprachen (TTS-Engines
     * matchen Sprache+Land besser). Leere/unbrauchbare Sprache (z. B.
     * „und“-Fallbacks) → Englisch als breit unterstützter Fallback — bewusst
     * NICHT Deutsch (das war der alte Fehler).
     */
    fun sprechSprache(system: Locale): Locale {
        val lang = system.language?.lowercase().orEmpty()
        return when (lang) {
            "de" -> Locale.GERMANY
            "en" -> Locale.US
            "it" -> Locale.ITALY
            "fr" -> Locale.FRANCE
            "es" -> Locale("es", "ES")
            else -> if (lang.isBlank() || lang == "und") Locale.US else Locale.forLanguageTag(lang)
        }
    }

    /**
     * W34 (GitHub-Issue 9, Teil A): Entscheidungsreihenfolge „SYSTEM-
     * sprache, sonst Prozess-Voreinstellung“ — [system] von der Android-Seite
     * (VoiceSystemLocale, kann null liefern), mit Rückfall auf das Prozess-
     * Voreinstellungs-Locale. Die App-Oberflächen-Sprache (AppLanguage/
     * AppLanguageGate verbiegen Locale.getDefault per App-Wahl DE/EN)
     * geht hier NICHT mehr ein: die Systemsprache gewinnt.
     */
    fun ziel(system: Locale?, prozessVoreinstellung: Locale): Locale =
        sprechSprache(system ?: prozessVoreinstellung)
}
