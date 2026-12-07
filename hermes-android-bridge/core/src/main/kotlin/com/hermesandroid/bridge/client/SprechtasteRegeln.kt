package com.hermesandroid.bridge.client

/**
 * W33-L21 Sprechtaste nach scheiternder Freihand-Spracherkennung — reine
 * Regularien (Muster CallCommitRules), [com.hermesandroid.bridge.ui.call.
 * CallActiveStrip] wendet die Regel nur an (Presentation-only).
 *
 * Befund am Code (Emulator): stand die Ausfall-Merkung (sttFailed = true,
 * Fatal/Provider fehlt/Mikro verweigert — der Hinweis bittet um die
 * Sprechtaste), konnte die Freihand-Schranke (`if (handsFree)`) die
 * push-to-Talk-Sprechtaste GANZ verdrängen: die „Hands-free“-Taste blieb
 * da — ohne Hervorhebung — und die Taste, um die der Hinweis bittet, fehlte.
 * Die Regel: die Sprechtaste ist GENAU dann Freihand-Pill, wenn der Modus
 * aktiv UND kein Ausfall steht; mit Ausfall bleibt die Taste der Weg —
 * da UND hervorgehoben (highlight = sttFailed, unverändert). Freihand bleibt
 * über den Lang-Druck des Mikro-Knopfes wählbar, sobald sie wieder geht.
 */
object SprechtasteRegeln {

    /**
     * Zeigt die Leiste die „Hands-free“-Warte-Pill? Nur, wenn der Modus
     * aktiv ist UND kein Spracherkennung-Ausfall steht — sonst ist die
     * push-to-Talk-Sprechtaste der Weg (sttFailed → hervorgehoben).
     */
    fun freihandTasteZeigen(handsFree: Boolean, sttGescheitert: Boolean): Boolean =
        handsFree && !sttGescheitert

    /**
     * Sprechtaste hervorgehoben (2dp-Kante) — GENAU der Ausfall-Merkungen.
     * (Parität zum bisherigen `highlight = sttFailed` der Leiste.)
     */
    fun sprechTasteHervorheben(sttGescheitert: Boolean): Boolean = sttGescheitert

    /**
     * Darstellung der ALTEN (vor-L21) Schranke — nur für den Rot-Nachweis im
     * Test: die Leiste wählte GENAU auf den Modus, OHNE Blick auf den Ausfall
     * (`if (handsFree)`). Der Test prüft, dass die Regel der alten Schranke
     * in GENAU einem Fall widerspricht: Freihand aktiv UND Ausfall — dort
     * verwies der Hinweis auf die fehlende (nicht hervorgehobene) Sprechtaste.
     */
    fun alteSchrankeZeigtFreihand(handsFree: Boolean): Boolean = handsFree
}
