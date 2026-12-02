package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W17 (F1 + F2) — reine Handshake-Policy-Regeln (JVM, kein Android).
 *
 * F1: code-in-use-Antworten (Header/Close-Code) sind KEINE Auth-Ausrutscher.
 * F2: Passwort-Tor stoppt die Auto-Retries und triggert den App-Prompt;
 *     Passwort-Form spiegt die /password_set-Validierung des Relays.
 */
class PairingHandshakePolicyTest {

    @Test
    fun `nur bekannte Maschinen-Codes kommen durch den Header-Peer`() {
        assertEquals(
            PairingHandshakePolicy.ERROR_CODE_IN_USE,
            PairingHandshakePolicy.handshakeError("code-in-use"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_PASSWORD_REQUIRED,
            PairingHandshakePolicy.handshakeError("password-required"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_PASSWORD_INVALID,
            PairingHandshakePolicy.handshakeError("password-invalid"),
        )
        // W31-R5: die drei neuen Vertrags-Kürzel laufen JETZT durch den
        // Handy-Header-Peer (vorher null → generischer Netz-Fehler).
        assertEquals(
            PairingHandshakePolicy.ERROR_BAD_TOKEN,
            PairingHandshakePolicy.handshakeError("bad-token"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_REVOKED,
            PairingHandshakePolicy.handshakeError("device-revoked"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_CAP,
            PairingHandshakePolicy.handshakeError("device-cap"),
        )
        // Müll/Leer: KEIN Signal (kein falscher Prompt, kein falscher Snack).
        assertEquals(null, PairingHandshakePolicy.handshakeError(null))
        assertEquals(null, PairingHandshakePolicy.handshakeError(""))
        assertEquals(null, PairingHandshakePolicy.handshakeError("code-in-use "))
        assertEquals(null, PairingHandshakePolicy.handshakeError("HACKED"))
    }

    @Test
    fun `code-in-use und Passwort-Tor korrekt klassifiziert, kein Streak-Bump`() {
        assertTrue(
            PairingHandshakePolicy.isCodeInUse(PairingHandshakePolicy.ERROR_CODE_IN_USE),
        )
        assertTrue(
            PairingHandshakePolicy.isPasswordGate(PairingHandshakePolicy.ERROR_PASSWORD_REQUIRED),
        )
        assertTrue(
            PairingHandshakePolicy.isPasswordGate(PairingHandshakePolicy.ERROR_PASSWORD_INVALID),
        )
        assertFalse(
            PairingHandshakePolicy.isPasswordGate(PairingHandshakePolicy.ERROR_CODE_IN_USE),
        )
        // F1-Kern: code-in-use ist KEIN Auth-Fehlversuch (der Code war korrekt).
        assertFalse(PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_CODE_IN_USE))
        // Passwort-Tor ebenfalls nicht (separater Prompt-Pfad statt Sperre).
        assertFalse(PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_PASSWORD_REQUIRED))
        // Fehlender Code (null) bleibt im hergebrachten Auth-Pfad.
        assertTrue(PairingHandshakePolicy.shouldBumpAuthStreak(null))
    }

    @Test
    fun `race-slot close-code 4403 = code-in-use-Semantik`() {
        assertTrue(PairingHandshakePolicy.closeCodeMeansCodeInUse(4403))
        assertFalse(PairingHandshakePolicy.closeCodeMeansCodeInUse(1000))
        assertFalse(PairingHandshakePolicy.closeCodeMeansCodeInUse(1006))
        assertFalse(PairingHandshakePolicy.closeCodeMeansCodeInUse(4404))
    }

    @Test
    fun `w30-w12-dreiton-welt am close-code-bund (4404-4405 neben 4403)`() {
        // Quelle _device_gate_close_tone (tools/android_relay.py): rejected →
        // 4403, revoked → 4404, device-cap → 4405 — je Kurzel EXAKT die
        // X-Bridge-Error-Familie (kein Reason-Parsen am Client nötig).
        assertEquals(
            PairingHandshakePolicy.ERROR_CODE_IN_USE,
            PairingHandshakePolicy.closeCodeTone(4403),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_REVOKED,
            PairingHandshakePolicy.closeCodeTone(4404),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_CAP,
            PairingHandshakePolicy.closeCodeTone(4405),
        )
        // Unbekannt/Netz-Ecke bleibt null — kein Müll-Code wird zum Signal:
        assertNull(PairingHandshakePolicy.closeCodeTone(1006))
        assertNull(PairingHandshakePolicy.closeCodeTone(4400))
        assertNull(PairingHandshakePolicy.closeCodeTone(4406))
        // Der bestehende 4403-Verband wird NICHT verbogen:
        assertTrue(PairingHandshakePolicy.closeCodeMeansCodeInUse(4403))
        assertFalse(PairingHandshakePolicy.closeCodeMeansCodeInUse(4405))
    }

    @Test
    fun `w30-tonkürzel device-revoked und bad-token sind kurzel-echt`() {
        assertEquals("device-revoked", PairingHandshakePolicy.ERROR_DEVICE_REVOKED)
        assertEquals("bad-token", PairingHandshakePolicy.ERROR_BAD_TOKEN)
        assertEquals("device-cap", PairingHandshakePolicy.ERROR_DEVICE_CAP)
        // W31-R5: der Handy-Header-Peer (handshakeError) trägt JEDES Kürzel
        // ehrlich durch — der W31-Kandidat (D2-F1-Rand) ist abgelöst; Müll
        // bleibt trotzdem Müll (exakt-Vergleich, kein Trim, kein Lowercase).
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_REVOKED,
            PairingHandshakePolicy.handshakeError("device-revoked"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_BAD_TOKEN,
            PairingHandshakePolicy.handshakeError("bad-token"),
        )
        assertEquals(
            PairingHandshakePolicy.ERROR_DEVICE_CAP,
            PairingHandshakePolicy.handshakeError("device-cap"),
        )
    }

    @Test
    fun `w31-r5 klassifikation — bad-token zählt, verwaltung zählt nie, alt-verbände halten`() {
        // Helper-Klassifikation je Kürzel ehrlich:
        assertTrue(PairingHandshakePolicy.isBadToken(PairingHandshakePolicy.ERROR_BAD_TOKEN))
        assertFalse(PairingHandshakePolicy.isBadToken(PairingHandshakePolicy.ERROR_CODE_IN_USE))
        assertFalse(PairingHandshakePolicy.isBadToken(PairingHandshakePolicy.ERROR_DEVICE_REVOKED))
        assertFalse(PairingHandshakePolicy.isBadToken(PairingHandshakePolicy.ERROR_DEVICE_CAP))
        assertFalse(PairingHandshakePolicy.isBadToken(null))
        assertTrue(PairingHandshakePolicy.isDeviceRevoked(PairingHandshakePolicy.ERROR_DEVICE_REVOKED))
        assertFalse(PairingHandshakePolicy.isDeviceRevoked(PairingHandshakePolicy.ERROR_BAD_TOKEN))
        assertTrue(PairingHandshakePolicy.isDeviceCap(PairingHandshakePolicy.ERROR_DEVICE_CAP))
        assertFalse(PairingHandshakePolicy.isDeviceCap(PairingHandshakePolicy.ERROR_DEVICE_REVOKED))
        // Streak-Entscheid: bad-token = ECHTER Auth-Fehlversuch → zählt.
        assertTrue(
            PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_BAD_TOKEN),
        )
        // Verwaltungs-Ablehnung zählt NIE (W31-R5-Kern — der Streak-Filter
        // trägt die Verwaltungs-Familie zusätzlich zu code-in-use/Passwort).
        assertFalse(
            PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_DEVICE_REVOKED),
        )
        assertFalse(
            PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_DEVICE_CAP),
        )
        // W17.1-Regeln unverändert: code-in-use + Passwort-Tor zählen NIE.
        assertFalse(PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_CODE_IN_USE))
        assertFalse(PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_PASSWORD_REQUIRED))
        assertFalse(PairingHandshakePolicy.shouldBumpAuthStreak(PairingHandshakePolicy.ERROR_PASSWORD_INVALID))
        // Fehlender Code bleibt im hergebrachten Auth-Pfad (Netz-Ecke).
        assertTrue(PairingHandshakePolicy.shouldBumpAuthStreak(null))
        // Verwaltungs-Ablehnung ist genau die revoked/cap-Familie:
        assertTrue(PairingHandshakePolicy.isManagementRejection(PairingHandshakePolicy.ERROR_DEVICE_REVOKED))
        assertTrue(PairingHandshakePolicy.isManagementRejection(PairingHandshakePolicy.ERROR_DEVICE_CAP))
        assertFalse(PairingHandshakePolicy.isManagementRejection(PairingHandshakePolicy.ERROR_BAD_TOKEN))
        assertFalse(PairingHandshakePolicy.isManagementRejection(PairingHandshakePolicy.ERROR_CODE_IN_USE))
        assertFalse(PairingHandshakePolicy.isManagementRejection(PairingHandshakePolicy.ERROR_PASSWORD_REQUIRED))
        assertFalse(PairingHandshakePolicy.isManagementRejection(null))
    }

    @Test
    fun `passwort-form spiegt die server-validierung (8 bis 256)`() {
        assertFalse(PairingHandshakePolicy.passwordAllowed(null))
        assertFalse(PairingHandshakePolicy.passwordAllowed(""))
        assertFalse(PairingHandshakePolicy.passwordAllowed("kurz"))
        assertTrue(PairingHandshakePolicy.passwordAllowed("12345678"))
        // Passworte mit Leerzeichen sind legitime Passworte (kein trim) —
        // 8 Spaces = Länge 8 = durchgelassen (der Hash rechnet exakt).
        assertTrue(PairingHandshakePolicy.passwordAllowed("        "))
        assertTrue(PairingHandshakePolicy.passwordAllowed("a 234567"))
        assertTrue(PairingHandshakePolicy.passwordAllowed("x".repeat(256)))
        assertFalse(PairingHandshakePolicy.passwordAllowed("x".repeat(257)))
    }
}
