package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-L21 Klingel-Karte in Querlage — Regeln, Muster CallCommitRulesTest.
 *
 * OHNE KORREKTUR ROT (am Code hergeleitet, Kotlin läuft am Server nicht):
 * CallRingingOverlay stellte den Inhalt fest mittig OHNE Bildlauf —
 * alteFesteDarstellungHatteBildlauf() ≙ false war dort die GEWALTIGE
 * Realität. Die Querlage-Tests verlangen, dass die Regel GENAU dort
 * Bildlauf verlangt (Tasten sonst unter dem Rand) — gegen die alte,
 * regelferne Darstellung sind beide Behauptungen unvereinbar. Am Stand-PC
 * beweist die Compose-UI den Bildlauf erst mit der Korrektur.
 */
class KlingelKarteRegelnTest {

    /** Querlage 1280×720: 720 px je Dichte 2,0 → 360 dp Fensterhöhe. */
    private val querlageHoeheDp = 360f

    /** Dichtere Querlage (720 px je 2,75) → 262 dp. */
    private val querlageHoeheDenseDp = 262f

    /** Hochformat desselben Geräts: 1280 px je 2,0 → 640 dp. */
    private val hochformatHoeheDp = 640f

    // ── Querlage: die Tasten müssen über den Bildlauf erreichbar bleiben ────

    @Test
    fun querlage_verlangt_bildlauf() {
        assertTrue(
            "Querlage 360 dp: Inhalt (Schätzung ≥ Bausteine) überschreitet das Fenster",
            KlingelKarteRegeln.bildlaufNotwendig(querlageHoeheDp),
        )
    }

    @Test
    fun engere_querlage_verlangt_bildlauf() {
        assertTrue(KlingelKarteRegeln.bildlaufNotwendig(querlageHoeheDenseDp))
    }

    @Test
    fun ohne_korrektur_rote_darstellung_kein_bildlauf_in_querlage() {
        // Die ALT-Karte kannte den Bildlauf NICHT — genau der Befund:
        // Annehmen/Ablehnen unter dem Rand, Überschrift zusammengequetscht.
        assertFalse(KlingelKarteRegeln.alteFesteDarstellungHatteBildlauf())
        // Die Regel widerspricht der alten Darstellung GENAU dort:
        assertTrue(KlingelKarteRegeln.bildlaufNotwendig(querlageHoeheDp))
    }

    // ── Hochformat: unverändert (kein Scroll-Container, kein Zusatz-Zustand) ─

    @Test
    fun hochformat_bleibt_fest_gestellte_karte() {
        assertFalse(KlingelKarteRegeln.bildlaufNotwendig(hochformatHoeheDp))
    }

    @Test
    fun genug_hoehe_bleibt_fest_gestellte_karte() {
        assertFalse(KlingelKarteRegeln.bildlaufNotwendig(hochformatHoeheDp, grundZeilen = 1))
    }

    // ── Regelfechte Grenzen ──────────────────────────────────────────────────

    @Test
    fun nicht_positives_fenster_verlangt_keinen_bildlauf() {
        // Anzeige noch nicht gemessen → keine Behauptung über den Inhalt.
        assertFalse(KlingelKarteRegeln.bildlaufNotwendig(0f))
    }

    @Test
    fun schaetzung_lebt_auf_den_overlay_bausteinen() {
        // Reine Baustein-Mathematik (Parität Overlay-Kindelemente):
        // 72 + 20 + 24 + 6 + 72 + 10 + 3·24 + 36 + 48 + 96 = 456.
        assertEquals(456f, KlingelKarteRegeln.geschaetzteInhaltHoeheDp(grundZeilen = 3))
    }

    // ── W33-L21 Nachreichung: wirksame Sicht-Höhe (Umfeld vs. Fenster) ───────
    //
    // OHNE KORREKTUR ROT (am Code hergeleitet, Kotlin läuft am Server nicht):
    // die Regel bezog ihre Sicht-Höhe allein aus dem Umfeld (BoxWithConstraints
    // maxHeight) — in Compose ist diese Grenze innerhalb eines Bildlauf-
    // Umfelds oft UNBEgrenzt, bildlaufNotwendig(∞) fiel dauerhaft auf
    // „kein Bedarf“, die Karte schaltete ihren eigenen Bildlauf NIE ein
    // (Am-Emulator-Befund: Tasten unter dem Rand, auch nach Wischen — das
    // Wischen lief ins äußere Umfeld). Ohne wirksameAnzichtHoeheDp fehlt,
    // worauf diese Tests verweisen — Rot; am Stand-PC beweist die UI, dass
    // die Karte bei kleiner Fensterhöhe beide Tasten erreicht.

