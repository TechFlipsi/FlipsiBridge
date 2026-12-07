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
 *
 * W33-L21 Nachreichung — Stauchen statt Wischen: am Emulator ließ die
 * ENGSTE Lage (~93,8 dp wirksame Sicht, Scaffold-Boden von oben und unten)
 * auch den Bildlauf fehlgehen (Tasten unter dem Rand; Wischen löste kein
 * vollständiges Erreichen der Tasten). [darstellung] staucht jetzt: bei
 * kleiner wirksamer Höhe KOMPAKT (Art-Zeile + Name + Tasten) oder MINIMAL
 * (Name + Tasten) — OHNE Bildlauf, Signet und Grund entfallen; im
 * Hochformat bleibt es bei NORMAL (unveränderte Darstellung).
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

    // ═══ W33-L21 Nachreichung: Stauchen statt Wischen ══════════════════════
    //
    // Befund am Emulator (1280×720, Querlage, Dichte 2,75): die Karte erhielt
    // vom Eltern-Element (Scaffold-Boden: TopBar-Nachlass oben, Boden-Slot
    // unten — ChatScreen „Call-Overlay-Ebene“) nur ~93,8 dp wirksame Sicht-
    // Höhe; der 456-dp-Inhalt lief daher in den Bildlauf, und beide Tasten
    // blieben unter dem Rand. Wischen soll die Tasten nicht retten — DIE
    // KARTE STAUCHT: bei kleiner wirksamer Höhe zeigt sie kompakt ohne
    // Bildlauf Agentenname und beide Tasten (KOMPAKT zusätzlich die Art-
    // Zeile); Signet und Grund entfallen.

    /** Baustein-Art-Zeile (15sp, eine Zeile). */
    const val KOMPAKT_ART_ZEILE_DP = 20f
    /** Baustein Agentenname (30sp, eine Zeile). */
    const val KOMPAKT_ALIAS_ZEILE_DP = 36f
    /** Abstand nach der Art-Zeile. */
    const val KOMPAKT_ABSTAND_1_DP = 6f
    /** Abstand über den Tasten. */
    const val KOMPAKT_ABSTAND_2_DP = 8f

    /** Baustein-Höhe der KOMPAKT-Karte (Art-Zeile + Alias + Tasten). */
    fun kompaktBedarfDp(): Float =
        KOMPAKT_ART_ZEILE_DP + KOMPAKT_ABSTAND_1_DP + KOMPAKT_ALIAS_ZEILE_DP +
            KOMPAKT_ABSTAND_2_DP + TASTEN_DP

    // ═══ W33-L23 B: MINIMAL = EINE Zeile ════════════════════════════════════
    //
    // Befund (Auszug l22b-quer2.xml): die MINIMAL-Stufe brauchte 92 dp
    // (Alias-Zeile 36 + Abstand 8 + Tasten 48), die sichtbare Fläche in der
    // Querlage des Emulators (1280×720, Dichte 440) ist aber nur ~94 dp
    // (minus Navigationsleisten-Einsatz) — zu knapp, die 30sp-Alias-Zeile
    // riss den Bedarf an die Grenze. Neu: MINIMAL = EINE Zeile — Agentenname
    // links (22sp, einzeilig mit Auslassung), rechts „Ablehnen“ und
    // „Annehmen“ als 48-dp-Pills mit Eigobreite; Bedarf = Tasten + Rand.

    /** Rand an Ober- und Unterkante der MINIMAL-Zeile (dp). */
    const val ZEILE_RAND_DP = 4f

    /**
     * Baustein-Höhe der MINIMAL-Karte: EINE Zeile — Agentenname links,
     * „Ablehnen“/„Annehmen“ rechts (48-dp-Pills); die 48-dp-Tasten tragen
     * die Zeile, der Rand ([ZEILE_RAND_DP]) sitzt je Seite.
     */
    fun minimalBedarfDp(): Float =
        TASTEN_DP + (2 * ZEILE_RAND_DP)

    /** Darstellungs-Stufe der Klingel-Karte. */
    enum class KlingelDarstellung {
        /** Volle Karte wie im Hochformat (kein Stauchen nötig). */
        NORMAL,
        /** Gestaucht: Art-Zeile + Agentenname + beide Tasten, OHNE Bildlauf. */
        KOMPAKT,
        /** Gestaucht, engste Stufe: EINE Zeile (Agentenname links, beide
         *  Tasten als 48-dp-Pills rechts), OHNE Bildlauf. */
        MINIMAL,
    }

    /**
     * Stauchen-Kernregel: bei kleiner wirksamer Sicht-Höhe wählt die Karte
     * eine Kompakt-STUFE, beide Tasten bleiben ohne Wischen erreichbar.
     * NORMAL (= volle Karte wie im Hochformat), wenn die Höhe unbekannt
     * (≤ 0, ehrlicher Rückfall) ist oder der geschätzte Inhalt passt;
     * KOMPAKT, wenn die engere Karte samt Art-Zeile hineinpasst; sonst
     * MINIMAL (Name + Tasten — der Name überlebt vor der Überschrift).
     */
    fun darstellung(anzichtHoeheDp: Float, grundZeilen: Int = 3): KlingelDarstellung {
        if (anzichtHoeheDp <= 0f) {
            return KlingelDarstellung.NORMAL
        }
        if (!bildlaufNotwendig(anzichtHoeheDp, grundZeilen)) {
            return KlingelDarstellung.NORMAL
        }
        return if (anzichtHoeheDp >= kompaktBedarfDp()) {
            KlingelDarstellung.KOMPAKT
        } else {
            KlingelDarstellung.MINIMAL
        }
    }
}
