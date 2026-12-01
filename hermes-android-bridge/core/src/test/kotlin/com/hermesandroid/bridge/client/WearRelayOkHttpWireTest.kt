package com.hermesandroid.bridge.client

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W30 M2-L2 (S4): der ECHTE OkHttp-Wire gegen einen Lokalen JDK-HttpServer:
 * - HTTP-Beine (Bearer-Header, JSON-Body, /key_get 404 fail-closed),
 * - WS-Handshake-Abstoß am Tor-Ton (403 + X-Bridge-Error → Denied),
 * - ehrlich Unreachable bei Totholz-Port.
 * (OkHttp-JDK hat keinen WS-Server im Testband — die 101-Schiene bleibt
 * PC-Drill-Beweis; die 4xx-Übersetzung ist hier echt bewiesen.)
 */
class WearRelayOkHttpWireTest {

    private lateinit var server: HttpServer
    private var port = 0
    private lateinit var wire: WearRelayOkHttpWire

    /** Server-Sicht: zuletzt gesehene Header/Body (Fasern-gesichert verband). */
    private val seenBearer = java.util.concurrent.atomic.AtomicReference<String?>()
    private val seenDevice = java.util.concurrent.atomic.AtomicReference<String?>()
    private val seenBody = java.util.concurrent.atomic.AtomicReference<String?>()
    private val latchPost = CountDownLatch(1)

    private var wsRejectEnabled = false
    private var keyGetStatus = 200

