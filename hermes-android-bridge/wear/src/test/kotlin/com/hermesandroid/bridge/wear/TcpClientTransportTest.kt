package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.TcpFrameCodec
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W30 M1 (Lane W): TcpClientTransport-Framing gegen TcpFrameCodec — ECHTES
 * Echo-Server-Socket im Test (Brief Punkt 7: „TcpClient-Framing gegen
 * TcpFrameCodec (Echo-Server im Test)“): JSON-Frame (reservierte Kennung
 * „frame“, IDENTISCH zum Handy-Drill-Transport) + Datei-Frame (>64 KB,
 * chunk-split), Reassemblierung beim Empfänger, Connect-Callback,
 * Release-NO-Op-Regel ([drillOn=false] → kein Socket).
 */
class TcpClientTransportTest {

    private lateinit var server: ServerSocket

    @Before
    fun setUp() {
        server = ServerSocket(0)
        server.reuseAddress = true
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    /**
     * Echo-Server: nimmt Frames der Uhr (Assembler), antwortet auf den JSON-Tag
     * mit (1) einem JSON-Frame und (2) einer Datei >64 KB (chunk-split) — der
     * Client reassembliert beide aus dem stückle-geschriebenen Strom.
     */
    @Test
    fun `frames und dateien reisen im selben strom`() {
        val received = ArrayList<TcpFrameCodec.DecodedVoiceFrame>()
        val serverSawConnect = CountDownLatch(1)
        val serverThread = Thread {
            val socket = server.accept()
            serverSawConnect.countDown()
            val assembler = TcpFrameCodec.FrameAssembler()
            val buffer = ByteArray(16 * 1024)
            socket.getInputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    val frames = assembler.feed(buffer.copyOfRange(0, n))
                    for (frame in frames) {
                        synchronized(received) { received.add(frame) }
                        if (frame.fileId == "frame") {
                            val output = socket.getOutputStream()
                            val json = "{\"type\":\"p2w_offline\",\"reason\":\"echo\"}".toByteArray(Charsets.UTF_8)
                            output.write(TcpFrameCodec.encode("frame", json))
                            // Datei > Chunk-Grenze → mehrere Socket-Stücke:
                            val payload = ByteArray(150_000) { (it % 251).toByte() }
                            for (piece in TcpFrameCodec.chunkForSocketWrite(TcpFrameCodec.encode("s-echo", payload))) {
                                output.write(piece)
                            }
                            output.flush()
                        }
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val jsonFrames = ArrayList<String>()
        val fileFrames = ArrayList<TcpFrameCodec.DecodedVoiceFrame>()
        val connected = CountDownLatch(1)
        val frameSeen = CountDownLatch(1)
        val fileSeen = CountDownLatch(1)

        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = true)
        transport.onConnectionChanged = { up -> if (up) connected.countDown() }
        transport.onFrame = { json ->
            synchronized(jsonFrames) { jsonFrames.add(json) }
            frameSeen.countDown()
        }
        transport.onFile = { id, bytes ->
            synchronized(fileFrames) { fileFrames.add(TcpFrameCodec.DecodedVoiceFrame(id, bytes)) }
            fileSeen.countDown()
        }
        transport.start()

        assertTrue("Connect-Latch", serverSawConnect.await(2, TimeUnit.SECONDS))
        assertTrue("Client-Connect", connected.await(3, TimeUnit.SECONDS))
        assertTrue(transport.isConnected)

        // JSON-Frame senden (über die reservierte Kennung „frame“):
        transport.sendFrame(WearFrameCodec.encodeTextSend("c-1", "Echo mich"))
        assertTrue("Frame-Runde", frameSeen.await(5, TimeUnit.SECONDS))
        assertTrue("Datei-Runde", fileSeen.await(5, TimeUnit.SECONDS))

        // Server hat die JSON-Frame-Payload decodiert (reservierte Kennung):
        val onServer = synchronized(received) { received.toList() }
        assertTrue(onServer.any { it.fileId == "frame" })
        val sent = onServer.first { it.fileId == "frame" }
        val parsed = WearFrameCodec.decodeW2P(String(sent.payload, Charsets.UTF_8))
        assertTrue(parsed is W2PTextSend)

        // Client hat Antwort-Frames bekommen: JSON + Datei (Reassemblierung OK):
        val clientJson = synchronized(jsonFrames) { jsonFrames.single() }
        val offline = WearFrameCodec.decode(clientJson) as com.hermesandroid.bridge.wearcontract.P2WOfflineHint
        assertEquals("echo", offline.reason)
        val clientFile = synchronized(fileFrames) { fileFrames.single() }
        assertEquals("s-echo", clientFile.fileId)
        assertEquals(150_000, clientFile.payload.size)
        for (i in clientFile.payload.indices) {
            assertEquals((i % 251).toByte(), clientFile.payload[i])
        }

        transport.stop()
        assertFalse(transport.isConnected)
        server.close()
    }

    @Test
    fun `datei-send über socket kommt chunk-split an`() {
        val files = ArrayList<TcpFrameCodec.DecodedVoiceFrame>()
        val fileSeen = CountDownLatch(1)
        val serverThread = Thread {
            val socket = server.accept()
            val assembler = TcpFrameCodec.FrameAssembler()
            val buffer = ByteArray(7 * 1024)
            socket.getInputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    for (frame in assembler.feed(buffer.copyOfRange(0, n))) {
                        if (frame.fileId != "frame") {
                            synchronized(files) { files.add(frame) }
                            fileSeen.countDown()
                        }
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val connected = CountDownLatch(1)
        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = true)
        transport.onConnectionChanged = { up -> if (up) connected.countDown() }
        transport.onFrame = {}
        transport.onFile = { _, _ -> }
        transport.start()
        assertTrue(connected.await(3, TimeUnit.SECONDS))

        val payload = ByteArray(70_001) { (it * 31 and 0xFF).toByte() }
        val done = CountDownLatch(1)
        var sentOk = false
        transport.sendFile("c-voice-1", payload) { ok ->
            sentOk = ok
            done.countDown()
        }
        assertTrue("Upload-Latch", fileSeen.await(5, TimeUnit.SECONDS))
        assertTrue("done-Callback", done.await(1, TimeUnit.SECONDS))
        assertTrue(sentOk)

        val (id, bytes) = synchronized(files) { files.single() }
        assertEquals("c-voice-1", id)
        assertTrue(bytes.contentEquals(payload))
        transport.stop()
    }

    @Test
    fun `drill-off startet keinen socket und feuert kein callback`() {
        var connectedCalls = 0
        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = false)
        transport.onConnectionChanged = { _ -> connectedCalls++ }
        transport.onFrame = { }
        transport.onFile = { _, _ -> }
        transport.start()
        transport.sendFrame("{\"type\":\"w2p_text\",\"clientMsgId\":\"c\",\"text\":\"\"}")
        transport.sendFrame("irgendwas")
        // Release-Verband: kein Server-Accept (Port bleibt unbelauscht → kein Connect):
        assertFalse(transport.isConnected)
        assertEquals(0, connectedCalls)
        // Der Server hat NICHTS bekommen (kein Connect-Ereignis):
        server.soTimeout = 500
        val silent = try {
            server.accept().close()
            false
        } catch (expected: Exception) {
            true
        }
        assertTrue("Kein Release-Socket", silent)
        transport.stop()
    }

    // ── Lane J (Bug 2, Drill-3-Beweis): Auto-Reconnect — Verbindungsabbruch im
    // JVM-Echo-Server → Retry-Runden mit Backoff nachweisbar; die Übergangs-
    // Callbacks bleiben Übergangs-weise (true/false/true, KEINE Doppel).

    @Test
    fun `verbindungsabbruch folgt retry runde mit neustem connect`() {
        val accepts = java.util.concurrent.atomic.AtomicInteger(0)
        val round2 = CountDownLatch(1)
        val serverThread = Thread {
            // Runde 1: EST, dann brutal schließen (Session-Bruch — Drill-e-Beweis-Klasse)
            val s1 = server.accept()
            accepts.incrementAndGet()
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
            runCatching { s1.close() }
            // Runde 2: der Client kehrt nach Backoff (300 ms) zurück:
            server.soTimeout = 5_000
            val s2 = server.accept()
            accepts.incrementAndGet()
            round2.countDown()
            runCatching { s2.close() }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val upFalseUp = java.util.Collections.synchronizedList(ArrayList<Boolean>())
        val transitions = CountDownLatch(3) // true → false → true

        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = true)
        transport.onConnectionChanged = { up ->
            upFalseUp.add(up)
            transitions.countDown()
        }
        transport.onFrame = {}
        transport.onFile = { _, _ -> }
        transport.start()

        assertTrue("Zwei Übergangs-Runden (true→false→true)", transitions.await(10, TimeUnit.SECONDS))
        assertTrue("Server sah Runde 2 nach Bruch", round2.await(10, TimeUnit.SECONDS))
        assertEquals(2, accepts.get())
        // Übergangs-Kern: ERST true, DANN false, DANN true (Runde-2-Close kann
        // zusätzlich ein nachlaufendes false liefern — der Übergangs-Verband
        // bleibt Übergangs-weise, siehe unten):
        // Übergangs-Kern: ERST true, DANN false, DANN true (Runde-2-Close kann
        // zusätzlich ein nachlaufendes false liefern — der Übergangs-Verband
        // (true/false je lebender Session) deckt der Fehl-Runde-Test unten ab):
        assertEquals(listOf(true, false, true), upFalseUp.toList().take(3))
        transport.stop()
        assertFalse(transport.isConnected)
        // stop() schneidet die Warteschleife spätestens nach 50 ms — der Thread
        // endet (kein Reader-Thread-Nachlauf-Leak im Test-Prozess):
        Thread.sleep(150)
        val leftovers = Thread.getAllStackTraces().keys.any {
            it.name == "wear-tcp-drill" && it.isAlive
        }
        assertFalse("Reader-Thread nach stop() beendet", leftovers)
    }

    @Test
    fun `backoff folge 300 600 1200 2400 mit cap 5 sekunden`() {
        assertEquals(300L, TcpClientTransport.backoffMs(0))
        assertEquals(600L, TcpClientTransport.backoffMs(1))
        assertEquals(1_200L, TcpClientTransport.backoffMs(2))
        assertEquals(2_400L, TcpClientTransport.backoffMs(3))
        assertEquals(5_000L, TcpClientTransport.backoffMs(4))
        assertEquals("Deckel hält ab Stufe 4", 5_000L, TcpClientTransport.backoffMs(9))
    }

    @Test
    fun `connect fehlschlag fuhrt retry runde mit backoff und keinem false callback`() {
        // Server schließt sofort nach accept: Runde 1 EST→Bruch (false), dann
        // Runde 2 EST (true) — kein zusätzlicher false-Callback zwischen den Runden.
        val serverThread = Thread {
            server.soTimeout = 5_000
            runCatching { server.accept() }.getOrNull()?.let { s ->
                try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                }
                runCatching { s.close() }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val calls = ArrayList<Boolean>()
        val secondUp = CountDownLatch(1)
        var seen = 0
        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = true)
        transport.onConnectionChanged = { up ->
            calls.add(up)
            if (up) {
                seen++
                if (seen == 2) secondUp.countDown()
            }
        }
        transport.onFrame = {}
        transport.onFile = { _, _ -> }
        transport.start()
        assertTrue("Zweiter Connect nach Fehl-Runde", secondUp.await(15, TimeUnit.SECONDS))
        // Übergangs-Verband: JEDES false folgt auf ein true (keine Fehl-Runde-Callbacks):
        var upOpen = false
        for (call in calls) {
            if (call) {
                assertFalse("Doppel-true ohne Zwischen-false", upOpen)
                upOpen = true
            } else {
                assertTrue("false-Callback ohne lebende Session", upOpen)
                upOpen = false
            }
        }
        transport.stop()
    }

    // ── Welle 12 (Jäger3 F4): FrameAssembler-Reset je Runde ─────────────────

    /**
     * Strom-Bruch MID-FRAME (Handy-Neustart während eines Frames): der
     * Teil-Frame darf die NÄCHSTE Runde NICHT vergiften — der Assembler
     * kehrt je frischer Verbindung wieder in den Grundzustand zurück
     * (TcpFrameCodec-KDoc: nach Format-Bruch erst [reset], dann füttern —
     * die Maschine setzt ihn JE Runde selbst, sonst scheitert jede weitere
     * Runde ehrlich-still an `ID_LENGTH_INVALID`/Cap und heilt nie).
     */
    @Test
    fun `framerueckstand nach strom-bruch vergiftet die nächste runde nicht (assembler-reset)`() {
        val serverThread = Thread {
            // Runde 1: HALBER Frame — Strom stirbt mid-frame:
            val s1 = server.accept()
            val torn = TcpFrameCodec.encode(
                "frame",
                "{\"type\":\"p2w_offline\",\"reason\":\"abgerissen\"}".toByteArray(Charsets.UTF_8),
            )
            s1.getOutputStream().apply {
                write(torn.copyOfRange(0, torn.size / 2))
                flush()
            }
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
            runCatching { s1.close() }
            // Runde 2: SAUBERER Frame — ohne Reset wäre der Rest im Puffer
            // verklebt (Länge falsch) → catch → Runde false → nie Zustellung:
            server.soTimeout = 8_000
            val s2 = server.accept()
            val clean = TcpFrameCodec.encode(
                "frame",
                "{\"type\":\"p2w_offline\",\"reason\":\"frische-runde\"}".toByteArray(Charsets.UTF_8),
            )
            s2.getOutputStream().apply {
                write(clean)
                flush()
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
            }
            runCatching { s2.close() }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val jsonFrames = ArrayList<String>()
        val frameSeen = CountDownLatch(1)
        val connectedTwice = CountDownLatch(2)
        var ups = 0
        val transport = TcpClientTransport("127.0.0.1", server.localPort, drillOn = true)
        transport.onFile = { _, _ -> }
        transport.onConnectionChanged = { up ->
            if (up) {
                ups++
                connectedTwice.countDown()
            }
        }
        transport.onFrame = { json ->
            synchronized(jsonFrames) {
                jsonFrames.add(json)
                frameSeen.countDown()
            }
        }
        transport.start()

        assertTrue("zweite verbindung kam (auto-reconnect)", connectedTwice.await(15, TimeUnit.SECONDS))
        assertTrue(
            "sauberer frame der runde 2 kam durch (kein vergifteter assembler)",
            frameSeen.await(8, TimeUnit.SECONDS),
        )
        assertEquals("genau EIN frame — kein Müll-Frameschatten", 1, jsonFrames.size)
        assertTrue("frische runde war der inhalt", jsonFrames.single().contains("frische-runde"))
        transport.stop()
    }

    @Test
    fun `send läuft im send-verband - der aufrufer-faden schreibt nicht selbst (w31-r1)`() {
        val received = ArrayList<TcpFrameCodec.DecodedVoiceFrame>()
        val connected = CountDownLatch(1)
        val serverThread = Thread {
            val socket = server.accept()
            val assembler = TcpFrameCodec.FrameAssembler()
            val buffer = ByteArray(16 * 1024)
            socket.getInputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    for (frame in assembler.feed(buffer.copyOfRange(0, n))) {
                        synchronized(received) { received.add(frame) }
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        // SEAM-Verband: der sendExecutor führt den Send-Zug auf einem EIGENEN
        // Faden aus und zeichnet den Faden — der Beweis: der sendFrame-Aufrufer
        // (hier der Test-Main-Faden) hat NICHT selbst ins Socket geschrieben
        // (W31-R1: NetworkOnMainThreadException je Composer-Send vor dem Fix).
        val wroteOn = ArrayList<Thread>()
        val transport = TcpClientTransport(
            "127.0.0.1",
            server.localPort,
            drillOn = true,
            sendExecutor = Executor { block ->
                Thread {
                    synchronized(wroteOn) { wroteOn.add(Thread.currentThread()) }
                    block.run()
                }.start()
            },
        )
        transport.onFrame = {}
        transport.onFile = { _, _ -> }
        transport.onConnectionChanged = { up -> if (up) connected.countDown() }
        transport.start()
        assertTrue(connected.await(3, TimeUnit.SECONDS))

        val caller = Thread.currentThread()
        transport.sendFrame(WearFrameCodec.encodeTextSend("c-r1", "verband"))

        val saw = ArrayList<Thread>()
        var got: TcpFrameCodec.DecodedVoiceFrame? = null
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            synchronized(wroteOn) { if (wroteOn.isNotEmpty()) saw.addAll(wroteOn) }
            if (got == null) {
                got = synchronized(received) { received.firstOrNull { it.fileId == "frame" } }
            }
            if (saw.isNotEmpty() && got != null) break
            Thread.sleep(10)
        }
        assertTrue("send-zug lief im SEAM-faden", saw.isNotEmpty())
        assertTrue("aufrufer-faden schrieb nicht selbst", saw.none { it === caller })
        assertTrue("frame kam an (verband bleibt)", got != null)
        val parsed = WearFrameCodec.decodeW2P(String(got!!.payload, Charsets.UTF_8))
        assertTrue(parsed is W2PTextSend)
        transport.stop()
    }
}
