package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.WearTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster-Hammer) — Engine-Verband:
 * der gms-Cfg-Bein-Zug ([WearPairingEngine.onPairConfig]) wird von ZWEI Fäden
 * mit DENSELBEN Konfig-Verband gehämmert. Ohne [waveLock] verlieren zwei
 * may→mark-Züge die [L5]-Idempotenz (doppelte cfg_received-/keys_generated-
 * Station in EINER Welle) und der cfg-Invalid-Merker ([lastInvalidCfgKey])
 * antwortet doppelt. Mit dem Monitor: ehrliche Endbilanz.
 *
 * Züge 2×200 bei CountDownLatch-Tor; AtomicInteger-Bilanz je Station;
 * Endstand EXAKT (2 Wellen je 3 Stationen + 1 cfg_invalid-Antwort), Reihen-
 * folge je Welle intact, frische Welle (Re-Provision) ohne Alt-Buchungen.
 */
class WearPairingEngineFadenVerbandTest {

    private class FakeTransport : WearTransport {
        /** Sendungen je Faden — synchronized (zwei Fäden schreiben im Hammer). */
        val frames = Collections.synchronizedList(ArrayList<String>())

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
        override fun deviceId(): String = "0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0"
        override fun saveIdentity(keys: WearIdentityKeys) {
            identity = keys
        }

        override fun savedIdentity(): WearIdentityKeys? = identity
    }

    private fun cfg(relayUrl: String) =
        P2WPairConfig(P2WPairConfig.TYPE, relayUrl, "QUJDREVGRw==", "agent-core", "Sirs Uhr")

    /** Step-Strand eines PairEvent-Frames (cfg_received, keys_generated, …). */
    private fun stepOf(json: String): String? =
        Regex("\"step\":\"([a-z_]+)\"").find(json)?.groupValues?.get(1)

    private fun countFrames(frames: List<String>, marker: String): Int =
        frames.count { it.contains(marker) }

    /** Ein Welle-Zug-Hammer: beide Fäden rufen onPairConfig mit derselben cfg. */
    private fun hammerSameConfig(engine: WearPairingEngine, cfg: P2WPairConfig, rounds: Int) {
        val gate = CountDownLatch(2)
        val failures = AtomicInteger(0)
        val a = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                runCatching { engine.onPairConfig(cfg) }.onFailure { failures.incrementAndGet() }
            }
        }
        val b = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                runCatching { engine.onPairConfig(cfg) }.onFailure { failures.incrementAndGet() }
            }
        }
        a.start()
        b.start()
        a.join(30_000)
        b.join(30_000)
        assertEquals("Hammer-Leg ohne Exception", 0, failures.get())
    }

    @Test
    fun `gleiche konfig über zwei fäden — je welle je station genau einmal (d1-f1-rest, w31-r4)`() {
        val transport = FakeTransport()
        val vault = FakeVault()
        // Identity VOR dem Hammer versiegelt (keine Key-Generierung im Zug).
        vault.identity = WearIdentityKeys(
            idPrivRaw = ByteArray(32) { 1 },
            idPubHex = "aa",
            spkPrivRaw = ByteArray(32) { 2 },
            spkPubHex = "bb",
        )
        val engine = WearPairingEngine(transport, vault, logSink = {})

        // Phase 1: dieselbe GÜLTIGE Konfig 2×200 überlappend — die Welle bleibt
        // danach aktiv, Wiederhol-Runden sind wellen-lokal idempotent.
        hammerSameConfig(engine, cfg("https://192.168.1.7:8443"), 200)

        var frames = transport.frames.toList()
        assertEquals("cfg_received nur EINMAL je Welle ([L5] je Guide)", 1, countFrames(frames, "cfg_received"))
        assertEquals("keys_generated nur EINMAL je Welle", 1, countFrames(frames, "keys_generated"))
        assertEquals("key_present nur EINMAL je Welle", 1, countFrames(frames, "w2p_key_present"))

        // Phase 2: dieselbe UNGÜLTIGE Konfig 2×200 überlappend — der Merker
        // ([lastInvalidCfgKey]) antwortet EXAKT EINMAL (kein cfg_invalid-Spam).
        hammerSameConfig(engine, cfg(""), 200)
        frames = transport.frames.toList()

        // Phase 3: FRISCHE Konfig (Re-Provision [L2]) — neue Welle eröffnet
        // vollständig, ohne Alt-Buchungen: 3 Sends in Vertrags-Reihenfolge.
        engine.onPairConfig(cfg("https://10.0.0.2:8443"))

        frames = transport.frames.toList()
        assertEquals("Endbilanz exakt: 2 Wellen je 3 Stationen + 1 cfg_invalid", 7, frames.size)
        assertEquals("cfg_received gesamt", 2, countFrames(frames, "cfg_received"))
        assertEquals("keys_generated gesamt", 2, countFrames(frames, "keys_generated"))
        assertEquals("w2p_key_present gesamt", 2, countFrames(frames, "w2p_key_present"))
        assertEquals("cfg_invalid gesamt (Merker-Verband)", 1, countFrames(frames, "cfg_invalid"))

        // Reihenfolge je Welle: cfg_received < keys_generated < w2p_key_present.
        val steps = frames.map { stepOf(it) ?: it.substringAfter("\"type\":\"", "").substringBefore("\"") }
        val firstWave = steps.subList(0, 3)
        assertEquals(listOf("cfg_received", "keys_generated", "w2p_key_present"), firstWave)
        assertEquals("cfg_invalid", steps[3])
        val secondWave = steps.subList(4, 7)
        assertEquals(listOf("cfg_received", "keys_generated", "w2p_key_present"), secondWave)
    }
}
