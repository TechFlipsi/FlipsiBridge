package com.hermesandroid.bridge.client

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hermesandroid.bridge.crypto.CryptoEngine
import com.hermesandroid.bridge.crypto.DoubleRatchet
import com.hermesandroid.bridge.crypto.fbV1Kdf
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L2 (S2): Connect-Sequenz-, Enroll- und Session-Gate-Verband des
 * Uhren-Relay-Beins — die GANZE Client-Maschine läuft als JVM-Faser am
 * [FakeRelayWire] (Netz gemockt, BlockingQueues), der Agenten-Feind spielt
 * fb-v1 RESPONDER (fbV1Kdf + DoubleRatchet.initResponder) byte-exakt nach.
 *
 * Drahtfolge (Design §5 + tests/test_w30_m2_watch_tor.py):
 * connect (Bearer + X-Device-Id) → relay.state → key_publish (Pubs-only) →
 * enrolled → key_get → crypto_hello → hello_ack → session_active ([L7]-Gate).
 */
class WearRelaySequenceTest {

    // ── Fixture-Welt ────────────────────────────────────────────────────────

    private val codeRaw = "W30M2L2WATCH"
    private val codeB64 = java.util.Base64.getEncoder().encodeToString(codeRaw.toByteArray())
    private val agentId = "alpha"
    private val deviceId = "watch-w30m2l2-1"

    private val watchIk = CryptoEngine.x25519Generate()
    private val watchSpk = CryptoEngine.x25519Generate()

    private val agent = FakeAgentSide(agentId)

    private fun identity() = WearRelayIdentity(
        idPrivRaw = watchIk.priv,
        idPubHex = CryptoEngine.hex(watchIk.pub),
        spkPrivRaw = watchSpk.priv,
        spkPubHex = CryptoEngine.hex(watchSpk.pub),
    )

    private fun plan() = WearRelayPlan(
        deviceId = deviceId,
        relayUrl = "http://10.0.2.2:8791",
        pairingCodeB64 = codeB64,
        idPubHex = identity().idPubHex,
        spkPubHex = identity().spkPubHex,
    )

    private fun relayState(vararg agentsOnline: String): JsonObject = JsonObject().apply {
        addProperty("type", "relay.state")
        val arr = JsonArray()
        for (a in agentsOnline) arr.add(JsonObject().apply {
            addProperty("agent_id", a)
            addProperty("display_name", a)
            addProperty("online", true)
            addProperty("session_active", false)
            addProperty("session_active_own", false)
        })
        add("agents", arr)
        add("devices", JsonArray())
        addProperty("session_active", false)
    }

    private val wire = FakeRelayWire()
    private val host = RecordingHost()
    private val sleeps = CopyOnWriteArrayList<Long>()
    private val logs = CopyOnWriteArrayList<String>()

    private lateinit var client: WearRelayClient

    private fun startClient(
        connectOutcomes: List<WearRelayConnectOutcome>,
        keyGets: Int = 1,
    ) {
        connectOutcomes.forEach { wire.connectOutcomes.put(it) }
        repeat(keyGets) {
            wire.getResults.put(JsonObject().apply {
                addProperty("agent_id", agentId)
                addProperty("ik_pub", agent.ikPubHex)
                addProperty("spk_pub", agent.spkPubHex)
            })
        }
        client = WearRelayClient(
            wire = wire,
            host = host,
            planProvider = { plan() },
            identityProvider = { identity() },
            clockNow = { System.currentTimeMillis() },
            sleeper = { ms -> sleeps.add(ms) },
            logSink = { line -> logs.add(line) },
        )
        client.start()
    }

    @After
    fun tearDown() {
        if (::client.isInitialized) client.stop()
        // Fehlersichtbarkeit: die [L4]-Zeilen der Maschine zeigen den
        // Standort des Stillstands (Test-output — grün bleibt ruhig genug).
        for (l in logs) println("relay-log: $l")
    }

    /** BlokingQueue-Wartetakt (Deadline in ms). */
    private fun <T> LinkedBlockingQueue<T>.await(deadlineMs: Long = 4000): T =
        poll(deadlineMs, TimeUnit.MILLISECONDS) ?: error("wartender Wert kam nicht")

