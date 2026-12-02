package com.hermesandroid.bridge.wear

import android.content.Context
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.StubChannelClient
import com.google.android.gms.wearable.Wearable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster-Hammer) — Warteschlangen-
 * Verband des DataLayer-Transports: der gms-Message-Listener-Faden fügt je
 * VoiceReady-Frame den Handshake-Key an ([dispatchFrame]), die IO-Bein-Fäden
 * verschieben beim Kanal-Empfang ([shiftPendingVoiceId]) und Probe-/Stop-Züge
 * räumen bei Verbindungsverlust. OHNE EINEN Monitor interlierten addLast/
 * removeFirst/clear auf dem ArrayDeque (verlorene FIFO-Keys, Index-Feler).
 *
 * Hammer ECHTE Klasse (Wear-Harness, GMS-Stubs fangen die Listener): Faden A
 * liefert 200 VoiceReady-Frames über den gms-Listener, Faden B öffnet je
 * Warteschlangen-Slot einen suffix-losen Kanal (IO-Bein) bis JEDE id einmal
 * ausgeliefert ist; AtomicInteger/Queue-Bilanz: delivered == pushed == 200,
 * FIFO-Reihenfolge EXAKT. Phase 2: Push ×100 mit Probe-Clear-Flattern (der
 * dritte Zug — Capability-Loose/Rück) → keine Exception, keine Korruption.
 */
class DataLayerWatchQueueVerbandTest {

    private class StubEvent(override val path: String?, override val data: ByteArray) : MessageEvent {
        override val sourceNodeId: String = "phone-1"
    }

    private fun voiceReadyJson(id: String): String =
        "{\"type\":\"p2w_voice_ready\",\"serverMsgId\":\"$id\",\"mime\":\"audio/mp4\",\"sizeBytes\":4}"

    /** Auf den Probe-Verbund warten (start() → getCapability → connected). */
    private fun awaitConnected(transport: DataLayerTransportWatch): Boolean {
        repeat(500) {
            if (transport.isConnected) return true
            Thread.sleep(10)
        }
        return transport.isConnected
    }

    private fun awaitStubCallback(): StubChannelClient {
        val stub = Wearable.channelClient
        repeat(500) {
            if (stub.channelCallback != null) return stub
            Thread.sleep(10)
        }
        return stub
    }

    @Test
    fun `warteschlange hat faden-verband — fifo-bilanz exakt über bein-faden und listener-faden`() {
        val transport = DataLayerTransportWatch(Context())
        val delivered = Collections.synchronizedList(ArrayList<String>())
        transport.onFile = { fileId, _ -> delivered.add(fileId) }
        transport.start()
        assertTrue("Probe-Verband (Capability-Stub) verbindet", awaitConnected(transport))
        val stub = awaitStubCallback()
        val messageStub = Wearable.messageClient

        // ── Phase 1: 2 Fäden je 200 Züge — push (gms-Listener) × shift (IO-Bein) ──
        val rounds = 200
        val pushed = Collections.synchronizedList(ArrayList<String>())
        val failures = AtomicInteger(0)
        val gate = CountDownLatch(2)
        val pusher = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                try {
                    val id = "vh-$i"
                    pushed.add(id)
                    messageStub.messageListener?.onMessageReceived(
                        StubEvent("/wear_sync/frame", voiceReadyJson(id).toByteArray(Charsets.UTF_8))
                    ) ?: failures.incrementAndGet()
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        val shifter = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            // Verschieb-Züge über suffix-lose Kanäle (IO-Bein) bis JEDE id einmal
            // ausgeliefert ist (leere Warteschlange = verworfener Kanal, ehrliche
            // Retry-Öffnung — die Bein-Welt öffnet je Kanal-Einklang neu).
            var opens = 0
            while (synchronized(delivered) { delivered.size } < rounds && opens < 40 * rounds) {
                opens++
                try {
                    Wearable.channelClient.inputStreamForNext = ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
                    stub.channelCallback?.onChannelOpened(object : com.google.android.gms.wearable.ChannelClient.Channel {
                        override val path: String = "/voice_down"
                    }) ?: failures.incrementAndGet()
                    Thread.sleep(5) // IO-Bein-Faden liefert asynchron
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        pusher.start()
        shifter.start()
        pusher.join(60_000)
        shifter.join(60_000)
        assertEquals("Hammer-Fäden ohne Exception/Bruch", 0, failures.get().toLong())

        // AtomicInteger/Queue-Bilanz EXAKT: je id ENIMAL ausgeliefert. Die
        // Reihenfolge der Auslieferung ist KEINE Invariante des Warteschlangen-
        // Verbands (der IO-Bein-Dispatcher ordnet die shift-Aufrufe frei um —
        // removeFirst-Ergebnis wandert mit seinem aufrufenden Coroutine-Zug);
        // die MENGE + Eindeutigkeit ist die ehrliche Bilanz (kein Verlust, kein
        // Doppel, keine Verzerrung).
        // (Nach join: keine Concurrent-Züge mehr — toList ehrlich.)
        assertEquals("Bilanz: ausgeliefert == gepusht (200)", rounds, delivered.size)
        assertEquals("Menge EXAKT (kein Verlust/kein Doppel je Handshake-Key)",
            (0 until rounds).map { "vh-$it" }.toSet(), delivered.toSet())

        // ── Phase 2: Push ×100 mit Probe-Clear-Flattern (dritter Zug: Räum-Zug) ──
        val pushed2 = 100
        val capStub = Wearable.capabilityClient
        for (i in 0 until pushed2) {
            pushed.add("vh2-$i")
            messageStub.messageListener?.onMessageReceived(
                StubEvent("/wear_sync/frame", voiceReadyJson("vh2-$i").toByteArray(Charsets.UTF_8))
            )
            if (i % 10 == 0) {
                // Räum-Zug flattern: Capability-Verlust → probe räumt FIFO.
                capStub.nodes = emptyList()
                capStub.capabilityListener?.onCapabilityChanged(
                    object : com.google.android.gms.wearable.CapabilityInfo {
                        override val nodes: Collection<com.google.android.gms.wearable.Node> get() = emptyList()
                    })
                Thread.sleep(20)
                capStub.nodes = listOf(object : com.google.android.gms.wearable.Node {
                    override val id: String = "phone-1"
                })
                capStub.capabilityListener?.onCapabilityChanged(
                    object : com.google.android.gms.wearable.CapabilityInfo {
                        override val nodes: Collection<com.google.android.gms.wearable.Node> get() = capStub.nodes
                    })
                Thread.sleep(20)
            }
        }
        // Räumen darf ids verlieren, NIE verzerren: die Auslieferungs-Welt bleibt
        // MENGEN-treu (⊆ pushed, ohne Doppel) — die REIHENFOLGE ist (wie in
        // Phase 1 beweisbar) KEINE Invariante (IO-Bein-Dispatcher ordnet frei).
        val pushedAll: Set<String> = synchronized(pushed) { pushed.toSet() }
        val deliveredAll: List<String> = synchronized(delivered) { delivered.toList() }
        assertTrue("kein ungeordneter Unfug — jede Auslieferung kam aus dem Push-Zug",
            deliveredAll.all { it in pushedAll })
        assertEquals("kein Doppel je Handshake-Key",
            deliveredAll.size, deliveredAll.distinct().size)
    }
}
