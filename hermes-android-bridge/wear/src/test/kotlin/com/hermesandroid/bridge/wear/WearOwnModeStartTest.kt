package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.client.WearRelayConnectOutcome
import com.hermesandroid.bridge.client.WearRelayConnectRequest
import com.hermesandroid.bridge.client.WearRelayWire
import com.hermesandroid.bridge.wearcontract.WearTransport
import com.google.gson.JsonObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 Welle 12 (Fix H-2): Erstprovision-Verband über die GANZE Uhr-Kette —
 * VM-Frame-Empfang → Pairing-Engine ([WearPairingEngine]) → Brücke
 * ([WearOwnChatBridge]) → Relay-Leg. Beide Draht-Reihenfolgen müssen das
 * Bein öffnen:
 * - MODE_OWN VOR p2w_pair_cfg (link-getaktet, Jäger2/Jäger4-Befund): die Uhr
 *   WARTET am leeren Vault und zieht beim cfg-Empfang nach.
 * - p2w_pair_cfg VOR MODE_OWN (Phone-Ordnung nach dem H-2-Handy-Fix): der
 *   Start startet unmittelbar beim Modus-Wort.
 *
 * Beweis je Fall: KEIN connect_try vor belastbarer Konfig, danach GENAU
 * EINE connect_try-Welle + Leg-Start (onPhase-Callback der Brücke).
 */
class WearOwnModeStartTest {