    private val keyBody = """{"agent_id":"alpha","ik_pub":"${"aa".repeat(32)}","spk_pub":"${"bb".repeat(32)}"}"""
    private val pubBody = """{"ik_pub":"${"cc".repeat(32)}","spk_pub":"${"dd".repeat(32)}","device_id":"w-1"}"""

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress(0), 0)
        port = server.address.port
        server.createContext("/") { exchange ->
            seenBearer.set(exchange.requestHeaders.getFirst("Authorization"))
            seenDevice.set(exchange.requestHeaders.getFirst("X-Device-Id"))
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            if (!body.isNullOrEmpty()) seenBody.set(body)
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (exchange.requestURI.path == "/ws" && wsRejectEnabled) {
                exchange.responseHeaders.add("X-Bridge-Error", "code-in-use")
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
                return@createContext
            }
            val bytes = when (exchange.requestURI.path) {
                "/key_get" ->
                    if (keyGetStatus == 200) keyBody.toByteArray(Charsets.UTF_8) else ByteArray(0)
                else -> """{"ok":true}""".toByteArray(Charsets.UTF_8)
            }
            exchange.sendResponseHeaders(
                if (exchange.requestURI.path == "/key_get") keyGetStatus else 200,
                bytes.size.toLong(),
            )
            exchange.responseBody.use { it.write(bytes) }
            latchPost.countDown()
        }
        server.executor = null // direkte Executor-Threads
        server.start()
        wire = WearRelayOkHttpWire().apply {
            primeForTest("http://127.0.0.1:$port", "W30M2L2WATCH")
        }
    }

    @After
    fun tearDown() {
        runCatching { server.stop(0) }
    }

    @Test
    fun `post trägt bearer und json-body (key_publish-form)`() {
        val code = wire.postJson("/key_publish", pubBody)
        assertEquals(200, code)
        assertTrueLatch(latchPost)
        assertEquals("Bearer W30M2L2WATCH", seenBearer.get())
        assertEquals(pubBody, seenBody.get())
    }

    @Test
    fun `get liest die key-get-antwort (200 welt)`() {
        val json = wire.getJson("/key_get?agent_id=alpha")
        assertEquals("alpha", json?.get("agent_id")?.asString)
        assertEquals("aa".repeat(32), json?.get("ik_pub")?.asString)
        assertEquals("Bearer W30M2L2WATCH", seenBearer.get())
    }

    @Test
    fun `get 404 ist null (fail-closed in die prekey-welt)`() {
        keyGetStatus = 404
        val json = wire.getJson("/key_get?agent_id=alpha")
        assertNull(json)
    }

    @Test
    fun `ws-handshake-abstoß übersetzt auf denied mit bridge-error-kurzel`() {
        wsRejectEnabled = true
        val outcome = wire.connect(
            WearRelayConnectRequest("ws://127.0.0.1:$port/ws", "watch-w1", "W30M2L2WATCH"),
        )
        val denied = outcome as WearRelayConnectOutcome.Denied
        assertEquals(403, denied.httpStatus)
        assertEquals("code-in-use", denied.bridgeError)
        // Und der Bearer war trotzdem ehrlich am Draht (Tor-Verband):
        assertEquals("Bearer W30M2L2WATCH", seenBearer.get())
        assertEquals("watch-w1", seenDevice.get())
    }

    @Test
    fun `totholz-port bleibt ehrlich unreachable (kein tor-ton)`() {
        val closedPort = findClosedPort()
        val outcome = wire.connect(
            WearRelayConnectRequest("ws://127.0.0.1:$closedPort/ws", "watch-w1", "W30M2L2WATCH"),
        )
        assertTrue("unreachable", outcome is WearRelayConnectOutcome.Unreachable)
    }

    // ── Welle 12 (Jäger3 F3): Zombie-Socket-Schutz + Draht-Öffnungs-Takt ────

    /**
     * Handshake-Fenster ohne Antwort → die Maschine bekommt ehrlich
     * „handshake-fenster abgelaufen“ und der ZOMBIE-Socket stirbt: nach
     * dem Fenster-Rückgabewert endet der Server-Strom (EOF), weil die Wire
     * [WebSocket.cancel] aufruft — der verwaiste Socket faltet KEINE Frames
     * mehr in die NÄCHSTE Runde. Dazu steht der Draht auf `closed` (die
     * Empfangs-Scheiben kehren ehrlich früh zurück).
     */
    @Test
    fun `handshake-fenster ohne antwort bricht ab und räumt den socket (zombie-schutz)`() {
        val fake = java.net.ServerSocket(0)
        val eofSeen = java.util.concurrent.atomic.AtomicBoolean(false)
        val acceptThread = Thread {
            runCatching {
                val client = fake.accept()
                val input = client.getInputStream()
                val buf = ByteArray(8192)
                // Upgrade-Request lesen — dann bewusst NIEMALS antworten:
                while (input.read(buf) > 0) { /* request-block konsumieren */ }
                // Nach dem Abbruch stirbt der Strom (read → -1) — der EOF-Beweis:
                eofSeen.set(true)
                runCatching { client.close() }
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()
        try {
            val zombieWire = WearRelayOkHttpWire(handshakeWindowMs = 500L)
            val t0 = System.currentTimeMillis()
            val outcome = zombieWire.connect(
                WearRelayConnectRequest("ws://127.0.0.1:${fake.localPort}/ws", "watch-w1", "W30M2L2WATCH"),
            )
            assertTrue("unreachable nach dem fenster", outcome is WearRelayConnectOutcome.Unreachable)
            assertTrue("fenster eingehalten (<3s)", System.currentTimeMillis() - t0 < 3_000)
            // Zombie-Räumung: EOF am Server ~sofort nach dem cancel:
            val until = System.currentTimeMillis() + 2_000
            while (!eofSeen.get() && System.currentTimeMillis() < until) {
                Thread.sleep(25)
            }
            assertTrue("cancel griff (socket lebt nicht weiter am server)", eofSeen.get())
            // Empfangs-Tor ehrlich zu: keine Scheibe wartet das volle Fenster:
            val r0 = System.currentTimeMillis()
            assertTrue(zombieWire.receiveFrame(2_000) == null)
            assertTrue("close → frühes null statt 2-s-warten",
                System.currentTimeMillis() - r0 < 1_000)
        } finally {
            runCatching { fake.close() }
        }
    }

    @Test
    fun `empfangs-scheiben enden frueh, wenn der draht zu ist (stop-takt)`() {
        // closed=true (via close()) → receiveFrame(slices) kehrt SOFORT ehrlich
        // null zurück (kein 20-s-Endlos-Takt am stop()-Rand).
        wire.close()
        val t0 = System.currentTimeMillis()
        assertNull(wire.receiveFrame(4_000))
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
    }

    // ── Werkzeug ────────────────────────────────────────────────────────────

    private fun assertTrueLatch(l: CountDownLatch) {
        assertTrue("server sah den Aufruf", l.await(5, TimeUnit.SECONDS))
    }

    private fun findClosedPort(): Int {
        val s = java.net.ServerSocket(0)
        val p = s.localPort
        s.close()
        return p
    }
}