    private fun awaitTrue(deadlineMs: Long = 4000, probe: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < until) {
            if (probe()) return true
            Thread.sleep(25)
        }
        return false
    }

    // ── Connect-Sequence ────────────────────────────────────────────────────

    @Test
    fun `connect trägt bearer-x-device-id und linkt am hello`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200) // key_publish
        startClient(listOf(WearRelayConnectOutcome.Established))

        val req = wire.connectRequests.await()
        assertEquals("ws://10.0.2.2:8791/ws", req.wsUrl)
        assertEquals(deviceId, req.deviceId)
        assertEquals(codeRaw, req.bearer)

        assertTrue(
            "phase LINKED",
            awaitTrue { host.phases.contains(WearRelayPhase.LINKED) },
        )
        assertTrue("enrolled-Tor-Ton", awaitTrue { host.enrolled.get() == 1 })
        assertEquals("phase-Folge: CONNECTING vor LINKED",
            WearRelayPhase.CONNECTING, host.phases.firstOrNull())
    }

    @Test
    fun `key_publish trägt pubs-only und device_id (kein privates material)`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200)
        startClient(listOf(WearRelayConnectOutcome.Established))

        val (path, body) = wire.posts.await().let { it.first to it.second }
        assertTrue(path.endsWith("/key_publish"))
        assertEquals(identity().idPubHex, body.get("ik_pub").asString)
        assertEquals(identity().spkPubHex, body.get("spk_pub").asString)
        assertEquals(deviceId, body.get("device_id").asString)
        assertNull("kein privates Feld am Draht", body.get("ik_priv"))
        assertNull("kein privates Feld am Draht", body.get("spk_priv"))
        assertEquals(64, body.get("ik_pub").asString.length)
    }

    @Test
    fun `e2e je onlineem agenten — crypto_hello und hello_ack öffnen das session-gate`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200) // key_publish
        wire.postResults.put(200) // crypto_hello
        startClient(listOf(WearRelayConnectOutcome.Established))

        // key_get kam an der richtigen Route:
        val keyGet = wire.gets.await()
        assertTrue("/key_get?agent_id=alpha", keyGet.contains("/key_get?agent_id=alpha"))

        // Agent-Seite: crypto_hello verarbeiten → ack auf die WS:
        assertTrue(
            "crypto_hello kommt",
            awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() },
        )
        val hello = wire.postRequestsTo("/crypto_hello").last()
        val helloPath = wire.posts.first { it.first.endsWith("/crypto_hello") }.first
        assertEquals("crypto.hello", hello.get("type").asString)
        assertEquals(1, hello.get("v").asInt)
        assertEquals(agentId, hello.get("agent_id").asString)
        assertEquals(deviceId, hello.get("device_id").asString)
        assertEquals(64, hello.get("ek_pub").asString.length)
        val sid = hello.get("session_id").asString
        assertTrue("sid 8..128", sid.length in 8..128)
        wire.incoming.put(agent.buildAck(hello).toString())

        assertTrue("session_active kam", awaitTrue { host.sessionActive.size == 1 })
        assertEquals(agentId, host.sessionActive.poll())
        assertTrue("client-seitiges [L7]-Gate offen", client.chatReady())
    }

    @Test
    fun `tor-ton code-in-use führt zur backoff-welle (69597a5) und retry`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200)
        startClient(listOf(
            WearRelayConnectOutcome.Denied(403, "code-in-use"),
            WearRelayConnectOutcome.Established,
        ))

        assertTrue(
            "erstes connect abgewiesen",
            awaitTrue { host.denied.isNotEmpty() },
        )
        assertEquals("code-in-use", host.denied.first())
        assertTrue(
            "offlinewahrheit nach deny",
            awaitTrue { host.phases.contains(WearRelayPhase.OFFLINE) },
        )
        assertTrue(
            "zweites connect nach backoff-300",
            awaitTrue { wire.connectRequests.size >= 2 },
        )
        // Exakt die Backoff-Pause der Welle 1 ist geparkt geworden — als
        // stop-schonende Scheiben (Welle 12): die SUMME bleibt exakt die
        // Kurve (300); bis zum 2. connect gab es keine andere Pause-Quelle.
        assertTrue(
            "backoff-300 geparkt (scheiben-summe, war: ${sleeps.toList()})",
            sleeps.sum() == WearRelayBackoff.BASE_MS,
        )
    }

    @Test
    fun `tor-ton bad-token am 403-kanal — ehrliche denied-zeile und backoff-welle (w31-r5)`() {
        // W31-R5 (D2-F1-Rand): bad-token (403, toter Code am Kopplungs-
        // Handshake) ist ECHTER Auth-Fail am Handy und reist als Kurzel je
        // Maschinen-Code — die Uhren-Maschine trägt ihn unverändert ehrlich
        // zum Host (Tor-Ton → OFFLINE-Wahrheit, Backoff-Welle fährt, Retry).
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200)
        startClient(listOf(
            WearRelayConnectOutcome.Denied(403, "bad-token"),
            WearRelayConnectOutcome.Established,
        ))

        assertTrue(
            "erstes connect abgewiesen",
            awaitTrue { host.denied.isNotEmpty() },
        )
        assertEquals("bad-token", host.denied.first())
        assertTrue(
            "offlinewahrheit nach deny",
            awaitTrue { host.phases.contains(WearRelayPhase.OFFLINE) },
        )
        assertTrue(
            "zweites connect nach backoff-welle",
            awaitTrue { wire.connectRequests.size >= 2 },
        )
        // Exakt dieselbe Backoff-Pause wie beim code-in-use-Tor-Ton — die
        // Kurzel wechselt die UI-ehrlichkeit, nicht die Maschinen-Pause.
        assertTrue(
            "backoff-300 geparkt (scheiben-summe, war: ${sleeps.toList()})",
            sleeps.sum() == WearRelayBackoff.BASE_MS,
        )
    }

    @Test
    fun `netz-ecke bleibt ehrlich offline ohne tor-ton`() {
        wire.postResults.put(200)
        startClient(listOf(
            WearRelayConnectOutcome.Unreachable("timeout"),
            WearRelayConnectOutcome.Unreachable("timeout"),
        ))

        Thread.sleep(400)
        assertTrue(
            "kein Tor-Ton bei Netz-Ecke",
            host.denied.isEmpty(),
        )
        assertTrue("OFFLINE gemeldet", host.phases.contains(WearRelayPhase.OFFLINE))
        assertTrue(
            "reconnect-welle läuft mit backoff (scheiben-summe ≥ 300)",
            sleeps.sum() >= WearRelayBackoff.BASE_MS,
        )
    }

    @Test
    fun `ws-bruch nach verbindung meldet offline ehrlich`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200)
        startClient(listOf(WearRelayConnectOutcome.Established))

        assertTrue(awaitTrue { host.phases.contains(WearRelayPhase.LINKED) })
        wire.close()
        // Wellenfestes Offline-Abhak: nach der LETZTEN LINKED-Kerbe muss eine
        // OFFLINE-Kerbe kommen (die Reconnect-Welle flattert LINKED nie wieder
        // an — kein Phantom-Zustand nach dem Bruch).
        assertTrue(
            "offline ehrlich nach bruch",
            awaitTrue {
                val lastLinked = host.phases.lastIndexOf(WearRelayPhase.LINKED)
                lastLinked >= 0 &&
                    host.phases.subList(lastLinked + 1, host.phases.size)
                        .contains(WearRelayPhase.OFFLINE)
            },
        )
    }

    @Test
    fun `hello_ack-verify-fehler bleiben begrenzt (kein retry-sturm)`() {
        wire.incoming.put(relayState(agentId).toString())
        wire.postResults.put(200) // key_publish
        wire.postResults.put(200) // hello 1
        wire.postResults.put(200) // hello 2 (retry nach fehler)
        wire.postResults.put(200) // hello 3 (retry nach fehler 2)
        // key_get-Ergebnisse für alle 3 Handshake-Wellen (Prekey-Verband):
        wire.getResults.put(JsonObject().apply {
            addProperty("agent_id", agentId)
            addProperty("ik_pub", agent.ikPubHex)
            addProperty("spk_pub", agent.spkPubHex)
        })
        wire.getResults.put(JsonObject().apply {
            addProperty("agent_id", agentId)
            addProperty("ik_pub", agent.ikPubHex)
            addProperty("spk_pub", agent.spkPubHex)
        })
        wire.getResults.put(JsonObject().apply {
            addProperty("agent_id", agentId)
            addProperty("ik_pub", agent.ikPubHex)
            addProperty("spk_pub", agent.spkPubHex)
        })
        startClient(listOf(WearRelayConnectOutcome.Established))

        // 3 Handshake-Wellen mit JEWEILS kaputtem ack (ECHTE pending-sid,
        // gestörter Envelope: consumeAck wirft → HelloAckFailurePolicy):
        repeat(3) { n ->
            assertTrue(
                "handshake ${n + 1} im Anmarsch",
                awaitTrue { wire.postRequestsTo("/crypto_hello").size >= n + 1 },
            )
            val sid = wire.postRequestsTo("/crypto_hello").last()
                .get("session_id").asString
            wire.incoming.put(JsonObject().apply {
                addProperty("type", "crypto.hello_ack")
                addProperty("v", 1)
                addProperty("session_id", sid)
                addProperty("agent_id", agentId)
                addProperty("kex_pub", "aa".repeat(32))
                addProperty("nonce", "")
                addProperty("ct", "")
                addProperty("ts", 0L)
            }.toString())
            // Der Failed-Ack-Verband stößt sofort den frischen hello an:
            if (n < 2) assertTrue(
                "retry ${n + 2} kommt",
                awaitTrue { wire.postRequestsTo("/crypto_hello").size >= n + 2 },
            )
        }
        assertTrue(
            "budget nach 3 fehlern zu (HelloAckFailurePolicy), session bleibt zu",
            awaitTrue { !client.chatReady() },
        )
        // Kein weiterer hello-Versuch nach Erschöpfung:
        val count = wire.postRequestsTo("/crypto_hello").size
        Thread.sleep(400)
        assertEquals("kein 4. hello nach budget", count, wire.postRequestsTo("/crypto_hello").size)
        assert(count >= 3)
    }

    // ── H-3 (Welle 12): Lost-ack-Frist + Budget-Frisch-Runde ────────────────

    private val h3Clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)

    /** Client am VIRTUELLEN Uhrwerk (Frist-Tests deterministisch). */
    private fun startClientAtVirtualClock() {
        repeat(4) {
            wire.getResults.put(JsonObject().apply {
                addProperty("agent_id", agentId)
                addProperty("ik_pub", agent.ikPubHex)
                addProperty("spk_pub", agent.spkPubHex)
            })
        }
        wire.connectOutcomes.put(WearRelayConnectOutcome.Established)
        client = WearRelayClient(
            wire = wire,
            host = host,
            planProvider = { plan() },
            identityProvider = { identity() },
            clockNow = { h3Clock.get() },
            sleeper = { ms -> sleeps.add(ms) },
            logSink = { line -> logs.add(line) },
        )
        client.start()
        wire.incoming.put(relayState(agentId).toString())
    }

    @Test
    fun `h3 verlorener hello_ack — frist räumt pendingHello, budget zählt, frische runde entriegelt`() {
        startClientAtVirtualClock()
        val t0 = 1_000_000_000L
        val stale = WearRelayClient.PENDING_HELLO_STALE_MS

        // Handshake 1: POST ok, hello_ack kommt NIE → das Tor sperrt:
        assertTrue(awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() })
        assertEquals("kein zweiter versuch am offenen tor (pendingHello)", 1,
            wire.postRequestsTo("/crypto_hello").size)

        // Frist 1/2 räumt Ehrlich: fail zählt + Neu-Handshake je sofort:
        h3Clock.set(t0 + stale + 5)
        assertTrue("retry über frist 1", awaitTrue { wire.postRequestsTo("/crypto_hello").size >= 2 })
        h3Clock.set(t0 + 2 * stale + 10)
        assertTrue("retry über frist 2", awaitTrue { wire.postRequestsTo("/crypto_hello").size >= 3 })

        // Dritter Fehlschlag = Erschöpfung (HelloAckFailurePolicy.shouldRetry(3)=false),
        // KEIN endloser Neu-Handshake-Sturm in derselben Runde:
        h3Clock.set(t0 + 4 * stale + 20)
        Thread.sleep(1800)
        assertEquals("kein 4. hello in der toten runde", 3,
            wire.postRequestsTo("/crypto_hello").size)

        // Frische Connect-Runde: reconcile räumt JEDES Budget (inkl. helloAckFailures)
        // → der Agent ist ehrlich wieder verfügbar. Nachschiebe-Schleife, weil die
        // relay.state-Kopie je Runde genau EINMAL im Hallo-Verband zählt; je neuer
        // connect()-Runde eröffnet der ECHTE Draht das Tor wieder (closed=false) —
        // genau diese Semantik übernimmt [FakeRelayWire.open]:
        wire.connectOutcomes.put(WearRelayConnectOutcome.Established)
        wire.connectOutcomes.put(WearRelayConnectOutcome.Established)
        wire.close()
        val deadline = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < deadline &&
            wire.postRequestsTo("/crypto_hello").size < 4
        ) {
            if (wire.connectRequests.size >= 2) wire.open() // runde 2 trug den connect
            wire.incoming.put(relayState(agentId).toString())
            Thread.sleep(150)
        }
        assertTrue("frische runde entriegelt den agenten (budget neu)",
            wire.postRequestsTo("/crypto_hello").size >= 4)
    }

    @Test
    fun `tor-kick am close-code — race-slot 4404-4405 wird ehrlich zum denied-ton (D2-F2)`() {
        // Welt nach W30-W12: das Relay kann NACH dem Upgrade (Race-Slot oder
        // Live-Revoke) je Dreiton-WS-Verband schließen (4403/4404/4405). Der
        // Close-Kick traf früher ins Leere (generisch „Netz weg") — der Wire
        // bewahrt jetzt die Kurzel je Runde auf und die Maschine meldet den
        // Tor-Ton wie am 403-Kanal. Quelle: _device_gate_close_tone.
        val logs = CopyOnWriteArrayList<String>()
        for (tone in listOf(
            PairingHandshakePolicy.ERROR_DEVICE_CAP,
            PairingHandshakePolicy.ERROR_DEVICE_REVOKED,
            PairingHandshakePolicy.ERROR_CODE_IN_USE,
        )) {
            val kicked = CloseKickWire(tone)
            val kicks = RecordingHost()
            kicked.connectOutcomes.put(WearRelayConnectOutcome.Established)
            client = WearRelayClient(
                wire = kicked,
                host = kicks,
                planProvider = { plan() },
                identityProvider = { identity() },
                clockNow = { System.currentTimeMillis() },
                sleeper = { ms -> sleeps.add(ms) },
                logSink = { line -> logs.add(line) },
            )
            client.start()
            assertTrue(
                "ton=$tone → ehrlicher denied-Tor-Ton je Runde",
                awaitTrue { kicks.denied.contains(tone) },
            )
            assertTrue(
                "kick-zeile trägt nur die kurzel ([L4])",
                logs.any { it.contains("connect-kick am draht: ton=$tone") },
            )
            client.stop()
            logs.clear()
        }
        // Ohne Ton (Netz-Ecke-Verband) bleibt der Tod generisch — KEIN
        // Tor-Signal erfunden:
        val quiet = CloseKickWire(null)
        val quietHost = RecordingHost()
        quiet.connectOutcomes.put(WearRelayConnectOutcome.Established)
        client = WearRelayClient(
            wire = quiet,
            host = quietHost,
            planProvider = { plan() },
            identityProvider = { identity() },
            clockNow = { System.currentTimeMillis() },
            sleeper = { ms -> sleeps.add(ms) },
            logSink = { line -> logs.add(line) },
        )
        client.start()
        Thread.sleep(300)
        assertEquals("ohne close-ton kein denied", 0, quietHost.denied.size)
        assertTrue(
            "generische runden-tod-zeile bleibt",
            logs.any { it.contains("kein relay.state-hallo je connect") },
        )
        client.stop()
    }

    // ── Werkzeuge für die Agenten-Feind-Simulation ──────────────────────────

    private fun JsonObject.asArray(name: String): JsonArray? = get(name) as? JsonArray
}

