package com.hermesandroid.bridge.core

/**
 * W33 L20 (Kind 1, Befund: erster Sprachbaustein nach dem App-Start geht
 * verloren): Warteschlange für Vorlese-Bausteine, die während der TTS-
 * Initialisierung (Zustand „Initializing") eingeliefert werden.
 *
 * Bisher rief [enqueue] im Zustand „Initializing" engine.speak unmittelbar
 * auf — die Engine lieferte „not bound to TTS engine" (ERROR blieb ungeprüft)
 * und der Text war verloren. Das Halten übernimmt der Aufrufer
 * (ChatSpeechSpeaker): er bietet den Baustein hier an, spricht ihn bei
 * „Ready" über [SpeechBausteinWarteschlange.abholen] nach und verwirft ihn
 * bei „Failed", nach ~8 s Timeout oder bei Überlauf.
 *
 * Grenzen des Befund-Auftrags: begrenzte Anzahl ([SPEECH_WARTE_MAX] — bei
 * Vollheit fliegt der ÄLTERE Eintrag, der JÜNGSTE Inhalt bleibt) und Timeout
 * ([SPEECH_WARTE_TIMEOUT_MS] — [abholen] liefert nur frische Einträge, zu
 * alte fallen). OHNE Android-Importe — :core ist JVM-only (Design-SSOT
 * docs/w30-m2-core-extraction-design.md §2), Unit-Test ohne Robolectric.
 */

/** Cap der wartenden Bausteine (begrenzte Anzahl, gegen Endlos-Wachstum). */
const val SPEECH_WARTE_MAX = 8

/** Timeout: Bausteine älter als ~8 s werden verworfen („Ready" zu spät). */
const val SPEECH_WARTE_TIMEOUT_MS = 8_000L

/** Ein gehaltener Vorlese-Baustein (Warteschlangen-Eintrag). */
data class SpeechBausteinEintrag(
    /** Bubble-ID — Utterance-ID des Nachsprechens (Speaking-Chip-Bindung). */
    val messageId: Long,
    /** Der zu haltende Antwort-Text. */
    val text: String,
    /** W25: Anruf-Route (USAGE_VOICE_COMMUNICATION) beim Nachsprechen. */
    val speakInCall: Boolean,
    /** Einliefer-Zeit ([abholen] verwirft damit > 8 s alte Einträge). */
    val eingeliefertMs: Long,
)

class SpeechBausteinWarteschlange {

    private val eintraege = ArrayDeque<SpeechBausteinEintrag>()

    /** Einliefern (FIFO). Vollheit → der ÄLTERE Eintrag fliegt, der JÜNGSTE bleibt. */
    @Synchronized
    fun anbieten(eintrag: SpeechBausteinEintrag) {
        if (eintraege.size >= SPEECH_WARTE_MAX) eintraege.removeFirst()
        eintraege.addLast(eintrag)
    }

    /**
     * Alle FRISCHEN Einträge in FIFO-Ordnung holen und die Schlange leeren;
     * Einträge älter als [SPEECH_WARTE_TIMEOUT_MS] werden verworfen (Befund:
     * bei „Ready" oder nach ~8 s — nie ein ewig wartender Kandidat).
     */
    @Synchronized
    fun abholen(jetztMs: Long): List<SpeechBausteinEintrag> {
        val heraus = eintraege
            .filter { jetztMs - it.eingeliefertMs < SPEECH_WARTE_TIMEOUT_MS }
        eintraege.clear()
        return heraus
    }

    /** Alles verwerfen („Failed", stopAll, shutdown, 8-s-Verwerf-Timer). */
    @Synchronized
    fun leeren() {
        eintraege.clear()
    }

    @Synchronized
    fun istLeer(): Boolean = eintraege.isEmpty()

    @Synchronized
    fun groesse(): Int = eintraege.size
}
