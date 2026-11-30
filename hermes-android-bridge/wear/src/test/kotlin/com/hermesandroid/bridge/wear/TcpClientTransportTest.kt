package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.TcpFrameCodec
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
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
}