/**
 * fake-draht: blocking queues — die Maschine läuft als Faser, der Test
 * schiebt Frames/Ergebnisse hinein und liest gesendetes heraus.
 */
open class FakeRelayWire : WearRelayWire {

    val connectOutcomes = LinkedBlockingQueue<WearRelayConnectOutcome>()
    val connectRequests = LinkedBlockingQueue<WearRelayConnectRequest>()
    val incoming = LinkedBlockingQueue<String>()
    val sentFrames = LinkedBlockingQueue<String>()
    val posts = LinkedBlockingQueue<Pair<String, JsonObject>>()
    val postResults = LinkedBlockingQueue<Int>()
    val gets = LinkedBlockingQueue<String>()
    val getResults = LinkedBlockingQueue<JsonObject?>()
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun connect(request: WearRelayConnectRequest): WearRelayConnectOutcome {
        connectRequests.put(request)
        return connectOutcomes.poll(1, TimeUnit.SECONDS)
            ?: WearRelayConnectOutcome.Unreachable("test-queue leer")
    }

    override fun receiveFrame(sliceMs: Long): String? = incoming.poll(sliceMs, TimeUnit.MILLISECONDS)

    override fun sendFrame(json: String): Boolean =
        !closed.get() && sentFrames.add(json)

    override fun postJson(path: String, body: String): Int {
        posts.put(path to (JsonParser.parseString(body) as JsonObject))
        return postResults.poll(300, TimeUnit.MILLISECONDS) ?: 200
    }

