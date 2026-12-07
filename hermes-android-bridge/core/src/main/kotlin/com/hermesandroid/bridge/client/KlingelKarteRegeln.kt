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
     * Wirksame Sicht-Höhe: die ENGERE der zwei Umgebungen — Bildlauf-Umfeld
     * (Container) und Fenster.
     *
     * Befund am Emulator (1280×720, Querlage): die korrigierte Karte blieb
     * ohne Bildlauf — die Regel griff NIE, obwohl der Inhalt (456 dp) weit
     * über dem Fenster lag und selbst Wischen keinen Bildlauf öffnete.
     * Ursache am Code: [bildlaufNotwendig] bekam ihre Höhe aus dem
     * BoxWithConstraints des Umfelds; in Compose ist die Höhen-Grenze
     * innerhalb eines Bildlauf-Umfelds (verticalScroll/Pager/verzogene
     * Messung) oft UNBEgrenzt — [bildlaufNotwendig] mit einem unbegrenzten
     * Wert fällt dauerhaft auf „kein Bedarf“ und die Karte schaltet ihren
     * eigenen Bildlauf NIE ein (das Wischen läuft stattdessen in das
     * äußere Umfeld). Das Fenster (LocalConfiguration.screenHeightDp) ist
     * IMMER endlich und die obere Grenze jeder Sicht-Höhe — es reißt die
     * Regel aus jedem unbegrenzten Umfeld: Bildlauf liegt GENAU dann vor,
     * wenn der Inhalt die ENGERE der zwei Umgebungen (Umfeld ODER Fenster)
     * überschreitet (min — der Superset der bisherigen Bedingung). Ein
     * unbekanntes Fenster (≤ 0 dp, z. B. vor der ersten Messung) fällt
     * ehrlich auf das Umfeld zurück wie bisher.
     */
    fun wirksameAnzichtHoeheDp(umfeldHoeheDp: Float, fensterHoeheDp: Float): Float =
        if (fensterHoeheDp <= 0f) {
            umfeldHoeheDp
        } else {
            minOf(umfeldHoeheDp, fensterHoeheDp)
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
