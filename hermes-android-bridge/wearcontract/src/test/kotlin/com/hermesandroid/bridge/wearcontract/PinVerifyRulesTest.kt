package com.hermesandroid.bridge.wearcontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PIN-Material-Regeln (Design-SSOT §2/§6): reine Parameter-Prüfung —
 * Base64-Decodierbarkeit von hash/salt, iterations > 0; KEIN Crypto-Aufruf.
 */
class PinVerifyRulesTest {

    private fun b64(length: Int) = java.util.Base64.getEncoder().encodeToString(ByteArray(length))

    @Test
    fun `aktives gueltiges material gilt`() {
        val check = PinVerifyRules.validate(true, b64(32), b64(16), 120000)
        assertTrue(check.ok)
        assertEquals(PinVerifyRules.REASON_OK, check.reason)
    }

    @Test
    fun `validate akzeptiert p2w_pin_config direkt`() {
        val config = P2WPinConfig(P2WPinConfig.TYPE, true, b64(32), b64(16), 210000)
        assertTrue(PinVerifyRules.validate(config).ok)
    }

    @Test
    fun `aktives material ohne hash oder salz = missing_material`() {
        assertEquals(PinVerifyRules.REASON_MISSING_MATERIAL, PinVerifyRules.validate(true, null, b64(16), 1000).reason)
        assertEquals(PinVerifyRules.REASON_MISSING_MATERIAL, PinVerifyRules.validate(true, b64(32), null, 1000).reason)
        assertEquals(PinVerifyRules.REASON_MISSING_MATERIAL, PinVerifyRules.validate(true, "  ", b64(16), 1000).reason)
    }

    @Test
    fun `hash nicht base64 = hash_not_base64`() {
        val check = PinVerifyRules.validate(true, "%%%", b64(16), 1000)
        assertFalse(check.ok)
        assertEquals(PinVerifyRules.REASON_HASH_NOT_BASE64, check.reason)
    }

    @Test
    fun `salz nicht base64 = salt_not_base64`() {
        val check = PinVerifyRules.validate(true, b64(32), "nicht-base64!", 1000)
        assertFalse(check.ok)
        assertEquals(PinVerifyRules.REASON_SALT_NOT_BASE64, check.reason)
    }

    @Test
    fun `iterations 0 und negativ = iterations_not_positive`() {
        val nullA = PinVerifyRules.validate(true, b64(32), b64(16), 0)
        val negativ = PinVerifyRules.validate(true, b64(32), b64(16), -5)
        assertFalse(nullA.ok)
        assertFalse(negativ.ok)
        assertEquals(PinVerifyRules.REASON_ITERATIONS_NOT_POSITIVE, nullA.reason)
        assertEquals(PinVerifyRules.REASON_ITERATIONS_NOT_POSITIVE, negativ.reason)
    }

    @Test
    fun `inaktiv ohne material gilt ohne iterations-pruefung`() {
        val check = PinVerifyRules.validate(false, null, null, 0)
        assertTrue(check.ok)
        assertEquals(PinVerifyRules.REASON_OK, check.reason)
    }

    @Test
    fun `inaktiv mit muell-hash flaggt base64-fehler`() {
        val check = PinVerifyRules.validate(false, "%%", null, 0)
        assertFalse(check.ok)
        assertEquals(PinVerifyRules.REASON_HASH_NOT_BASE64, check.reason)
    }

    @Test
    fun `isBase64 leere und dekodierte zufalls-werte`() {
        assertFalse(PinVerifyRules.isBase64(""))
        assertFalse(PinVerifyRules.isBase64("%%=="))
        assertTrue(PinVerifyRules.isBase64(b64(37)))
        assertTrue(PinVerifyRules.isBase64("aGFzaA=="))
    }
}