    override fun getJson(path: String): JsonObject? {
        gets.put(path)
        return getResults.poll(300, TimeUnit.MILLISECONDS)
    }

    override fun isClosed(): Boolean = closed.get()

    override fun close() {
        closed.set(true)
    }

    /**
     * H-3-Testband: echte Draht-Semantik nachbildet — die ECHTE WearRelayOkHttpWire
     * schaltet `closed` je connect()-Runde auf false zurück (Warte-/Sende-Tor neu
     * eröffnet); der Fake setzt es nur dauerhaft. [open] stellt genau diesen
     * Rücksetz-Schritt für die Frisch-Runden-Beweise bereit (kein Repo-Verband).
     */
    fun open() {
        closed.set(false)
    }

    fun postRequestsTo(pathSuffix: String): List<JsonObject> =
        posts.filter { it.first.endsWith(pathSuffix) }.map { it.second }
}

/** Aufzeichnender Host (Fasern-sicher). */
class RecordingHost : WearRelayHost {
    val phases = CopyOnWriteArrayList<WearRelayPhase>()
    val denied = CopyOnWriteArrayList<String?>()
    val enrolled = AtomicInteger(0)
    val sessionActive = LinkedBlockingQueue<String>()
    val replies = LinkedBlockingQueue<Triple<String, String, String?>>()
    val histories = LinkedBlockingQueue<Pair<String, List<ChatBackfillRules.BackfillEntry>>>()
    val ownSent = LinkedBlockingQueue<Pair<String, Boolean>>()
    val spoolStates = CopyOnWriteArrayList<Pair<Int, Int>>()