    // ── Fakes (Muster: WearPairingEngineTest / WearOwnChatBridgeTest) ───────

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
        override fun savePairConfig(relayUrl: String, pairingCodeB64: String) {
            url = relayUrl
            codeB64 = pairingCodeB64
        }
        override fun savedRelayUrl(): String? = url
        override fun savedPairingCodeB64(): String? = codeB64
        override fun savedPairConfig(): Pair<String?, String?> = url to codeB64
        override fun deviceId(): String = "watch-h2-test"
        override fun saveIdentity(keys: WearIdentityKeys) { identity = keys }
        override fun savedIdentity(): WearIdentityKeys? = identity
    }

    private class FixedKeySource : WearPairingEngine.WearPairingKeySource {
        override fun generate(): WearIdentityKeys {
            val pub = ByteArray(32) { it.toByte() }
            val priv = ByteArray(32) { (31 - it).toByte() }
            return WearIdentityKeys(
                idPrivRaw = priv,
                idPubHex = pub.joinToString("") { "%02x".format(it) },
                spkPrivRaw = priv,
                spkPubHex = pub.joinToString("") { "%02x".format(it) },
            )
        }
    }

    /** Leg-Draht: Runde bricht ehrlich (Unreachable) — nur Phase-Beobachtung. */
    private class PhaseWire : WearRelayWire {
        override fun connect(request: WearRelayConnectRequest): WearRelayConnectOutcome =
            WearRelayConnectOutcome.Unreachable("test — runde bricht")

        override fun receiveFrame(sliceMs: Long): String? = null
        override fun sendFrame(json: String): Boolean = false
        override fun postJson(path: String, body: String): Int = 0
        override fun getJson(path: String): JsonObject? = null
        override fun isClosed(): Boolean = false
        override fun close() {}
    }

    // ── Kette bauen + Frame-Einspeisung ─────────────────────────────────────

    private val transport = FakeTransport()
    private val vault = FakeVault()
    private var vm: WearChatViewModel? = null

    /** p2w_pair_cfg-Roh-JSON (Vertrags-Feldbild, Handy→Uhr). */
    private fun cfgJson(): String =
        "{\"type\":\"p2w_pair_cfg\",\"relayUrl\":\"http://10.0.2.2:8791\"," +
            "\"pairingCodeB64\":\"QUJDREVGRw==\",\"agentId\":\"alpha\",\"alias\":\"Sirs Uhr\"}"

    /** p2w_mode-Roh-JSON. */
    private fun modeOwnJson(): String = "{\"type\":\"p2w_mode\",\"mode\":\"own\"}"

    private fun modeMirrorJson(): String = "{\"type\":\"p2w_mode\",\"mode\":\"mirror\"}"

    private fun buildVm(): WearChatViewModel =
        WearChatViewModel(
            transport = transport,
            pairingVault = vault,
            pairingKeySource = FixedKeySource(),
            relayWireFactory = { PhaseWire() },
        )

    private fun awaitTrue(deadlineMs: Long = 5000, probe: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < until) {
            if (probe()) return true
            Thread.sleep(25)
        }
        return false
    }

    private fun connectTryCount(): Int = transport.frames.count {
        it.contains("\"type\":\"w2p_pair_event\"") && it.contains("\"step\":\"connect_try\"")
    }

    private fun keyPresentCount(): Int = transport.frames.count {
        it.startsWith("{\"type\":\"w2p_key_present\"")
    }

    @After
    fun tearDown() {
        // §6-Rückwechsel räumt Bein + Verlauf (kein Rest-Faden im Test-Lauf).
        vm?.handleFrame(modeMirrorJson())
    }

    @Test
    fun `h2 mode zuerst ohne konfig wartet — cfg startet nach (erstdraht-ordnung)`() {
        val vm0 = buildVm()
        vm = vm0
        // 1. Modus-Wort VOR der Konfig (Historische Erst-Prov-Ordnung):
        vm0.handleFrame(modeOwnJson())
        // WARTESCHIENE: kein Bein, keine connect_try-Welle (Vault noch leer).
        assertEquals(0, connectTryCount())
        assertFalse(vm0.ownStatus.value != null)
        // 2. Konfig kommt: Engine füllt Vault, dann brückt der Nachzieh:
        vm0.handleFrame(cfgJson())
        // cfg_received + keys_generated + key_present + connect_try (je Welle 1):
        assertTrue(keyPresentCount() >= 1)
        assertEquals(1, connectTryCount())
        assertNotNull("Vault gefüllt vor dem Start", vault.url)
        // 3. Leg läuft (Phase-Callback der Brücke → ownStatus CONNECTING):
        assertTrue(
            "own-bein phase kam nicht",
            awaitTrue { vm0.ownStatus.value != null },
        )
    }

    @Test
    fun `h2 cfg zuerst — modus startet unmittelbar (phone-ordnung nach fix)`() {
        val vm0 = buildVm()
        vm = vm0
        // 1. Konfig zuerst (Phone-Ordnung nach dem H-2-Handy-Fix): Engine
        //    füllt Vault — noch KEIN connect_try (kein mode/kein start).
        vm0.handleFrame(cfgJson())
        assertTrue(keyPresentCount() >= 1)
        assertEquals("kein connect_try ohne mode-own", 0, connectTryCount())
        assertFalse(vm0.ownStatus.value != null)
        // 2. Modus-Wort: startOwnModeWhenReady startet mit belastbarem Plan:
        vm0.handleFrame(modeOwnJson())
        assertEquals("genau eine connect_try-Welle", 1, connectTryCount())
        assertTrue(
            "own-bein phase kam nicht",
            awaitTrue { vm0.ownStatus.value != null },
        )
        // 3. Wiederholtes Mode-own bleibt leer-leg-sicher (kein Doppelt-Start):
        vm0.handleFrame(modeOwnJson())
        assertEquals(1, connectTryCount())
    }

    @Test
    fun `h2 mirror während des wartens räumt (kein spät-start)`() {
        val vm0 = buildVm()
        vm = vm0
        vm0.handleFrame(modeOwnJson()) // WARTEN (ohne cfg)
        vm0.handleFrame(modeMirrorJson()) // §6-Rückwechsel
        // cfg KOMMT SPÄTER (trotte): keine Welle mehr, kein Bein.
        vm0.handleFrame(cfgJson())
        assertEquals(
            "nach §6 kein eigen-bein mehr",
            0,
            connectTryCount(),
        )
        assertTrue("warteschiene leer → kein phase", !awaitTrue(300) { vm0.ownStatus.value != null })
    }

    // ── W30-W14: stop-Räumung + Warteschiene-Faden-Verband ──────────────────

    /**
     * D1-F4-Testband: Zählt, ob der Eigen-Bein-Draht gestorben (close) ist —
     * vm.stop() muss das Zombie-Bein mitreißen (W12-Bindung leitete sonst
     * weiterlaufende Bein-Callbacks ins verwaiste VM).
     */
    private class StopProbeWire : WearRelayWire {
        var closes = 0
        override fun connect(request: WearRelayConnectRequest): WearRelayConnectOutcome =
            WearRelayConnectOutcome.Unreachable("probe — runde bricht")
        override fun receiveFrame(sliceMs: Long): String? = null
        override fun sendFrame(json: String): Boolean = false
        override fun postJson(path: String, body: String): Int = 0
        override fun getJson(path: String): JsonObject? = null
        override fun isClosed(): Boolean = false
        override fun close() { closes++ }
    }

    @Test
    fun `vm stop räumt bein und ui — kein geistes-bein, mirror-return nach stop (D1-F4)`() {
        val probe = StopProbeWire()
        val vm0 = WearChatViewModel(
            transport = transport,
            pairingVault = vault,
            pairingKeySource = FixedKeySource(),
            relayWireFactory = { probe },
        )
        vm = vm0
        vm0.handleFrame(cfgJson())
        vm0.handleFrame(modeOwnJson())
        assertTrue("eigen-bein läuft", awaitTrue { vm0.ownStatus.value != null })
        // Destroy-Weg der Activity (MainActivity.onDestroy → vm.stop()):
        vm0.stop()
        assertTrue(
            "bein-draht gestorben (kein geistes-bein)",
            awaitTrue(3000) { probe.closes >= 1 },
        )
        // Kein Geister-Callback mehr: sendText fällt zurück in die MIRROR-Welt
        // (w2p_textsend via Transport) — NICHT mehr ins Zombie-Bein (keine
        // queued/failed-Bubble am toten Screen, keine Vibration-Kette):
        vm0.sendText("nach stop")
        assertTrue(
            "mirror-return nach stop (textsend statt bein-refused)",
            transport.frames.any { it.contains("w2p_text") },
        )
        assertEquals("keine bein-bubble vom zombie", 0, vm0.msgs.value.size)
        // Doppel-stop bleibt still (idempotent):
        vm0.stop()
    }

    // ── Welle 12 (Jäger4 F11): ReadUp-Eigen-Modus-Guard ─────────────────────

    /** p2w_chat_delta mit EINER eingehenden Agent-Bubble (Spiegel-Schiene). */
    private fun deltaJson(): String = "{\"type\":\"p2w_chat_delta\"," +
        "\"agent\":{\"working\":false,\"label\":null}," +
        "\"add\":[{\"serverMsgId\":\"m-delta-1\",\"fromUser\":false,\"ts\":42," +
        "\"text\":\"agent sagt hallo\",\"state\":\"\",\"voice\":null}]," +
        "\"upd\":[]}"

    @Test
    fun `spiegel-modus agent-antwort löst den readup zum handy aus (kontrolle)`() {
        val vm0 = buildVm()
        vm = vm0
        vm0.handleFrame(deltaJson())
        assertTrue(
            "spiegel-welt meldet gelesen zum handy",
            awaitTrue { transport.frames.any { it.contains("w2p_read_up") } },
        )
    }

    @Test
    fun `eigen-modus agent-antwort löst KEINEN spiegel-readup aus (S6-Verband)`() {
        val vm0 = buildVm()
        vm = vm0
        vm0.handleFrame(cfgJson())
        vm0.handleFrame(modeOwnJson())
        assertTrue("eigen-bein läuft", awaitTrue { vm0.ownStatus.value != null })
        vm0.handleFrame(deltaJson()) // Spiegel-Delta im Eigen-Modus
        // Vibration bleibt (Uhr-lokal) — aber der Draht trägt KEIN w2p_read_up:
        assertTrue(
            "kein spiegel-read-up-frame im eigen-modus",
            awaitTrue(500) { transport.frames.none { it.contains("w2p_read_up") } },
        )
    }
}