    @Test
    fun unbegrenztes_umfeld_reisst_bildlauf_aus_dem_fenster() {
        // Compose misst das Umfeld innerhalb eines Bildlauf-Verbands als
        // unbegrenzt (Constraints.Infinity) — das endlich FENSTER (360 dp)
        // reißt die Regel zuverlässig auf Bildlauf: 456 dp Inhalt > 360 dp.
        assertTrue(
            KlingelKarteRegeln.bildlaufNotwendig(
                KlingelKarteRegeln.wirksameAnzichtHoeheDp(
                    umfeldHoeheDp = Float.POSITIVE_INFINITY,
                    fensterHoeheDp = querlageHoeheDp,
                ),
            ),
        )
        assertTrue(
            KlingelKarteRegeln.bildlaufNotwendig(
                KlingelKarteRegeln.wirksameAnzichtHoeheDp(
                    umfeldHoeheDp = 1_000_000f,
                    fensterHoeheDp = querlageHoeheDenseDp,
                ),
            ),
        )
    }

    @Test
    fun engeres_umfeld_bleibt_fuehrend() {
        // Umfeld ENGER als das Fenster (TopBar/Rail-Slot) → der engere
        // Umreis führt (min), wie bisher; Hochformat: 576 dp Umfeld im
        // 640-dp-Fenster bleibt ≥ 456 dp Inhalt → Karte bleibt GESTELLT
        // (Hochformat unverändert).
        assertEquals(576f, KlingelKarteRegeln.wirksameAnzichtHoeheDp(576f, hochformatHoeheDp))
        assertFalse(
            KlingelKarteRegeln.bildlaufNotwendig(
                KlingelKarteRegeln.wirksameAnzichtHoeheDp(576f, hochformatHoeheDp),
            ),
        )
    }

    @Test
    fun unbekanntes_fenster_faellt_auf_das_umfeld_zurueck() {
        // Fenster noch nicht messbar (≤ 0 dp) → altes Verhalten, das
        // Umfeld entscheidet (keine Neuerung, ehrlicher Rückfall).
        assertEquals(300f, KlingelKarteRegeln.wirksameAnzichtHoeheDp(300f, 0f))
    }

    // ── W33-L21 Nachreichung: Stauchen statt Wischen ────────────────────────
    //
    // OHNE KORREKTUR ROT (am Code hergeleitet, Kotlin läuft am Server nicht):
    // darstellung() fehlt — die Karte wischte statt zu stauchen; am Emulator
    // (1280×720, Querlage, Dichte 2,75) lag die wirksame Sicht-Höhe bei
    // ~93,8 dp (720 px = 262 dp Fenster minus TopBar-Nachlass 88 dp minus
    // Boden-Slot 80 dp), der 456-dp-Inhalt lief in den Bildlauf und beide
    // Tasten blieben unter dem Rand.

    @Test
    fun kompakte_baustein_mathematik() {
        // Reine Baustein-Mathematik (KOMPAKT = Art-Zeile + Alias + Tasten):
        // 20 + 6 + 36 + 8 + 48 = 118.
        assertEquals(118f, KlingelKarteRegeln.kompaktBedarfDp())
        // W33-L23 B: MINIMAL = EINE Zeile — Tasten plus Rand je Seite:
        // 48 + 2 × 4 = 56 (die 30sp-Alias-Zeile entfällt).
        assertEquals(56f, KlingelKarteRegeln.minimalBedarfDp())
    }

    // ── W33-L23 B: engste Karte als EINE Zeile ──────────────────────────────
    //
    // OHNE KORREKTUR ROT (am Code hergeleitet): die MINIMAL-Stufe brauchte
    // 92 dp (36 + 8 + 48), die sichtbare Fläche in der Querlage ist aber
    // nur ~94 dp (minus Navigationsleisten-Einsatz) — zu knapp, die
    // 30sp-Alias-Zeile riss den Bedarf an die Grenze. Neu: EINE Zeile,
    // Bedarf = Tasten + 2 × 4 dp Rand = 56 dp.