    override fun onPhase(phase: WearRelayPhase) {
        phases.add(phase)
    }

    override fun onConnectDenied(detail: String?) {
        denied.add(detail)
    }

    override fun onEnrolled() {
        enrolled.incrementAndGet()
    }

    override fun onSessionActive(agentId: String) {
        sessionActive.put(agentId)
    }

    override fun onChatReply(agentId: String, text: String, msgId: String?, ts: Long) {
        replies.put(Triple(agentId, text, msgId))
    }

    override fun onChatHistory(agentId: String, entries: List<ChatBackfillRules.BackfillEntry>) {
        histories.put(agentId to entries)
    }

    override fun onOwnSent(msgId: String, ok: Boolean) {
        ownSent.put(msgId to ok)
    }

    override fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {
        spoolStates.add(pendingCount to droppedTotal)
    }
}

/**
 * D2-F2-Testband: Race-Slot-Kick-Welt — der Draht antwortet Established und
 * schließt SOFORT (Modell des Post-Upgrade-Race-Slots); der Close-Ton wird
 * ehrlich aufbewahrt (Real-Wire-Verband: WearRelayOkHttpWire.closeTone je
 * connect() frisch) und von der Maschine am fehlenden Hallo gelesen.
 */
class CloseKickWire(private val kickTone: String?) : FakeRelayWire() {
    override fun receiveFrame(sliceMs: Long): String? = null // WS sofort zu
    override fun lastCloseTone(): String? = kickTone
}

