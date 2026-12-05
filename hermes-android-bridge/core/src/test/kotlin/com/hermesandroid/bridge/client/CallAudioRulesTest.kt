package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W25 ANRUF-TONROUTE (Telefonat-Verband): JVM-reine Regel — Geräte-Auswahl
 * aus den VORHANDENEN Typen (Bluetooth-SCO vor Kabel-Headset vor USB;
 * A2DP ohne SCO = kein Telefonie-Bein) und die Rücksetzung am Anruf-Ende.
 * Die Android-Anwendung (ui/call/CallAudioRoute.kt) wendet die Entscheidung
 * fail-soft an — kein Build am kibot: dieser Test ist NUR am Stand-PC lauffähig.
 */
class CallAudioRulesTest {

    // ── Auswahl: Priorität Bluetooth > Kabel > USB ──────────────────────────

    @Test
    fun bluetooth_freisprechen_gewinnt_ueber_kabel_und_usb() {
        val d = CallAudioRules.deviceDecision(
            setOf(CallAudioRules.TYPE_USB_HEADSET, CallAudioRules.TYPE_WIRED_HEADSET,
                CallAudioRules.TYPE_BLUETOOTH_SCO),
        )
        assertTrue(d.switched)
        assertEquals(CallAudioRules.TYPE_BLUETOOTH_SCO, d.deviceType)
        assertTrue(d.scoRequested)
    }

    @Test
    fun kabel_headset_gewinnt_ueber_usb() {
        val d = CallAudioRules.deviceDecision(
            setOf(CallAudioRules.TYPE_USB_HEADSET, CallAudioRules.TYPE_WIRED_HEADSET),
        )
        assertTrue(d.switched)
        assertEquals(CallAudioRules.TYPE_WIRED_HEADSET, d.deviceType)
        assertFalse(d.scoRequested)
    }

    @Test
    fun usb_headset_allein_wird_gewaehlt() {
        val d = CallAudioRules.deviceDecision(setOf(CallAudioRules.TYPE_USB_HEADSET))
        assertTrue(d.switched)
        assertEquals(CallAudioRules.TYPE_USB_HEADSET, d.deviceType)
        assertFalse(d.scoRequested)
    }

    // ── Kein Gesprächsgerät = Medien-Route bleibt (KEIN Ohrhörer-Wechsel) ───

    @Test
    fun nur_hoerer_oder_lautsprecher_kein_wechsel() {
        // Gepeinte Ohrhörer-/Lautsprecher-Typen (AudioDeviceInfo): keine dieser
        // Kombinationen schaltet die Gesprächs-Route an.
        for (internal in listOf(
            setOf<Int>(),                       // gar nichts (Stumm-/Spezial-Fall)
            setOf(2),                           // BUILTIN_SPEAKER
            setOf(1),                           // BUILTIN_EARPIECE
            setOf(1, 2),                        // beides
        )) {
            // 1 = TYPE_BUILTIN_EARPIECE, 2 = TYPE_BUILTIN_SPEAKER (gepinnt hier).
            val d = CallAudioRules.deviceDecision(internal)
            assertFalse("Kein Wechsel ohne externes Gerät: $internal", d.switched)
            assertEquals(CallAudioRules.NO_DEVICE, d.deviceType)
            assertFalse(d.scoRequested)
        }
    }

    @Test
    fun a2dp_ohne_sco_ist_kein_telefonie_bein() {
        // BT-Lautsprecher/Musik-Bein allein: kein Mikro-Kontext → Medien-Route.
        val d = CallAudioRules.deviceDecision(setOf(CallAudioRules.TYPE_BLUETOOTH_A2DP))
        assertFalse(d.switched)
        assertFalse(d.scoRequested)
    }

    @Test
    fun leere_geraeteliste_kein_wechsel() {
        assertFalse(CallAudioRules.deviceDecision(emptyList()).switched)
    }

    // ── Rücksetzung: alles zurück, NUR wenn je angesetzt ────────────────────

    @Test
    fun ruecksetzung_nach_angesetzter_route_räumt_alles() {
        val plan = CallAudioRules.resetPlan(callWasActive = true)
        assertTrue(plan.clearCommunicationDevice)
        assertTrue(plan.modeNormal)
        assertTrue(plan.stopSco)
    }

    @Test
    fun ruecksetzung_ohne_ansatz_faellt_nicht_in_fremde_modes() {
        // Der Call lief über die (bestehende) Medien-Route — kein Modus-Fingern.
        val plan = CallAudioRules.resetPlan(callWasActive = false)
        assertFalse(plan.clearCommunicationDevice)
        assertFalse(plan.modeNormal)
        assertFalse(plan.stopSco)
    }

    // ── Konstanten-Parität (gepinnt = AudioDeviceInfo API-33-Stand) ─────────

    @Test
    fun gepinnte_typkonstanten_bleichbleiben() {
        assertEquals(3, CallAudioRules.TYPE_WIRED_HEADSET)
        assertEquals(4, CallAudioRules.TYPE_WIRED_HEADPHONES)
        assertEquals(7, CallAudioRules.TYPE_BLUETOOTH_SCO)
        assertEquals(8, CallAudioRules.TYPE_BLUETOOTH_A2DP)
        assertEquals(22, CallAudioRules.TYPE_USB_HEADSET)
        assertEquals(0, CallAudioRules.NO_DEVICE)
    }
}
