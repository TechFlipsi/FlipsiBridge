package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import com.hermesandroid.bridge.wearcontract.WearPairingRules
import com.hermesandroid.bridge.wearcontract.WearTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L: Uhren-seitige Pairing-Engine (Design §4/§5/§6) am Fake-Verband:
 * Key-Erzeugung AUF der Uhr, Vault-Spiegel [L9], [L5]-Caps je Welle,
 * [L1]-fail (kein Passwort im Spiel), Mirror-Rückwechsel §6.
 */
class WearPairingEngineTest {

    private class FakeTransport : WearTransport {
        val frames = ArrayList<String>()

        override val isConnected: Boolean = true

        override var onFrame: ((String) -> Unit)? = null
        override var onFile: ((String, ByteArray) -> Unit)? = null
        override fun start() {}
        override fun stop() {}
        override fun sendFrame(json: String) {
            frames.add(json)
        }

        override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
            done(true)
        }
    }

    private class FakeVault : WearPairingVault {
        var url: String? = null
        var codeB64: String? = null
        var identity: WearIdentityKeys? = null
        var deviceCounter = 0
        var deviceId0: String = "0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0"

        override fun savePairConfig(relayUrl: String, pairingCodeB64: String) {
            url = relayUrl
            codeB64 = pairingCodeB64
        }
        override fun savedRelayUrl(): String? = url
        override fun savedPairingCodeB64(): String? = codeB64
        override fun savedPairConfig(): Pair<String?, String?> = url to codeB64
        override fun deviceId(): String = deviceId0
        override fun saveIdentity(keys: WearIdentityKeys) { identity = keys }
        override fun savedIdentity(): WearIdentityKeys? = identity
    }

    private class FixedKeySource : WearPairingEngine.WearPairingKeySource {
        var calls = 0
        override fun generate(): WearIdentityKeys {
            calls++
            // deterministische 32-Byte-Form (Norm-Beweis im Codec-Test)
            val pub = ByteArray(32) { it.toByte() }
            val priv = ByteArray(32) { (31 - it).toByte() }
            return WearIdentityKeys(
                idPrivRaw = priv,
                idPubHex = pub.joinToString("") { "%02x".format(it.toInt() and 0xff) },
                spkPrivRaw = priv,
                spkPubHex = pub.joinToString("") { "%02x".format(it.toInt() and 0xff) },
            )
        }
    }

    private fun cfg(
        relayUrl: String = "https://192.168.1.7:8443",
        codeB64: String? = "QUJDREVGRw==",
        agentId: String = "agent-core",
        alias: String = "Sirs Uhr",
    ) = P2WPairConfig(P2WPairConfig.TYPE, relayUrl, codeB64, agentId, alias)

    private fun build(
        transport: FakeTransport = FakeTransport(),
        vault: FakeVault = FakeVault(),
        keySource: FixedKeySource = FixedKeySource(),
        logs: ArrayList<String> = ArrayList(),
    ): WearPairingEngine = WearPairingEngine(
        transport, vault,
        keySource = keySource,
        logSink = { logs.add(it) },
    )

    @Test
    fun `gültige konfig erzeugt keys auf der uhr und präsentiert pubs`() {
        val transport = FakeTransport()
        val vault = FakeVault()
        val keySource = FixedKeySource()
        val engine = build(transport, vault, keySource)
        engine.onPairConfig(cfg())

        // Vault-Spiegel [L9]: Url + Code B64 — KEIN Passwort-Feld im Verbund.
        assertEquals("https://192.168.1.7:8443", vault.url)
        assertEquals("QUJDREVGRw==", vault.codeB64)
        // Key-Erzeugung AUF der Uhr (Eine Generierungs-Ansage, versiegelt):
        assertEquals(1, keySource.calls)
        assertNotNull(vault.identity)
        // Frames: cfg_received → keys_generated → key_present
        assertEquals(3, transport.frames.size)
        assertTrue(transport.frames[0].contains("\"step\":\"cfg_received\""))
        assertTrue(transport.frames[1].contains("\"step\":\"keys_generated\""))
        assertTrue(transport.frames[2].startsWith("{\"type\":\"w2p_key_present\""))
        // NUR pubs — privates Raw-Material verlässt die Uhr nie:
        for (frame in transport.frames) {
            assertTrue(!frame.contains("priv"))
            assertTrue(!frame.contains("Priv"))
        }
    }

    @Test
    fun `kaputte konfig → genau eine cfg_invalid mit reason, welle zu`() {
        val transport = FakeTransport()
        val engine = build(transport, FakeVault())
        engine.onPairConfig(cfg(codeB64 = "!!!"))
        assertEquals(1, transport.frames.size)
        assertTrue(transport.frames[0].contains("\"step\":\"cfg_invalid\""))
        assertTrue(transport.frames[0].contains("\"detail\":\"code_not_base64\""))
        // Wiederholung der selben kaputten Konfig: kein weiterer Frame (cap).
        engine.onPairConfig(cfg(codeB64 = "!!!"))
        assertEquals(1, transport.frames.size)
    }

    @Test
    fun `konfig ohne code bricht ehrlich ab (fail, kein guess)`() {
        val transport = FakeTransport()
        val engine = build(transport, FakeVault())
        engine.onPairConfig(cfg(codeB64 = null))
        assertEquals(1, transport.frames.size)
        assertTrue(transport.frames[0].contains("\"step\":\"cfg_invalid\""))
        assertTrue(transport.frames[0].contains("\"detail\":\"code_not_base64\""))
    }

    @Test
    fun `l5 — wellen-lokal idempotent, connect_try max 1, key_present max 1`() {
        val transport = FakeTransport()
        val vault = FakeVault()
        val keySource = FixedKeySource()
        val engine = build(transport, vault, keySource)
        engine.onPairConfig(cfg())
        val baseCount = transport.frames.size
        assertEquals(3, baseCount) // cfg_received + keys_generated + key_present
        // IDENTISCHE Konfig innerhalb der Welle: KEINE Re-Sendungen ([L5]-
        // Idempotenz), Keys wiederverwendet (keine zweite Generierung):
        engine.onPairConfig(cfg())
        assertEquals(baseCount, transport.frames.size)
        assertEquals(1, keySource.calls)
        // connect-Try: EINMAL je Welle:
        val plan1 = engine.beginConnectWave()
        assertNotNull(plan1)
        val countAfterTry = transport.frames.size
        assertEquals(baseCount + 1, countAfterTry) // genau ein weiterer Frame
        val plan2 = engine.beginConnectWave()
        assertNull(plan2) // Cap: kein zweites connect_try in der Welle
        assertEquals(countAfterTry, transport.frames.size)
    }

    @Test
    fun `l2 — re-provision mit NEUEM code eröffnet neue welle, identity bleibt`() {
        val transport = FakeTransport()
        val vault = FakeVault()
        val engine = build(transport, vault)
        engine.onPairConfig(cfg())
        val firstIdentity = vault.identity
        assertEquals(3, transport.frames.size)
        // Code-Rotation ([L2] Re-Provision-Weg) = frischer Konfig-Inhalt:
        engine.onPairConfig(cfg(relayUrl = "https://10.1.2.3:8443", codeB64 = "TkVXQ09ERQ=="))
        assertEquals("https://10.1.2.3:8443", vault.url) // [L9]-Ersetzung
        assertEquals("TkVXQ09ERQ==", vault.codeB64)
        assertEquals(firstIdentity, vault.identity) // Identity bleibt versiegelt
        // 6 = je Welle cfg_received + keys_generated + key_present:
        assertEquals(6, transport.frames.size)
        assertTrue(transport.frames[4].contains("\"step\":\"keys_generated\""))
    }

    @Test
    fun `mirror-rueckwechsel endet welle und raeumt sende-budget (paragraf 6, D6)`() {
        val transport = FakeTransport()
        val engine = build(transport, FakeVault())
        engine.onPairConfig(cfg())
        var mirrorRequested = 0
        engine.onMirrorRequested = { mirrorRequested++ }
        engine.onMode(P2WMode(type = P2WMode.TYPE, mode = P2WMode.MODE_MIRROR))
        assertEquals(1, mirrorRequested)
        assertEquals(P2WMode.MODE_MIRROR, engine.mode)
        // Nach dem Rückwechsel: KEIN Frame mehr aus der alten Welle:
        val before = transport.frames.size
        engine.notifyEnrolled()
        engine.notifySessionActive()
        assertEquals(before, transport.frames.size)
        // Unbekannter Modus wird verworfen:
        engine.onMode(P2WMode(type = P2WMode.TYPE, mode = "own2"))
        assertEquals(P2WMode.MODE_MIRROR, engine.mode)
    }

    @Test
    fun `connect-denied mit x-bridge-kurzel — einmal je welle, illegaler verworfen`() {
        val transport = FakeTransport()
        val engine = build(transport, FakeVault())
        engine.onPairConfig(cfg())
        engine.notifyConnectDenied(WearPairingRules.DETAIL_PASSWORD_REQUIRED)
        val frames = transport.frames
        assertTrue(frames.last().contains("\"step\":\"connect_denied\""))
        assertTrue(frames.last().contains("\"detail\":\"password-required\""))
        assertEquals(4, frames.size) // cfg_received, keys_generated, key_present, connect_denied
        // [L5]: Wiederholung desselben Fehltons in der Welle gesperrt (kein Spam):
        engine.notifyConnectDenied(WearPairingRules.DETAIL_PASSWORD_REQUIRED)
        assertEquals(4, frames.size)
        // Illegales Detail (kein Code-Material im Frame):
        engine.onPairConfig(cfg()) // frische Welle (neuer Konfig-Inhalt — Code bleibt, Welle ist zu)
        val base = transport.frames.size
        engine.notifyConnectDenied("text=GEHEIM")
        assertEquals(base, transport.frames.size)
    }

    @Test
    fun `w30-w12-töne device-revoked und bad-token reisen ehrlich (D2-F1-leg)`() {
        // OHNE die W14-Allowlist-Erweiterung wären beide Töne hier am
        // isValidDetail-Tor gestorben (connect_denied-Nachricht fehlte, Handy-
        // Guide blieb in CONNECTING). Quelle der Welt: tools/android_relay.py
        // H-1-Tombstone-Tor (403 device-revoked) + bad-token (tot Code).
        for (tone in listOf(
            WearPairingRules.DETAIL_DEVICE_REVOKED,
            WearPairingRules.DETAIL_BAD_TOKEN,
        )) {
            val transport = FakeTransport()
            val engine = build(transport, FakeVault())
            engine.onPairConfig(cfg())
            val welleStart = transport.frames.size
            engine.notifyConnectDenied(tone)
            assertEquals(welleStart + 1, transport.frames.size)
            assertTrue(transport.frames.last().contains("\"step\":\"connect_denied\""))
            assertTrue(transport.frames.last().contains("\"detail\":\"$tone\""))
            // [L5]: je Welle einmal — die Wiederholung bleibt gesperrt:
            engine.notifyConnectDenied(tone)
            assertEquals(welleStart + 1, transport.frames.size)
        }
    }

    @Test
    fun `l7 — start-connect erst mit vollem stand, events über welle`() {
        val transport = FakeTransport()
        val vault = FakeVault()
        val engine = build(transport, vault)
        // Ohne cfg-Welle: kein Connect-Plan, kein Frame:
        assertNull(engine.beginConnectWave())
        assertEquals(0, transport.frames.size)
        engine.onPairConfig(cfg())
        val plan = engine.beginConnectWave()
        assertNotNull(plan)
        assertEquals("QUJDREVGRw==", plan!!.pairingCodeB64)
        assertEquals(vault.deviceId0, plan.deviceId)
        assertNotNull(plan.idPubHex)
        assertEquals(64, plan.idPubHex.length) // 32-Byte-X25519-Hex
        assertEquals(64, plan.spkPubHex.length)
        // enrolled + session_active: jeweils einmal, Reihenfolge je Welle:
        engine.notifyEnrolled()
        engine.notifySessionActive()
        assertTrue(transport.frames.last().contains("\"step\":\"session_active\""))
        // Session-Active-Ergebnis true EINMAL — Wiederholung gesperrt ([L7]-Gate):
        assertEquals(false, engine.notifySessionActive())
    }

    @Test
    fun `logs tragen nie material — nur kurzel und laengen (L4-Redaktion)`() {
        val logs = ArrayList<String>()
        val engine = build(transport = FakeTransport(), vault = FakeVault(), logs = logs)
        engine.onPairConfig(cfg(relayUrl = "https://192.168.1.7:8443", codeB64 = "QUJDREVGRw=="))
        for (line in logs) {
            // Kein Konfig-/Hex-/Code-Inhalt in der Zeile:
            assertTrue(!line.contains("QUJDREVGRw=="))
            assertTrue(!line.contains("192.168.1.7"))
            assertTrue(!line.contains("aabbcc"))
        }
    }

    // ── Welle 12 (Jäger2 NIEDRIG→MITTEL): Welle endet nach dem ERFOLG ───────

    @Test
    fun `welle endet nach session_active — re-provision unveränderter konfig eröffnet frisch`() {
        val transport = FakeTransport()
        val engine = build(transport, FakeVault())
        // Welle 1: cfg_received → keys_generated → key_present:
        engine.onPairConfig(cfg())
        assertEquals(3, transport.frames.size)
        assertTrue(transport.frames[0].contains("\"step\":\"cfg_received\""))
        // session_active sendet UND ENDET die Welle (Verband vollzogen):
        assertTrue(engine.notifySessionActive())
        assertEquals(4, transport.frames.size)
        assertTrue(transport.frames[3].contains("\"step\":\"session_active\""))
        // Wiederholung außerhalb der Welle: kein Frame ([L5]-Verband bleibt):
        assertFalse(engine.notifySessionActive())
        assertEquals(4, transport.frames.size)
        // RE-PROVISION mit UNVERÄANDERTER Konfig → NEUE Welle, voller Ton
        // (vor dem Fix: alreadyAnnounced-Tor → still, Handy-Guide ohne Zeile):
        engine.onPairConfig(cfg())
        assertEquals("cfg_received + keys_generated + key_present (frisch)", 7, transport.frames.size)
        assertTrue(transport.frames[4].contains("\"step\":\"cfg_received\""))
        assertTrue(transport.frames[6].startsWith("{\"type\":\"w2p_key_present\""))
        // … und die neue Welle verträgt wieder connect/notify:
        assertTrue(engine.beginConnectWave() != null)
        assertTrue(engine.notifySessionActive())
        assertEquals(9, transport.frames.size)
    }
}
