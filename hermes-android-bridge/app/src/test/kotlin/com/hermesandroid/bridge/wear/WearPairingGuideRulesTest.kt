package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.WearPairingRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L: Guide-Regeln des Uhr-Pairings (Handy-Seite, Design §5/§6) —
 * Stationen, [L5]-Idempotenz je Welle, ehrliche Abbruch-Kurzel.
 */
class WearPairingGuideRulesTest {

    private val start = WearPairingGuideRules.initial()

    @Test
    fun `initial — idle ohne stand`() {
        assertEquals(WearPairingGuideRules.Stage.IDLE, start.stage)
        assertNull(start.watchDeviceId)
        assertNull(start.watchFingerprintDisplay)
        assertNull(start.detail)
        assertFalse(WearPairingGuideRules.isGuideActive(start))
    }

    // ── key_present (Schritt 4, [L5] max 1 je Welle, D8) ──────────────────────

    @Test
    fun `erster key_present bildet deviceId und fingerprint ab`() {
        val next = WearPairingGuideRules.applyKeyPresent(
            start, "0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0", "AABB CCDD",
        )
        assertEquals(WearPairingGuideRules.Stage.KEYS_CREATED, next!!.stage)
        assertEquals("0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0", next.watchDeviceId)
        assertEquals("AABB CCDD", next.watchFingerprintDisplay)
    }

    @Test
    fun `wiederholter key_present wird verworfen (kein state-spam)`() {
        val first = WearPairingGuideRules.applyKeyPresent(start, "dev-1", "FP1")!!
        val second = WearPairingGuideRules.applyKeyPresent(first, "dev-2", "FP2")
        assertNull(second) // [L5]: KeyPresent max 1 je Guide-Welle
        assertEquals("dev-1", first.watchDeviceId)
    }

    @Test
    fun `key_present ohne deviceId leer verworfen`() {
        assertNull(WearPairingGuideRules.applyKeyPresent(start, "", "FP"))
    }

    // ── pair_event-Stationen (§5) ─────────────────────────────────────────────

    @Test
    fun `stationen cfg_keys_connect_enrolled_active folgen §5`() {
        var state = start
        state = WearPairingGuideRules.applyPairEvent(state, WearPairingRules.STEP_CFG_RECEIVED, true, null)!!
        assertEquals(WearPairingGuideRules.Stage.CFG_DELIVERED, state.stage)
        state = WearPairingGuideRules.applyPairEvent(state, WearPairingRules.STEP_KEYS_GENERATED, true, null)!!
        assertEquals(WearPairingGuideRules.Stage.KEYS_CREATED, state.stage)
        state = WearPairingGuideRules.applyPairEvent(state, WearPairingRules.STEP_CONNECT_TRY, true, null)!!
        assertEquals(WearPairingGuideRules.Stage.CONNECTING, state.stage)
        state = WearPairingGuideRules.applyPairEvent(state, WearPairingRules.STEP_ENROLLED, true, null)!!
        assertEquals(WearPairingGuideRules.Stage.ENROLLED, state.stage)
        state = WearPairingGuideRules.applyPairEvent(state, WearPairingRules.STEP_SESSION_ACTIVE, true, null)!!
        assertEquals(WearPairingGuideRules.Stage.ACTIVE, state.stage)
        // Welle lebt ab der cfg-Ansage (Stationen zwischen cfg und active):
        val mid = WearPairingGuideRules.applyKeyPresent(
            WearPairingGuideRules.applyPairEvent(
                start, WearPairingRules.STEP_CFG_RECEIVED, true, null)!!, "dev-1", null)!!
        assertTrue(WearPairingGuideRules.isGuideActive(mid))
        // IDLE/ABORTED/ACTIVE = kein empfangsfähiges Welle-Fenster:
        assertFalse(WearPairingGuideRules.isGuideActive(start))
        assertFalse(WearPairingGuideRules.isGuideActive(state)) // Ende der Welle
    }