/**
 * Agenten-Feind (Responder-Seite von fb-v1, byte-exakt nach der
 * PhoneCryptoPeer-KDF-Verband): akzeptiert crypto.hello → crypto.hello_ack
 * (k_init-Verify-Envelope), entschlüsselt chat.send.enc, antwortet mit
 * chat.event.enc — alles über den :core-Primitives (XDH real im JVM-Test).
 */
class FakeAgentSide(private val agentId: String) {

    val agentIk = CryptoEngine.x25519Generate()
    val agentSpk = CryptoEngine.x25519Generate()

    val ikPubHex: String get() = CryptoEngine.hex(agentIk.pub)
    val spkPubHex: String get() = CryptoEngine.hex(agentSpk.pub)

    private var ratchet: DoubleRatchet? = null
    private var sessionId: String? = null

    private fun hex32(v: String): ByteArray = CryptoEngine.fromHex(v)

    /** crypto.hello des Clients → crypto.hello_ack des Agenten. */
    fun buildAck(hello: JsonObject): JsonObject {
        val sid = hello.get("session_id").asString
        val ikP = hex32(hello.get("ik_pub").asString)
        val ekP = hex32(hello.get("ek_pub").asString)
        val spkP = hex32(hello.get("spk_pub").asString)
        sessionId = sid
        val kdf = fbV1Kdf(
            dh1 = CryptoEngine.x25519Dh(agentIk.priv, ekP),
            dh2 = CryptoEngine.x25519Dh(agentIk.priv, ikP),
            dh3 = CryptoEngine.x25519Dh(agentSpk.priv, ekP),
            psk = ByteArray(0),
            sessionId = sid,
            agentId = agentId,
            ikP = ikP, ekP = ekP, spkP = spkP,
            ikA = agentIk.pub, spkA = agentSpk.pub,
        )
        val r = DoubleRatchet(kdf.root0, keyGen = { CryptoEngine.x25519Generate() })
        r.initResponder(ekP)
        ratchet = r
        val nonce = CryptoEngine.secureRandomBytes(12)
        val aad = CryptoEngine.utf8("fb-v1|$sid|$agentId")
        val ct = CryptoEngine.aesGcmEncrypt(
            kdf.kInit, nonce,
            CryptoEngine.utf8("flipsi-verify-v1|$sid"),
            aad,
        )
        return JsonObject().apply {
            addProperty("type", "crypto.hello_ack")
            addProperty("v", 1)
            addProperty("session_id", sid)
            addProperty("agent_id", agentId)
            addProperty("kex_pub", CryptoEngine.hex(r.dhPubForTest()!!))
            addProperty("nonce", CryptoEngine.b64e(nonce))
            addProperty("ct", CryptoEngine.b64e(ct))
            addProperty("ts", System.currentTimeMillis())
        }
    }

