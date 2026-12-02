package com.hermesandroid.bridge.wearcontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L: WearPairingRules-Validatoren (Design-SSOT §4/§11) — cfg-Felder,
 * Modus-/Schritt-Konstanten, Detail-Allowlist und die [L5]-Guide-Caps.
 */
class WearPairingRulesTest {

    private fun cfg(
        relayUrl: String = "https://192.168.1.7:8443",
        code: String? = "QUJDREVGRw==",
        agentId: String = "agent-core",
        alias: String = "Sirs Uhr",
    ) = P2WPairConfig(P2WPairConfig.TYPE, relayUrl, code, agentId, alias)

    // ── Validierung (PinVerifyRules-Form) ────────────────────────────────────

    @Test
    fun `gültige cfg — mit und ohne code`() {
        val ok = WearPairingRules.validate(cfg())
        assertTrue(ok.ok)
        assertEquals(WearPairingRules.REASON_OK, ok.reason)

        val ohne = WearPairingRules.validate(cfg(code = null))
        assertTrue(ohne.ok)  // null = Handy hält keines — legal, Uhr bricht dann ehrlich ab
    }

    @Test
    fun `blank relay url verworfen`() {
        val check = WearPairingRules.validate(cfg(relayUrl = ""))
        assertFalse(check.ok)
        assertEquals(WearPairingRules.REASON_RELAY_URL_BLANK, check.reason)

        val ws = WearPairingRules.validate(cfg(relayUrl = "ws://10.0.2.2:8792"))
        assertTrue(ws.ok)  // Drill-Welt ws:// ist legal — nur non-blank ist Vertragsform
    }

    @Test
    fun `code nicht base64 verworfen`() {
        val check = WearPairingRules.validate(cfg(code = "!!!nicht-b64!!!"))
        assertFalse(check.ok)
        assertEquals(WearPairingRules.REASON_CODE_NOT_BASE64, check.reason)

        val blank = WearPairingRules.validate(cfg(code = ""))
        assertFalse(blank.ok)  // blank = NICHT null = kaputter Transfer
        assertEquals(WearPairingRules.REASON_CODE_NOT_BASE64, blank.reason)
    }

    @Test
    fun `blank agentId und blank alias verworfen`() {
        assertEquals(WearPairingRules.REASON_AGENT_ID_BLANK, WearPairingRules.validate(cfg(agentId = "")).reason)
        assertEquals(WearPairingRules.REASON_ALIAS_BLANK, WearPairingRules.validate(cfg(alias = "")).reason)
    }

    @Test
    fun `base64-Norm ist RFC 4648 standard (pin-parität)`() {
        assertTrue(WearPairingRules.isBase64("aGFzaA=="))
        assertTrue(WearPairingRules.isBase64("QUJD"))
        assertFalse(WearPairingRules.isBase64(null))
        assertFalse(WearPairingRules.isBase64("a_gf"))
        val raw = byteArrayOf(1, 2, 3, 200.toByte())
        // Roundtrip: base64Of → isBase64 → decode identisch (Norm-Verband).
        val encoded = WearPairingRules.base64Of(raw)
        assertTrue(java.util.Arrays.equals(raw, java.util.Base64.getDecoder().decode(encoded)))
    }

    // ── Modus + Schritte ─────────────────────────────────────────────────────

    @Test
    fun `mode-konstanten nur own und mirror`() {
        assertTrue(WearPairingRules.isValidMode(P2WMode.MODE_OWN))
        assertTrue(WearPairingRules.isValidMode(P2WMode.MODE_MIRROR))
        assertFalse(WearPairingRules.isValidMode("own2"))
        assertFalse(WearPairingRules.isValidMode(""))
        assertEquals("mirror", P2WMode.MODE_MIRROR)
        assertEquals("own", P2WMode.MODE_OWN)
    }

    @Test
    fun `exakt 7 schrittkonstanten, alle zustellbar`() {
        assertEquals(
            listOf(
                "cfg_received", "cfg_invalid", "keys_generated",
                "connect_try", "connect_denied", "enrolled", "session_active",
            ),
            WearPairingRules.ALL_STEPS,
        )
        for (step in WearPairingRules.ALL_STEPS) {
            assertTrue(WearPairingRules.isValidStep(step))
        }
        assertFalse(WearPairingRules.isValidStep("cfg_received2"))
        assertFalse(WearPairingRules.isValidStep(""))
    }