    @Test
    fun `wiederholte steps werden idempotent verworfen (L5)`() {
        val once = WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_CFG_RECEIVED, true, null)!!
        val twice = WearPairingGuideRules.applyPairEvent(once, WearPairingRules.STEP_CFG_RECEIVED, true, null)
        assertNull(twice)
        assertEquals(1, once.stepsSeen.size)
    }

    @Test
    fun `connect_denied führt ehrlich in aborted mit kurzel`() {
        val denied = WearPairingGuideRules.applyPairEvent(
            start, WearPairingRules.STEP_CONNECT_DENIED, false,
            WearPairingRules.DETAIL_PASSWORD_REQUIRED,
        )!!
        assertEquals(WearPairingGuideRules.Stage.ABORTED, denied.stage)
        assertEquals("password-required", denied.detail)
        assertFalse(WearPairingGuideRules.isGuideActive(denied))
    }

    @Test
    fun `w30-w12-töne device-revoked und bad-token werden zu ehrlichen zeilen (D2-F1-leg)`() {
        // Vor der W14-Allowlist-Erweiterung blieb der Handy-Guide in CONNECTING
        // stehen (die Uhr hatte die Kurzel am isValidDetail-Tor verworfen —
        // KEIN w2p_pair_event erreichte das Handy). Quelle der Welt:
        // tools/android_relay.py — H-1-Tombstone-Tor (403 device-revoked) und
        // bad-token (tot Code nach Code-Rotation [L2]).
        for (tone in listOf(
            WearPairingRules.DETAIL_DEVICE_REVOKED,
            WearPairingRules.DETAIL_BAD_TOKEN,
        )) {
            val aborted = WearPairingGuideRules.applyPairEvent(
                start, WearPairingRules.STEP_CONNECT_DENIED, false, tone,
            )!!
            assertEquals(WearPairingGuideRules.Stage.ABORTED, aborted.stage)
            assertEquals(tone, aborted.detail)
            assertFalse(WearPairingGuideRules.isGuideActive(aborted))
        }
    }

    @Test
    fun `cfg_invalid trägt den reason-kurzel ins abbruchs-detail`() {
        val invalid = WearPairingGuideRules.applyPairEvent(
            start, WearPairingRules.STEP_CFG_INVALID, false,
            WearPairingRules.REASON_CODE_NOT_BASE64,
        )!!
        assertEquals(WearPairingGuideRules.Stage.ABORTED, invalid.stage)
        assertEquals(WearPairingRules.REASON_CODE_NOT_BASE64, invalid.detail)
    }

    @Test
    fun `unbekannter step oder illegaler detail verworfen (vertragsform)`() {
        assertNull(WearPairingGuideRules.applyPairEvent(start, "phantom_step", true, null))
        assertNull(WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_CONNECT_DENIED, false, "text=geheimercode"))
        assertNull(WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_CFG_INVALID, false, ""))
        // Step-gebundene Form: cfg_invalid verweigert die X-Bridge-Familie
        // (die gehört ZUM connect_denied) und umgekehrt:
        assertNull(WearPairingGuideRules.applyPairEvent(
            start, WearPairingRules.STEP_CFG_INVALID, false, WearPairingRules.DETAIL_DEVICE_CAP))
        assertNull(WearPairingGuideRules.applyPairEvent(
            start, WearPairingRules.STEP_CONNECT_DENIED, false, WearPairingRules.REASON_CODE_NOT_BASE64))
    }

    @Test
    fun `fehlerfall anderer schritte ist keine vertragsform (null)`() {
        // ok=false für enroll/keys/cfg_received ist nicht definiert — verworfen:
        assertNull(WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_ENROLLED, false, null))
        assertNull(WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_KEYS_GENERATED, false, null))
        assertNull(WearPairingGuideRules.applyPairEvent(start, WearPairingRules.STEP_CFG_RECEIVED, false, null))
    }

    @Test
    fun `detail-kurzel-familie bleibt geprüft in der faser`() {
        // Nur die X-Bridge-Error-Familie darf als Abbruch-Detail weiterleben:
        assertTrue(WearPairingRules.isValidDetail(WearPairingRules.DETAIL_DEVICE_CAP))
        // Der cfg_invalid-Reason ist KEIN Detail-Kurzel — wird als eigener
        // Detail-Text (REASON-Form) geführt, bewusst NICHT durch die Allowlist:
        assertFalse(WearPairingRules.isValidDetail(WearPairingRules.REASON_CODE_NOT_BASE64))
    }
}
