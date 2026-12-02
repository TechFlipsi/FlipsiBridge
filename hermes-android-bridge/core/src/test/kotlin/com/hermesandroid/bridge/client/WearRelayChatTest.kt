package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L2 (S3): Eigen-Modus-Chat-Verband des Uhren-Relay-Beins —
 * Chat-Roundtrip (chat.send.enc → POST /chat → Agent entschlüsselt;
 * chat.event.enc → decryptFrame → onChatReply), [L7]-Spool fail-soft
 * (QUEUED je Sperrung, idempotenter Flush mit gleichem msgId), B6-Backfill
 * (B5-Gate: je Connect × Agent GENAU EIN ids-only-Request, limit 50 D4),
 * J5-Nachstellung (chat.event.enc vor hello_ack) und Gate-Zu-Send-Negativ.
 * Welt = die S2-Fakes (FakeRelayWire/RecordingHost/FakeAgentSide).
 */
class WearRelayChatTest {

    private val codeRaw = "W30M2L2WATCH"
    private val codeB64 = java.util.Base64.getEncoder().encodeToString(codeRaw.toByteArray())
    private val agentId = "alpha"
    private val deviceId = "watch-w30m2l2-1"

    private val watchIk = com.hermesandroid.bridge.crypto.CryptoEngine.x25519Generate()
    private val watchSpk = com.hermesandroid.bridge.crypto.CryptoEngine.x25519Generate()

    private val agent = FakeAgentSide(agentId)

    private val wire = FakeRelayWire()
    private val host = RecordingHost()
    private val sleeps = ArrayList<Long>()

    private lateinit var client: WearRelayClient

    private fun identity() = WearRelayIdentity(
        idPrivRaw = watchIk.priv,
        idPubHex = com.hermesandroid.bridge.crypto.CryptoEngine.hex(watchIk.pub),
        spkPrivRaw = watchSpk.priv,
        spkPubHex = com.hermesandroid.bridge.crypto.CryptoEngine.hex(watchSpk.pub),
    )

    private fun plan() = WearRelayPlan(
        deviceId = deviceId,
        relayUrl = "http://10.0.2.2:8791",
        pairingCodeB64 = codeB64,
        idPubHex = identity().idPubHex,
        spkPubHex = identity().spkPubHex,
    )

