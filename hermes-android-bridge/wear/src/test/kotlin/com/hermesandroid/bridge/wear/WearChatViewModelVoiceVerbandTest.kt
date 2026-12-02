package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.WearTransport
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections
import java.util.concurrent.BrokenBarrierException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger

/**
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster-Hammer) — VM-Voice-Verband:
 * der Bein-Faden liefert Voice-Bytes ([WearChatViewModel]-handleFileBytes via
 * transport.onFile), der Main-Faden fordert sie ([requestPlayback]). OHNE den
 * bytesLock-Check-und-Set-Verband und die CAS-Züge (_voiceWaiting/_voiceReady
 * RMW) interliert der Bytes-Eingang das Play-Intention-Fenster: Bytes kamen
 * EXAKT zwischen Cache-Miss und Pendier-Set → KEIN Auto-Play (verlorene
 * Auslieferung) oder ein Concurrent-Set-Flop ging verloren.
 *
 * Hammer: 2 Fäden × 200 Runden, Barrier-Tor JE Runde (die beiden Züge des
 * Runden-i rätern um den Verband), AtomicInteger-Bilanz: JE id wird EXAKT
 * EINMAL ausgeliefert (gleich in welcher Reihenfolge: Auto-Play im Bein-Zug
 * oder Cache-Treffer im Request-Zug), waiting leer, ready = alle ids.
 */
class WearChatViewModelVoiceVerbandTest {

    /** Vertragsfaithful Fake (Muster WearChatViewModelTest.FakeTransport). */
    private open class FakeTransport : WearTransport, WearConnectionAware {
        var startedCount = 0
            private set
        override var isConnected: Boolean = false
        override var onFrame: ((String) -> Unit)? = null
        override var onFile: ((String, ByteArray) -> Unit)? = null
        override var onConnectionChanged: ((Boolean) -> Unit)? = null
        val sentFrames = mutableListOf<String>()
        override fun start() {
            startedCount++
        }

        override fun stop() {}
        override fun sendFrame(json: String) {
            sentFrames.add(json)
        }

        override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
            done(true)
        }

        fun emitFrame(json: String) {
            onFrame?.invoke(json)
        }

        fun emitFile(fileId: String, bytes: ByteArray) {
            onFile?.invoke(fileId, bytes)
        }
    }

    @Test
    fun `bein-liefert bytes und main fordert — je id genau eine auslieferung (w31-r4)`() {
        val fake = FakeTransport()
        val vm = WearChatViewModel(transport = fake, clock = { 1_000L })
        vm.start()

        val rounds = 200
        val delivered = Collections.synchronizedList(ArrayList<String>())
        val playCount = AtomicInteger(0)
        vm.onPlayBytes = { id, _ ->
            delivered.add(id)
            playCount.incrementAndGet()
        }

        val barrier = CyclicBarrier(2)
        val failures = AtomicInteger(0)
        val bein = Thread {
            try {
                for (i in 0 until rounds) {
                    barrier.await()
                    fake.emitFile("s-$i", bytes(i))
                }
            } catch (_: Exception) {
                failures.incrementAndGet()
            }
        }
        val main = Thread {
            try {
                for (i in 0 until rounds) {
                    barrier.await()
                    vm.requestPlayback("s-$i")
                }
            } catch (e: Exception) {
                failures.incrementAndGet()
            }
        }
        bein.start()
        main.start()
        bein.join(30_000)
        main.join(30_000)
        assertEquals("Hammer-Fäden ohne Bruch", 0, failures.get().toLong())

        // AtomicInteger-Bilanz: JE id EXAKT EINMAL ausgeliefert — die Runde
        // darf das Fenster nicht verlieren (Bein-Zug gewinnt Auto-Play ODER
        // Main-Zug gewinnt Cache-Treffer; Mischformen sind unter dem Verband
        // ohne Verlust). Die REIHENFOLGE der Auslieferung ist faden-übergreifend
        // bewusst NICHT behauptet (Bein-/Main-Racing) — die MENGE ist die Bilanz.
        assertEquals("je id genau eine Auslieferung (200)", rounds, playCount.get())
        assertEquals("alle 200 ids je einmal (Menge exakt)",
            (0 until rounds).map { "s-$it" }.toSet(), delivered.toSet())

        // Zustands-Bilanz: waiting geleert je Auslieferung; ready = die NEUESTEN
        // 8 ids (VOICE_BYTES_CAP-RAM-Welt der VM ist VERBAND, nicht Fehler — die
        // Ältesten fliegen ehrlich raus und werden aus ready genommen).
        assertEquals("waiting leer nach dem Hammer", 0, vm.voiceWaiting.value.size.toLong())
        assertEquals("ready = die neuesten 8 ids (RAM-Cap 8, Älteste geprüft raus)",
            ((rounds - 8) until rounds).map { "s-$it" }.toSet(), vm.voiceReady.value)
    }

    private fun bytes(seed: Int): ByteArray = ByteArray(4) { (seed + it).toByte() }
}