    @Test
    fun engster_bedarf_passt_endlich_in_die_querlage() {
        // Neuer Grenz-Wert: die engste Karte liegt klar UNTER 64 dp —
        // der sichtbare Querlage-Freiraum (Tab-Leisten-Boden + Navigations-
        // leisten-Einsatz) fasst sie zuverlässig.
        assertTrue(KlingelKarteRegeln.minimalBedarfDp() <= 64f)
    }

    @Test
    fun gemessene_querlage_waehlt_minimal() {
        // Am-Emulator-Befund: ~93,8 dp wirksame Sicht-Höhe → MINIMAL.
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.MINIMAL,
            KlingelKarteRegeln.darstellung(93.8f),
        )
    }

    @Test
    fun grenze_118dp_waehlt_kompakt() {
        // Genau 118 dp = KOMPAKT-Bedarf → KOMPAKT (Art-Zeile passt noch).
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.KOMPAKT,
            KlingelKarteRegeln.darstellung(118f),
        )
    }

    @Test
    fun engste_querlage_staucht_auf_minimal() {
        // Am-Emulator-Befund: ~93,8 dp wirksame Sicht-Höhe. Der Regel-
        // Aufruf bekommt dieselbe Zahl wirksam (Umfeld ENGER als das
        // Fenster 262 dp). MINIMAL passt in die Sicht — ohne Wischen
        // bleiben Agentenname (Alias-Baustein) und beide Tasten sichtbar;
        // die KOMPAKT-Karte (118 dp) passt dort NICHT hinein.
        val engsteSicht = KlingelKarteRegeln.wirksameAnzichtHoeheDp(
            umfeldHoeheDp = 93.8f,
            fensterHoeheDp = querlageHoeheDenseDp,
        )
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.MINIMAL,
            KlingelKarteRegeln.darstellung(engsteSicht),
        )
        assertTrue(
            "MINIMAL-Karte passt in die gemessene Sicht (93,8 dp)",
            KlingelKarteRegeln.minimalBedarfDp() <= 93.8f,
        )
        assertTrue(KlingelKarteRegeln.kompaktBedarfDp() > 93.8f)
    }

    @Test
    fun engere_querlage_staucht_kompakt_mit_art_zeile() {
        // Die dichte-Querlage des Tests (262 dp, kein Scaffold-Boden gemappt):
        // Bildlauf-Wurf, aber die KOMPAKT-Karte (118 dp) passt — Art-Zeile,
        // Agentenname und beide Tasten ganz ohne Wischen.
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.KOMPAKT,
            KlingelKarteRegeln.darstellung(querlageHoeheDenseDp),
        )
        assertTrue(
            KlingelKarteRegeln.kompaktBedarfDp() <= querlageHoeheDenseDp,
        )
    }

    @Test
    fun beide_gestauten_stufen_erhalten_die_48dp_tasten() {
        // KEINE Stufe schrumpft unter das 48-dp-Touch-Ziel der Pills:
        // beide Baustein-Höhen tragen die volle TASTEN_DP.
        assertTrue(KlingelKarteRegeln.kompaktBedarfDp() >= KlingelKarteRegeln.TASTEN_DP)
        assertTrue(KlingelKarteRegeln.minimalBedarfDp() >= KlingelKarteRegeln.TASTEN_DP)
        assertTrue(
            KlingelKarteRegeln.kompaktBedarfDp() > KlingelKarteRegeln.minimalBedarfDp(),
        )
    }

    @Test
    fun hochformat_und_unbekannte_hoehe_bleiben_normal() {
        // Hochformat: Inhalt (456 dp) passt ins Umfeld (576 dp) → NORMAL,
        // dieselbe Karte wie zuvor (KEIN Stauchen im Hochformat).
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.NORMAL,
            KlingelKarteRegeln.darstellung(
                KlingelKarteRegeln.wirksameAnzichtHoeheDp(576f, hochformatHoeheDp),
            ),
        )
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.NORMAL,
            KlingelKarteRegeln.darstellung(hochformatHoeheDp),
        )
        // Unbekannte Höhe (≤ 0) → ehrlicher Rückfall NORMAL.
        assertEquals(
            KlingelKarteRegeln.KlingelDarstellung.NORMAL,
            KlingelKarteRegeln.darstellung(0f),
        )
    }
}