    private fun startClient(
        outcomes: List<WearRelayConnectOutcome>,
        keyGets: Int = 1,
    ) {
        outcomes.forEach { wire.connectOutcomes.put(it) }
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
            sleeper = { ms -> synchronized(sleeps) { sleeps.add(ms) } },
            logSink = { },
        )
        client.start()
    }

    @After
    fun tearDown() {
        if (::client.isInitialized) client.stop()
    }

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

    /** Fixture: Connect + Enroll + E2E bis das [L7]-Gate off-en ist. */
    private fun establishSession() {
        wire.incoming.put(relayStateFixture().toString())
        wire.postResults.put(200) // key_publish
        wire.postResults.put(200) // crypto_hello
        startClient(listOf(WearRelayConnectOutcome.Established))
        assertTrue(
            "crypto_hello kommt",
            awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() },
        )
        val hello = wire.postRequestsTo("/crypto_hello").last()
        wire.incoming.put(agent.buildAck(hello).toString())
        assertTrue("session-active kommt", awaitTrue { host.sessionActive.size == 1 })
        assertTrue("[L7]-Gate offen", client.chatReady())
    }

    private fun relayStateFixture(): JsonObject = JsonObject().apply {
        addProperty("type", "relay.state")
        add("agents", com.google.gson.JsonArray().apply {
            add(JsonObject().apply {
                addProperty("agent_id", agentId)
                addProperty("display_name", agentId)
                addProperty("online", true)
                addProperty("session_active", false)
                addProperty("session_active_own", false)
            })
        })
        add("devices", com.google.gson.JsonArray())
        addProperty("session_active", false)
    }

    // ── Chat-Roundtrip ──────────────────────────────────────────────────────

    @Test
    fun `chat send via post — agent entschlüsselt den text (roundtrip out)`() {
        establishSession()
        val outcome = client.sendChatText("hallo vom uhrenbein")
        assertEquals(WearRelaySendResult.SENT, outcome.result)
        assertTrue(
            "chat POST kommt",
            awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() },
        )
        val body = wire.postRequestsTo("/chat").last()
        assertEquals(agentId, body.get("agent_id").asString)
        val sid = body.get("session_id").asString
        assertTrue(sid.length in 8..128)
        assertEquals(12, com.hermesandroid.bridge.crypto.CryptoEngine
            .b64d(body.get("nonce").asString).size)
        // Agenten-Feind entschlüsselt:
        val payload = agent.decryptSend(body)
        assertEquals("hallo vom uhrenbein", payload.get("text").asString)
        assertEquals("", payload.get("msg_id").asString)
        // POST-Ergebnis ehrlich:
        assertTrue(
            "ownSent ok kommt",
            awaitTrue { host.ownSent.isNotEmpty() },
        )
        val sent = host.ownSent.await()
        assertEquals(outcome.msgId, sent.first)
        assertEquals(true, sent.second)
    }

    @Test
    fun `agent antwortet — chat-event-enc-kommt auf der uhr an (roundtrip in)`() {
        establishSession()
        client.sendChatText("frage")
        assertTrue(awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() })
        val frameBody = wire.postRequestsTo("/chat").last()
        val chatId = frameBody.get("chat_id").asString
        wire.incoming.put(agent.chatEventEnc(chatId, "antwort des agenten", "m-42").toString())

        assertTrue("antwort kommt", awaitTrue { host.replies.isNotEmpty() })
        val reply = host.replies.await()
        assertEquals(agentId, reply.first)
        assertEquals("antwort des agenten", reply.second)
        assertEquals("m-42", reply.third)
    }

    // ── [L7]-Gate + Spool fail-soft ─────────────────────────────────────────

    @Test
    fun `send ohne session landet im spool und flusht idempotent nach gate-oeffnung`() {
        // Runde 1 unerreichbar → SENDEN geschieht OFFLINE:
        wire.postResults.put(200)
        wire.postResults.put(200) // crypto_hello runde 2
        wire.incoming.put(relayStateFixture().toString()) // runde 2 konsumiert
        startClient(listOf(
            WearRelayConnectOutcome.Unreachable("timeout"),
            WearRelayConnectOutcome.Established,
        ))

        assertTrue(awaitTrue { wire.connectRequests.size >= 1 })
        // phase OFFLINE → Gate zu → QUEUED mit stabiler msgId:
        assertEquals(WearRelaySendResult.QUEUED, client.sendChatText("offline getippt").result)
        assertEquals("spool stand 1", 1, client.pendingCount())

        // Runde 2: enroll → ack → flush → derselbe Text verlässt die Uhr:
        assertTrue(
            "crypto_hello runde 2",
            awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() },
        )
        wire.incoming.put(agent.buildAck(wire.postRequestsTo("/crypto_hello").last()).toString())
        assertTrue("gate kommt", awaitTrue { client.chatReady() })
        assertTrue(
            "spool flusht zum POST",
            awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() },
        )
        val body = wire.postRequestsTo("/chat").last()
        assertEquals("offline getippt", agent.decryptSend(body).get("text").asString)
        assertTrue(
            "spool leer",
            awaitTrue { client.pendingCount() == 0 },
        )
        assertTrue(
            "ownSent für die gestauchte Zeile",
            awaitTrue { host.ownSent.isNotEmpty() },
        )
        assertEquals(true, host.ownSent.await().second)
    }

    @Test
    fun `leerer text wird nicht angenommen (refused)`() {
        establishSession()
        val o = client.sendChatText("   ")
        assertEquals(WearRelaySendResult.REFUSED, o.result)
        assertFalse(wire.postRequestsTo("/chat").isNotEmpty())
    }

    // ── W31-R3 Spool-Idempotenz: client_msg_id je Sende mitführen ───────────

    /**
     * W31-R3: der /chat-Body trägt `client_msg_id` = die Spool-/Send-id des
     * Eintrags — das Relay kann ct nie lesen, deshalb am DRAHT (Klartext-
     * Feld); das Relay verwirft Wiederholungen desselben Werts (Genau-Einmal
     * je gespoolter Nachricht über Reconnect-Retries).
     */
    @Test
    fun `chat body trägt client_msg_id — spool-retry hält dieselbe id (w31-r3)`() {
        establishSession()
        val outcome = client.sendChatText("idempotenz probe")
        assertEquals(WearRelaySendResult.SENT, outcome.result)
        assertTrue(awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() })
        val body = wire.postRequestsTo("/chat").last()
        assertEquals(outcome.msgId, body.get("client_msg_id").asString)
    }

    /**
     * W31-R3: ein POST-Blip (non-2xx) respoolt — der RE-Flush je Tick muss
     * DESSELBEN Spool-Eintrags id als client_msg_id tragen (je Retry der
     * SELBE Wert — Relay-Dedup kann sonst nie greifen).
     */
    @Test
    fun `post-blip respoolt — re-flush trägt denselben client_msg_id (w31-r3)`() {
        establishSession()
        // Der Send-POST stirbt EINMAL (500) → respool → Tick-Flush erneut:
        wire.postResults.put(500)
        val outcome = client.sendChatText("retry probe")
        assertEquals(WearRelaySendResult.SENT, outcome.result)
        assertTrue(awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() })
        val first = wire.postRequestsTo("/chat").last()
        assertEquals(outcome.msgId, first.get("client_msg_id").asString)
        // Re-Flush (tickDues ≤ 700 ms): derselbe Eintrag, dieselbe id:
        wire.postResults.put(200)
        assertTrue(
            "zweiter post kommt",
            awaitTrue { wire.postRequestsTo("/chat").size >= 2 },
        )
        val second = wire.postRequestsTo("/chat").last()
        assertEquals(outcome.msgId, second.get("client_msg_id").asString)
        // Spool ehrlich geräumt (Genau-Einmal: nicht nochmal hinten anstellen):
        assertTrue(awaitTrue { client.pendingCount() == 0 })
    }

    /**
     * W31-R3: die OFFLINE gepoolte Zeile trägt beim nachträglichen Flush die
     * id der SPOLANLAGE (QUEUED-outcome) — id bei Spool-Anlage einmalig
     * erzeugt, im Eintrag lebend, je Retry unverändert.
     */
    @Test
    fun `offline-gepoolte zeile flusht mit der spool-id als client_msg_id (w31-r3)`() {
        // Runde 1 unerreichbar → SENDEN geschieht OFFLINE (Spool-Anlage):
        wire.postResults.put(200)
        wire.postResults.put(200) // key_publish + crypto_hello der Runde 2
        wire.incoming.put(relayStateFixture().toString()) // runde 2 konsumiert
        startClient(listOf(
            WearRelayConnectOutcome.Unreachable("timeout"),
            WearRelayConnectOutcome.Established,
        ))
        assertTrue(awaitTrue { wire.connectRequests.size >= 1 })
        val outcome = client.sendChatText("offline mit id")
        assertEquals(WearRelaySendResult.QUEUED, outcome.result)
        // Runde 2: enroll → ack → flush:
        assertTrue(
            "crypto_hello runde 2",
            awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() },
        )
        wire.incoming.put(agent.buildAck(wire.postRequestsTo("/crypto_hello").last()).toString())
        assertTrue("gate kommt", awaitTrue { client.chatReady() })
        assertTrue("flush postet", awaitTrue { wire.postRequestsTo("/chat").isNotEmpty() })
        val body = wire.postRequestsTo("/chat").last()
        // DIE id der Spool-Anlage am Draht — nicht eine frische je FLUSH:
        assertEquals(outcome.msgId, body.get("client_msg_id").asString)
    }

    // ── B5/B6: Backfill je Connect × Agent ──────────────────────────────────

    @Test
    fun `backfill_request je connect einmal ids-only mit limit 50`() {
        establishSession()

        assertTrue("request kommt", awaitTrue {
            wire.sentFrames.any { it.contains("chat.backfill_request") }
        })
        val frame = JsonParser.parseString(
            wire.sentFrames.filter { it.contains("chat.backfill_request") }.single()
        ) as JsonObject
        assertEquals("chat.backfill_request", frame.get("type").asString)
        assertEquals(1, frame.get("v").asInt)
        val chatId = frame.get("chat_id").asString
        assertTrue(chatId.length in 8..128)
        assertEquals(chatId, frame.get("gateway_chat").asString)
        assertEquals(50, frame.get("limit").asInt)
        assertFalse("ids-only (kein content)", frame.has("text"))
        assertTrue("genau EIN request", wire.sentFrames.count { it.contains("chat.backfill_request") } == 1)

        // relay.state-Re-Annahme erzeugt KEINEN zweiten Request (B5 je Connect):
        wire.incoming.put(relayStateFixture().toString())
        Thread.sleep(500)
        assertTrue(
            "kein zweiter request je connect",
            wire.sentFrames.count { it.contains("chat.backfill_request") } == 1,
        )
        // Verlauf trifft ein → ingest:
        wire.incoming.put(agent.chatBackfillEnc(
            chatId,
            listOf(
                mapOf("msg_id" to "m0", "text" to "alte zeile", "from_agent" to true, "ts" to 1L),
                mapOf("msg_id" to "m1", "text" to "nächste", "from_agent" to false, "ts" to 2L),
            ),
        ).toString())
        assertTrue("verlauf kommt", awaitTrue { host.histories.isNotEmpty() })
        val history = host.histories.await()
        assertEquals(agentId, history.first)
        assertEquals(2, history.second.size)
        assertEquals("alte zeile", history.second.first().text)
        assertTrue(history.second.first().fromAgent)
        // Verlauf bekannt → kein Backfill beim nächsten Connect-Wunsch:
        Thread.sleep(300)
        assertTrue(
            "historyKnown sperrt weiteren request",
            wire.sentFrames.count { it.contains("chat.backfill_request") } == 1,
        )
    }

    // ── J5-Nachstellung (chat.event.enc vor hello_ack) ──────────────────────

    @Test
    fun `chat-event vor dem ack wird geparkt und genau einmal nachgestellt`() {
        establishSessionHandshakeOnly()
        val hello = wire.postRequestsTo("/crypto_hello").last()
        val ack = agent.buildAck(hello) // initialisiert den Responder
        // Frame VOR dem ack auf den Draht (Spool-Race-Verband):
        wire.incoming.put(agent.chatEventEnc("chat-0000000001", "kam zuerst", "m-0").toString())
        wire.incoming.put(ack.toString())

        assertTrue("antwort kommt nacheilend", awaitTrue { host.replies.isNotEmpty() })
        val reply = host.replies.await()
        assertEquals("kam zuerst", reply.second)
        assertEquals("m-0", reply.third)
        assertTrue("keine Doppel-Bubble", host.replies.isEmpty())
        assertTrue("gate offen", client.chatReady())
    }

    /** Fixture bis zum crypto_hello (ohne ack) — für J5-Race. */
    private fun establishSessionHandshakeOnly() {
        wire.incoming.put(relayStateFixture().toString())
        wire.postResults.put(200)
        wire.postResults.put(200)
        startClient(listOf(WearRelayConnectOutcome.Established))
        assertTrue(
            "crypto_hello kommt",
            awaitTrue { wire.postRequestsTo("/crypto_hello").isNotEmpty() },
        )
    }

    // ── Welle 12 (Jäger4 F6): Spool-Drop meldet „failed" statt still ────────

    @Test
    fun `spool-ueberlauf wirft den ältesten und meldet die zeile failed (kein ewig-queued)`() {
        // Session am Draht, aber KEIN hello_ack → Gate zu, Spool-Welt:
        establishSessionHandshakeOnly()
        val ids = (1..9).map { n -> client.sendChatText("zeile-$n") }
        // Spool bleibt ehrlich am Cap (8), der ÄLTESTE (zug 1) flog:
        assertEquals("cap hält", WearRelaySpoolRules.SPOOL_CAP, client.pendingCount())
        val lost = host.ownSent.poll(2_000, TimeUnit.MILLISECONDS)
        assertTrue("verlorene zeile wurde gemeldet", lost != null)
        assertEquals("die älteste id starb", ids.first().msgId, lost!!.first)
        assertFalse("failed, nicht queued", lost.second)
        // Verlust-Zähler-Welt: letzte Spool-Meldung trägt dropped=1 und pending=8:
        assertEquals(8 to 1, host.spoolStates.last())
    }
}