    @Test
    fun `detail-allowlist ist exakt die X-Bridge-Error-Familie`() {
        assertTrue(WearPairingRules.isValidDetail(null))
        for (detail in WearPairingRules.ALL_DETAILS) {
            assertTrue(WearPairingRules.isValidDetail(detail))
        }
        assertEquals("code-in-use", WearPairingRules.DETAIL_CODE_IN_USE)
        assertEquals("device-cap", WearPairingRules.DETAIL_DEVICE_CAP)
        assertEquals("password-required", WearPairingRules.DETAIL_PASSWORD_REQUIRED)
        assertEquals("password-invalid", WearPairingRules.DETAIL_PASSWORD_INVALID)
        // W30-W14 (Jäger-Delta D2-F1): die W12-Töne sind in der Familie — die
        // Uhr wirft die ehrlichen H-1-/Rotations-Ablehnungs-Zeilen nicht mehr
        // weg, der Handy-Guide bekommt die Kurzel durchgelassen:
        assertEquals("device-revoked", WearPairingRules.DETAIL_DEVICE_REVOKED)
        assertEquals("bad-token", WearPairingRules.DETAIL_BAD_TOKEN)
        assertTrue(WearPairingRules.isValidDetail(WearPairingRules.DETAIL_DEVICE_REVOKED))
        assertTrue(WearPairingRules.isValidDetail(WearPairingRules.DETAIL_BAD_TOKEN))
        // NIE Schlüssel-/Code-Material als Detail:
        assertFalse(WearPairingRules.isValidDetail("QUJDREVGRw=="))
        assertFalse(WearPairingRules.isValidDetail("code=QUJD"))
        assertFalse(WearPairingRules.isValidDetail(""))
    }