    /** chat.send.enc des Clients entschlüsseln → Klartext-Payload. */
    fun decryptSend(frame: JsonObject): JsonObject {
        val r = ratchet ?: error("keine session am agenten")
        val sid = frame.get("session_id").asString
        val chatId = frame.get("chat_id").asString
        val hdr = frame.get("hdr") as JsonObject
        val nonce = CryptoEngine.b64d(frame.get("nonce").asString)
        val ct = CryptoEngine.b64d(frame.get("ct").asString)
        val header = DoubleRatchet.EncryptedHeader(
            rk = hex32(hdr.get("rk").asString),
            n = hdr.get("n").asInt,
            pn = hdr.get("pn")?.asInt ?: 0,
        )
        val aad = CryptoEngine.utf8("fb-v1|$sid|$chatId|$agentId")
        val pt = r.decrypt(header, nonce, ct, aad)
        return JsonParser.parseString(String(pt, Charsets.UTF_8)) as JsonObject
    }
    /** chat.event.enc des Agenten → Frame für die Client-WS. */
    fun chatEventEnc(chatId: String, text: String, msgId: String): JsonObject {
        val r = ratchet ?: error("keine session am agenten")
        val sid = sessionId ?: error("keine sid")
        val payload: Map<String, Any?> = mapOf(
            "chat_id" to chatId,
            "msg_id" to msgId,
            "text" to text,
            "ts" to System.currentTimeMillis(),
        )
        val enc = r.encrypt(
            CryptoEngine.utf8(canonical(payload)),
            CryptoEngine.utf8("fb-v1|$sid|$chatId|$agentId"),
        )
        return JsonObject().apply {
            addProperty("type", "chat.event.enc")
            addProperty("v", 1)
            addProperty("session_id", sid)
            addProperty("chat_id", chatId)
            addProperty("agent_id", agentId)
            add("hdr", JsonObject().apply {
                addProperty("rk", enc.rkHex)
                addProperty("n", enc.n)
                addProperty("pn", enc.pn)
            })
            addProperty("nonce", CryptoEngine.b64e(enc.nonce))
            addProperty("ct", CryptoEngine.b64e(enc.ct))
            addProperty("ts", System.currentTimeMillis())
        }
    }

