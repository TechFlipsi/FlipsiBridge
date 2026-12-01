package com.hermesandroid.bridge.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30-W10 (Lane P): Vertrags-Test der Restore-Gatter-Faser
 * [ChatRestoreGateRules.shouldLoad] — die Vier-Shapes der Screen-Lebenszeit
 * plus die Heil- und Loop-Ränder. JVM-rein, kein Compose/Robolectric.
 *
 * Anker der Befund-Klasse (c/H4, V-Karte §1.6): der saveable Gatter-Flag
 * kann TRUE restaurieren (Prozesstod-Hintergrund-Bundle), während der
 * Verlauf LEER restauriert (Saver-/Alt-Bundle-Form) — der frühere
 * unbedingte Early-Return blockt dann den EINZIGEN Disk-Load der Screen-
 * Lebenszeit: „leer trotz VOLL-Store“. Der Heil-Shape (Test 3) ist die
 * geschlossene Klasse; die Tests 4-6 beweisen, dass er KEINEN Reload-Loop
 * öffnet und den Zufrieden-/Rotation-Pfad byte-identisch hält.
 */
class ChatRestoreGateRulesTest {

    /** Frischer Mount (Gatter FALSE): der Disk-Load läuft — unverändert. */
    @Test
    fun freshMountLoadsExactlyOnce() {
        assertTrue(ChatRestoreGateRules.shouldLoad(gateRestored = false, gateTried = false, messagesEmpty = true))
        // Gatter FALSE blockiert NIE den Load (Parität zum früheren
        // `if (historyRestored) return@LaunchedEffect`): der Flag-FALSE-Pfad
        // trug die EINMAL-Semantik nur über den Flag selbst.
        assertTrue(ChatRestoreGateRules.shouldLoad(gateRestored = false, gateTried = true, messagesEmpty = false))
        assertTrue(ChatRestoreGateRules.shouldLoad(gateRestored = false, gateTried = true, messagesEmpty = true))
    }

    /** Zufrieden restauriert (Gatter TRUE + Verlauf da): KEIN IO — Rotation-/Prozesstod-Pfad unverändert. */
    @Test
    fun satisfiedRestoreSkipsIo() {
        assertFalse(ChatRestoreGateRules.shouldLoad(gateRestored = true, gateTried = false, messagesEmpty = false))
        assertFalse(ChatRestoreGateRules.shouldLoad(gateRestored = true, gateTried = true, messagesEmpty = false))
    }

    /**
     * DER H4-Heil-Shape: Gatter TRUE (Zombie aus dem Bundle) + Verlauf LEER
     * + noch nie ein Versuch dieser Screen-Lebenszeit → der VOLL-Store-Load
     * läuft GENAU EINMAL, statt für immer zu verhungern.
     */
    @Test
    fun starvationShapeHealsWithOneLoad() {
        assertTrue(ChatRestoreGateRules.shouldLoad(gateRestored = true, gateTried = false, messagesEmpty = true))
    }

    /** Nach dem Heil-Versuch (Tried) kehrt KEIN Reload-Loop zurück — auch bei leerer Platte. */
    @Test
    fun afterHealNoReloadLoop() {
        assertFalse(ChatRestoreGateRules.shouldLoad(gateRestored = true, gateTried = true, messagesEmpty = true))
        assertFalse(ChatRestoreGateRules.shouldLoad(gateRestored = true, gateTried = true, messagesEmpty = false))
    }

    /**
     * Zustands-Raum ( exhaustiv, 2×2×2 ): GENAU die vier erlaubten TRUEs —
     * frisch (3×) + Heil-Shape (1×); alles andere ist blockiert. Diese
     * Zeile ist der pinierte Vertrag, der eine künftige Faser-Änderung
     * laut scheitern lässt, statt still die H4-Klasse wieder zu öffnen.
     */
    @Test
    fun exhaustiveTruthTable() {
        val expected = mapOf(
            Triple(false, false, false) to true,
            Triple(false, false, true) to true,
            Triple(false, true, false) to true,
            Triple(false, true, true) to true,
            Triple(true, false, false) to false,
            Triple(true, false, true) to true, // EINZIGER Heil-TRUE hinter Gatter-TRUE
            Triple(true, true, false) to false,
            Triple(true, true, true) to false,
        )
        for ((input, soll) in expected) {
            val (restored, tried, empty) = input
            val ist = ChatRestoreGateRules.shouldLoad(restored, tried, empty)
            if (soll) assertTrue("soll TRUE: restored=$restored tried=$tried empty=$empty", ist)
            else assertFalse("soll FALSE: restored=$restored tried=$tried empty=$empty", ist)
        }
    }
}