    @Test
    fun `detail-form je step gebunden (cfg=REASON, denied=X-Bridge-Familie)`() {
        // cfg_invalid trägt die REASON-Formen der cfg-Validierung:
        for (reason in WearPairingRules.ALL_REASONS) {
            assertTrue(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_CFG_INVALID, reason))
        }
        // connect_denied trägt die X-Bridge-Error-Familie:
        for (detail in WearPairingRules.ALL_DETAILS) {
            assertTrue(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_CONNECT_DENIED, detail))
        }
        // KEINE Vermischung (kein Code-/Schlüssel-Material möglich):
        assertFalse(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_CFG_INVALID, WearPairingRules.DETAIL_DEVICE_CAP))
        assertFalse(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_CONNECT_DENIED, WearPairingRules.REASON_CODE_NOT_BASE64))
        // Andere Schritte: nur null (kein Fehl-Detail im Vertrag):
        assertTrue(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_ENROLLED, null))
        assertFalse(WearPairingRules.isValidDetailForStep(WearPairingRules.STEP_ENROLLED, "everything"))
        // Die allgemeine Allowlist bleibt exakt die X-Bridge-Familie:
        assertTrue(WearPairingRules.isValidDetail(WearPairingRules.DETAIL_PASSWORD_REQUIRED))
        assertFalse(WearPairingRules.isValidDetail(WearPairingRules.REASON_CODE_NOT_BASE64))
    }

    // ── [L5] Guide-Welle-Caps ────────────────────────────────────────────────

    @Test
    fun `caps — ausserhalb der welle sendet die uhr keinen frame`() {
        val caps = WearPairingRules.GuideWaveCaps()
        assertFalse(caps.maySendStep(WearPairingRules.STEP_CFG_RECEIVED))
        assertFalse(caps.maySendKeyPresent())
        assertFalse(caps.waveActive)
        caps.markStepSent(WearPairingRules.STEP_CFG_RECEIVED)
        caps.markKeyPresentSent()
        assertFalse(caps.maySendStep(WearPairingRules.STEP_CFG_RECEIVED))
    }

    @Test
    fun `caps — je schritt max 1 je welle, welle offen bis endWave`() {
        val caps = WearPairingRules.GuideWaveCaps()
        caps.beginWave()
        assertTrue(caps.waveActive)
        assertTrue(caps.maySendStep(WearPairingRules.STEP_KEYS_GENERATED))
        caps.markStepSent(WearPairingRules.STEP_KEYS_GENERATED)
        // Wiederholung desselben Schritts = verboten (kein Frame-Spam):
        assertFalse(caps.maySendStep(WearPairingRules.STEP_KEYS_GENERATED))
        // ANDERE Schritte bleiben frei:
        assertTrue(caps.maySendStep(WearPairingRules.STEP_CONNECT_TRY))
        // Unbekannter Schritt niemals zustellbar:
        assertFalse(caps.maySendStep("phantom_step"))
    }

    @Test
    fun `caps — w2p_key_present max 1 je guide-welle`() {
        val caps = WearPairingRules.GuideWaveCaps()
        caps.beginWave()
        assertTrue(caps.maySendKeyPresent())
        caps.markKeyPresentSent()
        assertFalse(caps.maySendKeyPresent())
        // Neue Welle (Re-Provision [L2]) = freigeben:
        caps.beginWave()
        assertTrue(caps.maySendKeyPresent())
    }

    @Test
    fun `caps — endWave räumt und sperrt sofort`() {
        val caps = WearPairingRules.GuideWaveCaps()
        caps.beginWave()
        caps.markStepSent(WearPairingRules.STEP_ENROLLED)
        caps.endWave()
        assertFalse(caps.waveActive)
        assertTrue(!caps.maySendStep(WearPairingRules.STEP_ENROLLED))
        assertTrue(!caps.maySendKeyPresent())
        // frische Welle startet ohne Alt-Zähler:
        caps.beginWave()
        assertTrue(caps.maySendStep(WearPairingRules.STEP_ENROLLED))
    }

    @Test
    fun `caps — getrennte budgets je schritt (J4F1-parität, NIEMALS geteilt)`() {
        val caps = WearPairingRules.GuideWaveCaps()
        caps.beginWave()
        // Alle 7 Schritte sind EIGENE Budgets — eine Sendung verdrängt kein anderes:
        for (step in WearPairingRules.ALL_STEPS) {
            assertTrue("step $step sollte frei sein", caps.maySendStep(step))
            caps.markStepSent(step)
        }
        for (step in WearPairingRules.ALL_STEPS) {
            assertFalse("step $step sollte verbraucht sein", caps.maySendStep(step))
        }
        assertTrue(caps.maySendKeyPresent()) // KeyPresent hat EIGENES Budget
    }

    @Test
    fun `caps über fäden — hammer hält die l5-welt (D1-F1-verband)`() {
        // Jäger-Delta D1-F1: seit f8ac8c8 mutieren ZWEI Fäden dieselbe Caps-
        // Instanz (Relay-Loop: endWave nach session_active + notify*-Töne;
        // gms-Bein-Faden: beginWave/may/mark via onPairConfig/onMode/Begin).
        // Ohne Monitor: plain Boolean/HashSet — Sichtbarkeits-Falle und
        // Concurrent-HashSet-Verluste (doppelte Guide-Zeilen, [L5]-Bruch).
        // Der Hammer fährt beide Welten parallel; der Monitor macht die
        // Welle-Eröffnung/-Abschluss je Paar atomar sichtbar.
        val caps = WearPairingRules.GuideWaveCaps()
        val errors = java.util.Collections.synchronizedList(ArrayList<Exception>())
        val rounds = 400
        val waves = java.util.concurrent.atomic.AtomicInteger()
        val gate = java.util.concurrent.CountDownLatch(2)
        val relayer = Thread {
            gate.countDown()
            gate.await()
            repeat(rounds) {
                try {
                    caps.beginWave()
                    caps.endWave()
                    waves.incrementAndGet()
                } catch (e: Exception) {
                    errors.add(e)
                }
            }
        }
        val handset = Thread {
            gate.countDown()
            gate.await()
            repeat(rounds) {
                try {
                    if (caps.maySendStep(WearPairingRules.STEP_CONNECT_TRY)) {
                        caps.markStepSent(WearPairingRules.STEP_CONNECT_TRY)
                    }
                    if (caps.maySendKeyPresent()) caps.markKeyPresentSent()
                } catch (e: Exception) {
                    errors.add(e)
                }
            }
        }
        relayer.start()
        handset.start()
        relayer.join(20_000)
        handset.join(20_000)
        assertTrue(
            "keine exception im hammer (${errors.joinToString { it.javaClass.simpleName }})",
            errors.isEmpty(),
        )
        assertEquals("JEDE Welle wurde ehrlich eröffnet und beendet", rounds, waves.get())
        // Endstand: letzter Act war endWave — Welle zu, nichts zustellbar:
        assertFalse(caps.waveActive)
        assertFalse(caps.maySendStep(WearPairingRules.STEP_CONNECT_TRY))
        assertFalse(caps.maySendKeyPresent())
        // Frische Welle startet OHNE Alt-Buchungen (keine HashSet-Verluste):
        caps.beginWave()
        assertTrue(caps.maySendStep(WearPairingRules.STEP_CONNECT_TRY))
        assertTrue(caps.maySendKeyPresent())
    }
}