    /** chat.backfill.enc des Agenten (Batch-Payload) — für B6-Tests. */
    fun chatBackfillEnc(
        chatId: String,
        entries: List<Map<String, Any?>>,
    ): JsonObject {
        val r = ratchet ?: error("keine session am agenten")
        val sid = sessionId ?: error("keine sid")
        val payload: Map<String, Any?> = mapOf("entries" to entries)
        val enc = r.encrypt(
            CryptoEngine.utf8(canonical(payload)),
            CryptoEngine.utf8("fb-v1|$sid|$chatId|$agentId"),
        )
        return JsonObject().apply {
            addProperty("type", "chat.backfill.enc")
            addProperty("v", 1)
            addProperty("session_id", sid)
            addProperty("chat_id", chatId)
            addProperty("agent_id", agentId)
            add("hdr", JsonObject().apply {
                addProperty("rk", enc.rkHex)
                addProperty("n", enc.n)
                addProperty("pn", enc.pn)
            })
            addProperty("nonce", CryptoEngine.b64e(enc.nonce))
            addProperty("ct", CryptoEngine.b64e(enc.ct))
            addProperty("ts", System.currentTimeMillis())
        }
    }

    /**
     * Test-kanonisch (Python json.dumps(sort_keys, separators)-Parität, für
     * die Fixtures ausreichend: einfache Strings/Zahlen/Booleans/Listen/
     * Objekte — CryptoEngine.canonicalJson deckt nur Flats ab).
     */
    private fun canonical(value: Any?): String = when (value) {
        null -> "null"
        is Map<*, *> -> value.keys.filterIsInstance<String>().sorted()
            .joinToString(",", "{", "}") { k ->
                "\"${jsonEsc(k)}\":${canonical(value[k])}"
            }
        is List<*> -> value.joinToString(",", "[", "]") { canonical(it) }
        is Boolean -> value.toString()
        is Int, is Long -> value.toString()
        is String -> "\"${jsonEsc(value)}\""
        else -> "\"${jsonEsc(value.toString())}\""
    }

    private fun jsonEsc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}
