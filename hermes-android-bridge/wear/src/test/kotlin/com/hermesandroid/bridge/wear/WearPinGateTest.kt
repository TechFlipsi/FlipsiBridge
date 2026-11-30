package com.hermesandroid.bridge.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * W30 M1 (Lane W): PIN-Gate-Verifikation (Brief Punkt 7: „PIN-Gate-Verify
 (Test-Vektoren PBKDF2 mit bekannten Parametern“).
 *
 * Doppelt-Verband statt fremder Vektor-Tabelle:
 * 1. [referencePbkdf2] implementiert PBKDF2-HMAC-SHA256 HAND (Mac + F-Schleife)
 *    — UNABHÄNGIG von SecretKeyFactory; beide Wege müssen auf dasselbe
 *    Material laufen (klemmt jede Parametrierung, schlägt der Kreuztest an).
 * 2. Handy-Parametrierungs-Parität: 256-Bit-Ausgang, 16-Byte-Salt,
 *    Iterationszahl AUS dem Frame (nicht hartkodiert) — Tests decken sie ab.
 */
class WearPinGateTest {

    /** Hand-PBKDF2 (RFC 2898 §5.2): F(P,S,c,i) = U1 ⊕ U2 ⊕ ... mit U1 = PRF(P, S || INT(i)). */
    private fun referencePbkdf2(pin: String, salt: ByteArray, iterations: Int, keyLengthBits: Int): ByteArray {
        val keyBytes = keyLengthBits / 8
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val hLen = 32
        val blocks = (keyBytes + hLen - 1) / hLen
        val output = ByteArray(keyBytes)
        val blockLen = ((keyBytes + hLen - 1) / hLen) * hLen
        val full = ByteArray(blockLen)
        for (block in 1..blocks) {
            val saltPlusIndex = salt + byteArrayOf(
                (block ushr 24).toByte(),
                (block ushr 16).toByte(),
                (block ushr 8).toByte(),
                block.toByte(),
            )
            var u = mac.doFinal(saltPlusIndex)
            val acc = u.copyOf()
            for (round in 2..iterations) {
                u = mac.doFinal(u)
                for (j in acc.indices) acc[j] = (acc[j].toInt() xor u[j].toInt()).toByte()
            }
            acc.copyInto(full, (block - 1) * hLen)
        }
        full.copyInto(output)
        return output
    }

    private fun material(iterations: Int, pin: String, saltBytes: Int = 16): WearPinGate.Material {
        val salt = ByteArray(saltBytes) { (it * 3 + 1).toByte() }
        val hash = referencePbkdf2(pin, salt, iterations, 256)
        return WearPinGate.material(
            com.hermesandroid.bridge.wearcontract.P2WPinConfig(
                active = true,
                hashBase64 = Base64.getEncoder().encodeToString(hash),
                saltBase64 = Base64.getEncoder().encodeToString(salt),
                iterations = iterations,
            ),
        )
    }

    @Test
    fun `secretkeyfactory und hand-pbkdf2 erzeugen dasselbe material`() {
        val salt = ByteArray(16) { (it + 11).toByte() }
        val viaFactory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(javax.crypto.spec.PBEKeySpec("1234".toCharArray(), salt, 1_500, 256))
            .encoded
        assertTrue(viaFactory.contentEquals(referencePbkdf2("1234", salt, 1_500, 256)))
        assertEquals(32, viaFactory.size) // 256-Bit-Ausgang (Parität Handy-AppLock)
    }

    @Test
    fun `verify nimmt korrekte pin und verweigert fremde`() {
        val material = material(iterations = 1_500, pin = "1234")
        assertTrue(material.verifiable)
        assertTrue(WearPinGate.verify(material, "1234"))
        assertFalse(WearPinGate.verify(material, "1235"))
        assertFalse(WearPinGate.verify(material, "12345678"))
        assertFalse(WearPinGate.verify(material, ""))
    }

    @Test
    fun `iterationen kommen aus dem frame und werden dort verwendet`() {
        val correct = material(iterations = 1_500, pin = "1234")
        val otherIterations = material(iterations = 900, pin = "1234")
        // Jedes Material ist gegen die ITERATION-Zahl DES FRAMES verifizierbar:
        assertTrue(WearPinGate.verify(correct, "1234"))
        assertTrue(WearPinGate.verify(otherIterations, "1234"))
        assertEquals(1_500, correct.iterations)
        assertEquals(900, otherIterations.iterations)
        assertNotEquals(correct.hash, otherIterations.hash?.toList())
        assertTrue(correct.hash!!.contentEquals(referencePbkdf2("1234", correct.salt!!, 1_500, 256)))
        // HASH von 1_500 + Frame-Claim 900 → verify KIPPT (die Zahl kommt aus dem
        // Frame, der Derivate-Weg folgt ihr — nichts ist hartkodiert):
        val misMirror = WearPinGate.Material(
            active = true,
            iterations = 900,
            hash = correct.hash,
            salt = correct.salt,
        )
        assertFalse(WearPinGate.verify(misMirror, "1234"))
    }

    @Test
    fun `inaktive und kaputte materialien verifizieren nie`() {
        val inactive = WearPinGate.material(
            com.hermesandroid.bridge.wearcontract.P2WPinConfig(
                active = false,
                hashBase64 = null,
                saltBase64 = null,
                iterations = 0,
            ),
        )
        assertFalse(inactive.verifiable)
        assertFalse(WearPinGate.verify(inactive, "1234"))

        val broken = WearPinGate.material(
            com.hermesandroid.bridge.wearcontract.P2WPinConfig(
                active = true,
                hashBase64 = "!!!kein-base64!!!",
                saltBase64 = null,
                iterations = 1_000,
            ),
        )
        assertFalse(broken.verifiable)
        assertFalse(WearPinGate.verify(broken, "1234"))
    }
}
