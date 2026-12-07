package com.hermesandroid.bridge.client

/**
 * W33-L21 Klingel-Karte in Querlage — reine Regularien (Muster CallCommitRules),
 * [com.hermesandroid.bridge.ui.call.CallRingingOverlay] wendet die Regel nur an
 * (Presentation-only, s. CallScreen.kt-Kopf).
 *
 * Befund am Emulator (1280×720, Querlage): CallRingingOverlay stellte den
 * Inhalt FEST mittig ohne Bildlauf; war der Inhalt höher als das Fenster,
 * überlief er an beider Enden — oben war die Überschrift zusammengequetscht,
 * unten lagen „Annehmen“ und „Ablehnen“ UNTER dem Rand (unerreichbar).
 * Die Regel entscheidet genau hier: Bildlauf, wenn die geschätzte
 * Inhaltshöhe das Fenster überschreitet, sonst Feststellung wie zuvor
 * (Hochformat unverändert — derselbe Container, kein Zusatz-Zustand).
 */
object KlingelKarteRegeln {

    /** Sicherheits-Reserve (dp): Zeilenabstände, Schrift-Skalierung, Rundung —
     *  die Bausteine unten sind Minimal-Werte, die reserve fängt den Rest ab. */
    const val RESERVE_DP = 96f

    // Bausteine des Overlays (dp, Parität CallRingingOverlay):
    const val SIGNET_DP = 72f        // Signet-Box
    const val SPACER_1_DP = 20f      // nach Signet
    const val ART_ZEILE_DP = 24f     // Art-Zeile 15sp
    const val SPACER_2_DP = 6f
    const val ALIAS_ZEILEN_DP = 72f  // Alias 30sp, bis 2 Zeilen
    const val SPACER_3_DP = 10f
    const val GRUND_ZEILE_DP = 24f   // Grund 16sp, je Zeile
    const val SPACER_4_DP = 36f
    const val TASTEN_DP = 48f        // Annehmen/Ablehnen (48dp-Touch-Ziel)

    /** Geschätzte maximale Inhaltshöhe des Karten-Spalts (dp) inkl. Reserve.
     *  [grundZeilen] = Grund-Text bis 3 Zeilen (maxLines 3, worst case). */
    fun geschaetzteInhaltHoeheDp(grundZeilen: Int = 3): Float {
        val grund = maxOf(1, grundZeilen) * GRUND_ZEILE_DP
        return SIGNET_DP + SPACER_1_DP + ART_ZEILE_DP + SPACER_2_DP +
            ALIAS_ZEILEN_DP + SPACER_3_DP + grund + SPACER_4_DP + TASTEN_DP +
            RESERVE_DP
    }

    /**
     * Bildlauf-Kernregel: genau dann wahr, wenn die geschätzte Inhaltshöhe
     * das Fenster überschreitet. Ohne Bedarf bleibt die Karte GESTELLT wie
     * zuvor (Hochformat unverändert); mit Bedarf bleibt der Inhalt durch den
     * Bildlauf zu jedem Zeitpunkt ganz erreichbar (beide Tasten inklusive).
     */
    fun bildlaufNotwendig(anzichtHoeheDp: Float, grundZeilen: Int = 3): Boolean =
        if (anzichtHoeheDp <= 0f) {
            false
        } else {
            geschaetzteInhaltHoeheDp(grundZeilen) > anzichtHoeheDp
        }

    /**
     * Darstellung der ALTEN (vor-L21) Karte — nur für den Rot-Nachweis im
     * Test: sie stellte IMMER fest mittig, OHNE Bildlauf, ganz ohne Blick
     * auf das Fenster. Im Test wird geprüft, dass die Regel der alten
     * Darstellung GENAU in der Querlage widerspricht (dort war die Karte
     * defekt: Tasten unter dem Rand).
     */
    fun alteFesteDarstellungHatteBildlauf(): Boolean = false
}
