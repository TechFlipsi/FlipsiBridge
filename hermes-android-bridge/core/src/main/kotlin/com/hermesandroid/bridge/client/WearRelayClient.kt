package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hermesandroid.bridge.crypto.CryptoEngine
import com.hermesandroid.bridge.crypto.PhoneCryptoPeer
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * W30 M2-L2 (Uhren-Relay-Bein, Design-SSOT w30-m2-watch-pairing-design.md
 * §5 Schritt 5–10 + §6/§7/§9): KOMPAKTER Uhren-Relay-Client in :core — die Uhr
 * verbindet DIREKT zum Relay als eigenes Gerät (B4: Eigen-Slot, Registry-Gate)
 * mit dem ConnectPlan aus `WearPairingEngine.beginConnectWave()` (S5-Kettung).
 *
 * Drahtfolge (§5, bewiesen in tests/test_w30_m2_watch_tor.py):
 * 1. WS-Handshake `Bearer <code>` (Code B64-dekodiert) + `X-Device-Id`.
 *    Unbekannte Uhr → 403 `X-Bridge-Error: code-in-use` + EINE pairing.request
 *    am Admin-Slot (Relay-dedupe im TTL-Fenster) → [WearRelayHost.onConnect-
 *    Denied] + Wiederhol-Welle mit [WearRelayBackoff] (69597a5-Muster).
 * 2. Approve DURCH das Handy (Handy-Slot-Verband) → nächster Connect enrolled:
 *    relay.state-Hallo (eigenes Slot) → `/key_publish {ik_pub, spk_pub,
 *    device_id}` Pubs-only ([L9]) → [WearRelayHost.onEnrolled].
 * 3. E2E je ONLINEEM Agenten: `/key_get` (AgentPrekeyPolicy-Verband) →
 *    [PhoneCryptoPeer.makeHello] → POST `/crypto_hello` (device_id-Bindung,
 *    B2) → `crypto.hello_ack` über die WS → consumeAck-Verify →
 *    [WearRelayHost.onSessionActive] = Tor-Ton; das [L7]-Chat-Gate ist die
 *    CLIENT-seitige Wahrheit [WearRelayLeg.chatReady].
 * 4. Eigen-Modus-Chat: Text → `chat.send.enc` via POST /chat (msg_id leer,
 *    Relay vergibt); Antworten → `chat.event.enc` (WS) → decryptFrame →
 *    [WearRelayHost.onChatReply]. Verlauf: [ChatBackfillRules] B6 — Request je
 *    Connect × Agent (limit 50, D4-Empfehlung) bei leerem Uhren-Verlauf,
 *    Ingest via [WearRelayHost.onChatHistory] (In-Memory, D3).
 * 5. Spool fail-soft: offline/ohne Gate wartet Text im [WearRelaySpoolRules]-
 *    FIFO (Cap 8, Verlust zählt) und flusht nach Gate-Öffnung. W31-R3
 *    Spool-Idempotenz: die Eintrag-id (SPOLANLAGE einmalig erzeugt, IM
 *    Spool-Eintrag lebend) geht je Send-/Flush-/Retry-Welle als Klartext-
 *    Body-Feld `client_msg_id` mit — das Relay verwirft Wiederholungen desselben
 *    Werts still (Genau-Einmal je gespoolter Nachricht über Reconnect-Retries;
 *    alt-Backends ignorieren das Feld → kein Protokoll-Bruch).
 *
 * OFFLINE ehrlich (§7 + D10): Phasen OFFLINE/CONNECTING/LINKED via
 * [WearRelayHost.onPhase] — nie Phantom-„arbeitet“-Zeilen; Wiederverbund
 * ohne Re-Pairing (Registry-Tor überspringt bekannte Geräte, solange der
 * Code steht [L2]; Code-Rotation macht den Plan tot → Re-Provision ersetzt
 * ihn im Vault, der planProvider liest je Runde FRISCH).
 *
 * [L4]-Logcat: der [logSink] trägt NUR Typen/Kurzel/Längen/Sid-Köpfe (Sid wie
 * Handy-Parität `take(8)`); NIE Code/Keys/Hex/Chat-Text (Identity/ct nie).
 *
 * Netz-IO STECKT HINTER [WearRelayWire] (WearTransport-Muster) — JVM-Tests
 * fahren die ganze Maschine mit Fake-Wire auf BlockingQueues (Fasern).
 */

// ── Netz-Seam (alles Socket/HTTP/WS dahinter) ───────────────────────────────

/** EIN Connect-Auftrag am WS-Handshake (Bearer + X-Device-Id). */
data class WearRelayConnectRequest(val wsUrl: String, val deviceId: String, val bearer: String)

/** Ausgänge je WS-Handshake (Tor-Ton-Familie + ehrliche Netz-Ecke). */
sealed class WearRelayConnectOutcome {
    /** 101 — WS steht (Tor passierte im Handshake). */
    object Established : WearRelayConnectOutcome()

    /** Abgewiesen mit Status + X-Bridge-Error-Kurzel (Tor-Ton-Familie). */
    data class Denied(val httpStatus: Int, val bridgeError: String?) : WearRelayConnectOutcome()

    /** Netz-Ecke (Timeout/IO/DNS) — ehrlich OFFLINE, kein Tor-Ton. */
    data class Unreachable(val message: String?) : WearRelayConnectOutcome()
}

/**
 * Netz-Seam des Uhren-Beins (WearTransport-Muster): JVM-Fakes genügen — der
 * echte Adapter (OkHttp: WS + HTTP, PC-Compile-Gate) lebt im selben Paket.
 */
interface WearRelayWire {
    fun connect(request: WearRelayConnectRequest): WearRelayConnectOutcome

    /** Nächstes WS-Frame im slice (null = kein Frame); WS-Ende → isClosed. */
    fun receiveFrame(sliceMs: Long): String?

    /** WS-Frame senden (false = Draht tot — Runde bricht). */
    fun sendFrame(json: String): Boolean

    /** JSON-POST mit Pairing-Bearer → HTTP-Code. */
    fun postJson(path: String, body: String): Int

    /** JSON-GET mit Pairing-Bearer → JsonObject (null = HTTP-/Netz-Fehler). */
    fun getJson(path: String): JsonObject?

    /** WS offen? (Ergänzt receiveFrame — Slice-Ende ≠ Ende des Drahts.) */
    fun isClosed(): Boolean

    /**
     * Ton des zugangenen WS-Close (W30-W14, D2-F2): die W30-W12-Close-Welt
     * (4403 code-in-use · 4404 device-revoked · 4405 device-cap, Quelle
     * [PairingHandshakePolicy.closeCodeTone]) wird am Runden-Tod noch ehrlich
     * gelesen — der Close kann nach dem onOpen in die verlassene Connect-
     * Queue gelaufen sein. null = kein Tor-Ton (generische Netz-Ecke).
     */
    fun lastCloseTone(): String? = null

    fun close()
}

/** Host-Runden: :wear-Kettung (S5-Kettung) + JVM-Tests hängen dran. */
interface WearRelayHost {
    fun onPhase(phase: WearRelayPhase) {}
    fun onConnectDenied(detail: String?) {}
    fun onEnrolled() {}
    fun onSessionActive(agentId: String) {}
    fun onChatReply(agentId: String, text: String, msgId: String?, ts: Long) {}
    fun onChatHistory(agentId: String, entries: List<ChatBackfillRules.BackfillEntry>) {}
    fun onOwnSent(msgId: String, ok: Boolean) {}
    fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {}
}

/**
 * Seam für die :wear-Kettung (S5): die Brücke/Fakes arbeiten gegen Diese
 * schmale Fläche — der echte [WearRelayClient] implementiert sie.
 */
interface WearRelayLeg {
    fun start()
    fun stop()

    /**
     * Text auf die Eigen-Modus-Chat-Schiene. Rückgabe = Ehrlichkeit:
     * SENT = übergeben (POST-Ergebnis kommt via onOwnSent), QUEUED = Spool,
     * REFUSED = nicht angenommen (gestoppt/leer).
     */
    fun sendChatText(text: String): WearRelaySendOutcome

    /**
     * [L7]-Gate-Kopie (CLIENT-seitige Wahrheit!): die Wellen-Caps der Engine
     * lassen notifySessionActive nur EINMAL je Welle zu und sind KEIN
     * Chat-Gate-Spiegel; dies hier ist der echte Zustand.
     */
    fun chatReady(): Boolean

    /** Spool-Verband für die Ehrlichkeits-Zeile. */
    fun pendingCount(): Int

    fun phaseView(): WearRelayPhase
}

// ── Die Client-Maschine ─────────────────────────────────────────────────────

class WearRelayClient(
    private val wire: WearRelayWire,
    private val host: WearRelayHost,
    /** Plan je Connect-Runde FRISCH (Vault/Engine) — null = kein Eigen-Modus. */
    private val planProvider: () -> WearRelayPlan?,
    /** Identity (privat+pub) — Heap-only, nie geloggt/über den Draht ([L9]). */
    private val identityProvider: () -> WearRelayIdentity?,
    /** Testbare Uhr (ms). */
    private val clockNow: () -> Long = System::currentTimeMillis,
    /** Testbare Pause (Backoff/Idle). */
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    /** X25519-EK/RA-Quelle — Fake im JVM-Test. */
    private val keyGen: () -> CryptoEngine.X25519KeyPair = { CryptoEngine.x25519Generate() },
    /** [L4]: Nur Typen/Kurzel/Längen — der Aufrufer (S5-Brücke) umschlägt. */
    private val logSink: (String) -> Unit = {},
) : WearRelayLeg {

    companion object {
        /** WS-Empfangs-Slice (ms) — Pausen lassen dues (Retries) laufen. */
        const val RECEIVE_SLICE_MS = 700L

        /** Wartezeit auf den relay.state-Hallo je Connect (ms). */
        const val HELLO_TIMEOUT_MS = 6_000L

        /**
         * Frist eines ausstehenden hello (ms) — verlorener hello_ack (POST
         * ok, Antwort unterwegs tot) räumt [pendingHello] in [tickDues] ab
         * statt den Agenten dauerhaft zu sperren (H-3 Welle 12).
         */
        const val PENDING_HELLO_STALE_MS = 15_000L

        /**
         * Scheibengröße der stop-schonenden Pausen (Jäger3 F8): Backoff bis
         * 5 s und Idle-Takt 2 s laufen in ≤200-ms-Scheiben — stop() schneidet
         * je Scheibe statt hinter einem Ganz-Schmarrn bis 5 s zu warten.
         */
        const val PAUSE_SLICE_MS = 200L

        /** J5-Nachstellung: max geparkte chat.event.enc vor dem hello_ack. */
        const val J5_CACHE_MAX = 4

        /** Backfill-K der Uhr (D4, Rahmen ≤ [ChatBackfillRules.BACKFILL_K]). */
        const val BACKFILL_LIMIT = 50

        /** Idle-Takt ohne Plan (kein Eigen-Modus) — bewusst träge. */
        const val IDLE_POLL_MS = 2_000L

        const val FRAME_RELAY_STATE = "relay.state"
        const val FRAME_HELLO_ACK = "crypto.hello_ack"
        const val FRAME_SESSION_RESET = "crypto.session_reset"
        const val FRAME_CHAT_EVENT_ENC = "chat.event.enc"
        const val FRAME_CHAT_BACKFILL_ENC = "chat.backfill.enc"
    }

    /** Hello-Verbindungen in Flugbahn: Agent + Peer + GEBURTSZEIT (H-3-Frist). */
    private class PendingHello(val agentId: String, val peer: PhoneCryptoPeer, val bornAt: Long)

    private class AgentPresence(val agentId: String, val online: Boolean, val sessionActiveOwn: Boolean)

    // ── Zustand ──────────────────────────────────────────────────────────────

    @Volatile private var stopped = false
    @Volatile private var running = false
    private var loopThread: Thread? = null

    private val stateLock = Any()
    @Volatile private var phase = WearRelayPhase.OFFLINE
    @Volatile private var gateOpen = false // [L7]

    /** Verifizierte E2E-Sessions (agentId → Peer), Heap-only. */
    private val peers = LinkedHashMap<String, PhoneCryptoPeer>()

    /** Hello-Runden in Flugbahn (session_id → Agent+Peer+Geburtszeit). */
    private val pendingHello = LinkedHashMap<String, PendingHello>()

    /** Agenten-Lage aus relay.state (Empfangs-Reihenfolge stabil). */
    private val agentPresence = LinkedHashMap<String, AgentPresence>()

    /** Spool fail-soft ((msgId, text)) + Verlust-Zähler. */
    private val spool = ArrayList<Pair<String, String>>()
    @Volatile private var droppedTotal = 0

    private val prekeyFailures = HashMap<String, Int>()
    private val helloAckFailures = HashMap<String, Int>()
    private val nextHelloAt = HashMap<String, Long>()

    /** Je Connect × Agent GENAU EIN Backfill-Request (B5-Gate). */
    private val backfillRequested = HashSet<String>()

    /** Uhren-Verlauf-Welt: Agent mit bekanntem Verlauf/Roundtrip → kein Request. */
    private val historyKnown = HashSet<String>()

    private val j5Cache = ArrayDeque<JsonObject>()

    /** J5-Verdräng-Ehrlichkeit (Jäger2 NIEDRIG): Park-Verlust zählen, nie still. */
    private var j5DropTotal = 0

    private var msgSeq = 0

    /** Senden/Flush serialisiert auf EINEM Daemon-Executor (FIFO-Verband). */
    private val sender: java.util.concurrent.Executor? = runCatching {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "wear-relay-send").apply { isDaemon = true }
        }
    }.getOrNull()

    private fun executorRun(block: () -> Unit) {
        val exec = sender
        if (exec == null) block()
        else runCatching { exec.execute(block) }.onFailure { block() }
    }

    // ── WearRelayLeg (S5-Seam) ───────────────────────────────────────────────

    override fun start() {
        synchronized(stateLock) {
            if (running || stopped) return
            running = true
        }
        val thread = Thread({ runLoop() }, "wear-relay")
        loopThread = thread
        thread.isDaemon = true
        thread.start()
        logSink("uhren-relay-bein start (runden-takt)")
    }

    override fun stop() {
        synchronized(stateLock) {
            if (!running) return
            stopped = true
            running = false
        }
        runCatching { wire.close() }
        (sender as? java.util.concurrent.ExecutorService)?.let { svc ->
            runCatching { svc.shutdown() }
            runCatching { svc.awaitTermination(2, TimeUnit.SECONDS) }
            runCatching { svc.shutdownNow() }
        }
        loopThread?.takeIf { it !== Thread.currentThread() }?.join(1500)
        loopThread = null
        runCatching { wire.close() }
        synchronized(stateLock) {
            gateOpen = false
            peers.clear()
            pendingHello.clear()
            j5Cache.clear()
            phase = WearRelayPhase.OFFLINE
            host.onPhase(WearRelayPhase.OFFLINE)
        }
    }

    override fun chatReady(): Boolean = synchronized(stateLock) { gateOpen && phase == WearRelayPhase.LINKED }

    override fun pendingCount(): Int = synchronized(stateLock) { spool.size }

    override fun phaseView(): WearRelayPhase = synchronized(stateLock) { phase }

    override fun sendChatText(text: String): WearRelaySendOutcome {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || stopped) {
            return WearRelaySendOutcome(nextMsgId(), WearRelaySendResult.REFUSED)
        }
        val id = nextMsgId()
        var queued = false
        synchronized(stateLock) {
            if (!chatReady()) {
                if (!running) return WearRelaySendOutcome(id, WearRelaySendResult.REFUSED)
                spoolAppend(id, trimmed)
                queued = true
            }
        }
        if (queued) {
            logSink("chat text gespoolt (offline/ohne e2e): id_len=${id.length} spool=${pendingCount()}")
            return WearRelaySendOutcome(id, WearRelaySendResult.QUEUED)
        }
        executorRun { postChatText(id, trimmed) }
        return WearRelaySendOutcome(id, WearRelaySendResult.SENT)
    }

    // ── Runden-Loop (Auto-Reconnect, 69597a5-Muster) ─────────────────────────

    private fun runLoop() {
        try {
            runLoopBody()
        } catch (e: Throwable) {
            // Die Maschine stirbt NIE still: Crash-Ecke → [L4]-Zeile + OFFLINE.
            // Und sie stirbt NICHT als ZOMBIE (Jäger4 F2): stopped/running
            // endgültig zu — kein Senden mehr (sendChatText → REFUSED), Tor-
            // Verband geräumt; nur ein frisches Bein (legFactory) heilt.
            stopped = true
            running = false
            runCatching { wire.close() }
            synchronized(stateLock) {
                gateOpen = false
                peers.clear()
                pendingHello.clear()
                j5Cache.clear()
            }
            logSink("loop-crash: ${e.javaClass.simpleName}")
            syncPhase(WearRelayPhase.OFFLINE)
        }
    }

    private fun runLoopBody() {
        var attempt = 0
        while (!stopped) {
            val plan = planProvider()
            if (plan == null) {
                // Kein Eigen-Modus-Plan (cfg fehlt/Modus Mitgleit): träge idle.
                syncPhase(WearRelayPhase.OFFLINE)
                pause(IDLE_POLL_MS)
                continue
            }
            if (attempt > 0) pause(WearRelayBackoff.backoffMs(attempt - 1))
            if (stopped) break
            syncPhase(WearRelayPhase.CONNECTING)
            val stood = connectRound(plan)
            if (stopped) break
            attempt = if (stood) 0 else attempt + 1
        }
        syncPhase(WearRelayPhase.OFFLINE)
    }

    /**
     * Stop-schonende Pause (Jäger3 F8): Backoff/Idle in [PAUSE_SLICE_MS]-
     * Scheiben mit stop()-Prüfung je Scheibe — nach stop() lebt der Rest-
     * Faden KEINE Ganz-Pause weiter (join(1500) trifft zuverlässig zu).
     */
    private fun pause(ms: Long) {
        var waited = 0L
        while (!stopped) {
            val remaining = ms - waited
            if (remaining <= 0) return
            val slice = if (remaining > PAUSE_SLICE_MS) PAUSE_SLICE_MS else remaining
            sleeper(slice)
            waited += slice
        }
    }

    /** EINE Connect-Runde. Rückgabe: Runde stand (WS lebend). */
    private fun connectRound(plan: WearRelayPlan): Boolean {
        val identity = identityProvider() ?: run {
            logSink("identity fehlt (fail-closed) — runde bricht")
            syncPhase(WearRelayPhase.OFFLINE)
            return false
        }
        val links = WearRelayUrlRules.build(plan.relayUrl) ?: run {
            logSink("relay-url unlesbar — runde bricht")
            syncPhase(WearRelayPhase.OFFLINE)
            return false
        }
        val bearer = WearRelayCodeRules.bearerFrom(plan.pairingCodeB64) ?: run {
            logSink("code unlesbar (b64) — runde bricht")
            syncPhase(WearRelayPhase.OFFLINE)
            return false
        }
        return when (val outcome = wire.connect(
            WearRelayConnectRequest(links.wsUrl, plan.deviceId, bearer),
        )) {
            is WearRelayConnectOutcome.Denied -> {
                // Tor-Ton: Kurzel als Detail (Engine-Caps senden je Welle einmal).
                logSink("connect abgewiesen: status=${outcome.httpStatus} detail=${outcome.bridgeError ?: "-"}")
                syncPhase(WearRelayPhase.OFFLINE)
                host.onConnectDenied(outcome.bridgeError)
                false
            }
            is WearRelayConnectOutcome.Unreachable -> {
                logSink("relais unerreichbar (netz)")
                syncPhase(WearRelayPhase.OFFLINE)
                false
            }
            WearRelayConnectOutcome.Established -> serveSession(plan, identity)
        }
    }

    /** Verbundene Session: Hallo → Enroll → E2E → Chat-Verbrauch bis Bruch. */
    private fun serveSession(plan: WearRelayPlan, identity: WearRelayIdentity): Boolean {
        roundPlan = plan
        try {
            return serveSessionInner(identity)
        } finally {
            roundPlan = null
        }
    }

    private fun serveSessionInner(identity: WearRelayIdentity): Boolean {
        // relay.state-Hallo je Connect zuerst (Relay-Verband); tolerant bis 4
        // Frames scannen, Zwischen-Frames parken (Spool-Reihenfolge-Weisheit).
        var hello: JsonObject? = null
        val parked = ArrayList<JsonObject>()
        var scans = 0
        while (scans < 4 && !stopped) {
            val raw = wire.receiveFrame(HELLO_TIMEOUT_MS) ?: break
            scans++
            val obj = parseObject(raw) ?: continue
            if (strOf(obj, "type") == FRAME_RELAY_STATE) {
                hello = obj
                break
            }
            parked.add(obj)
        }
        if (hello == null) {
            // W30-W14 (D2-F2): der Close-Ton der W30-W12-Familie (4403/4404/
            // 4405 am Race-Slot) kann NACH dem onOpen in die verlassene
            // Connect-Queue gelaufen sein — die Runde stirbt dann am fehlen-
            // den Hallo, aber der Tor-Ton ist noch ehrlich ablesbar (Wire
            // bewahrt die Kurzel je Runde auf). Kurzel → onConnectDenied wie
            // am 403-Kanal; ohne Ton bleibt die generische Netz-Ecke.
            val kickTone = wire.lastCloseTone()
            if (kickTone != null) {
                logSink("connect-kick am draht: ton=$kickTone — runde bricht")
                host.onConnectDenied(kickTone)
            } else {
                logSink("kein relay.state-hallo je connect — runde bricht")
            }
            runCatching { wire.close() }
            syncPhase(WearRelayPhase.OFFLINE)
            return false
        }
        syncPhase(WearRelayPhase.LINKED)
        // [L9]/Beweis #7: key_publish = Pubs-only (privates Material bleibt).
        publishKeys(identity)
        // Tor-Draht je Welle: enrolled EINMAL (Caps der Engine filtern).
        host.onEnrolled()
        applyRelayState(hello, reconcileSessions = true)
        // Runden-Startstände:
        synchronized(stateLock) {
            backfillRequested.clear()
            j5Cache.clear()
        }
        // Erste Handshakes der onlineen Agenten:
        for (agent in currentOnlineAgents()) startHandshake(agent)
        for (frame in parked) dispatchFrame(frame)
        // Chat-Verbrauch bis Bruch:
        while (!stopped) {
            val raw = wire.receiveFrame(RECEIVE_SLICE_MS)
            if (raw != null) dispatchFrame(parseObject(raw))
            if (wire.isClosed()) break
            if (stopped) break
            tickDues()
            if (wire.isClosed()) break
        }
        runCatching { wire.close() }
        synchronized(stateLock) { gateOpen = false }
        syncPhase(WearRelayPhase.OFFLINE)
        logSink("ws zu — runde stand (reconnect-welle weiter)")
        return true
    }

    private fun publishKeys(identity: WearRelayIdentity) {
        val body = JsonObject().apply {
            addProperty("ik_pub", identity.idPubHex)
            addProperty("spk_pub", identity.spkPubHex)
            addProperty("device_id", planDeviceId())
        }
        val code = wire.postJson("/key_publish", body.toString())
        if (code in 200..299) logSink("key_publish ok (pubs-only)")
        else logSink("key_publish http=$code (fail-soft — pubs reisen im hello weiter)")
    }

    private var roundPlan: WearRelayPlan? = null

    private fun planDeviceId(): String = roundPlan?.deviceId ?: ""

    // ── relay.state (Agenten-Lage) ───────────────────────────────────────────

    private fun applyRelayState(obj: JsonObject, reconcileSessions: Boolean) {
        val agents = obj.get("agents")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val fresh = LinkedHashMap<String, AgentPresence>()
        for (item in agents) {
            val a = item as? JsonObject ?: continue
            val agentId = strOf(a, "agent_id") ?: continue
            val online = boolOf(a, "online")
            val own = boolOf(a, "session_active_own")
            fresh[agentId] = AgentPresence(agentId, online, own)
        }
        val changedSet: Boolean
        synchronized(stateLock) {
            changedSet = fresh.keys != agentPresence.keys
            agentPresence.clear()
            agentPresence.putAll(fresh)
            if (changedSet || reconcileSessions) {
                // Budgets je FRISCHER Runde neu (ehrliche Verfügbarkeit) — aber
                // AUCH mid-Runde bei JEDEM relay.state-Broadcast mit geändertem
                // Agenten-Set (`changedSet`): Enroll/Abmeldung eines Agenten
                // entriegelt alle Budgets wieder (D1-F6-Wahrheit; der Sturm
                // bleibt pro Ereignis auf max. Policy-Versuche + Backoff
                // eingedeckt). H-3: JEDES Budget der Maschine, helloAckFailures
                // inklusive.
                prekeyFailures.clear()
                helloAckFailures.clear()
                nextHelloAt.clear()
            }
            if (reconcileSessions) {
                // Server-Wahrheit (own-Feld) gewinnt je CONNECT: lokale aktive
                // Session ohne serverseitige Bestätigung räumen (Relay-Restart).
                val dead = peers.keys.filter { id ->
                    val p = fresh[id]
                    p == null || p.sessionActiveOwn.not() || p.online.not()
                }
                for (a in dead) {
                    peers.remove(a)
                    historyKnown.remove(a)
                    gateOpen = peers.isNotEmpty()
                    logSink("session laut server-wahrheit weg (agent=${a.take(16)}) — re-handshake")
                }
            }
        }
        for ((agent, p) in fresh) {
            if (p.online && needsHello(agent)) startHandshake(agent)
        }
    }

    private fun currentOnlineAgents(): List<String> = synchronized(stateLock) {
        agentPresence.filterValues { it.online }.keys.toList()
    }

    // ── E2E-Handshake je Agent ───────────────────────────────────────────────

    private fun needsHello(agent: String): Boolean = synchronized(stateLock) {
        val presence = agentPresence[agent] ?: return false
        if (!presence.online) return false
        // Lokale verifizierte Session = EIGENE (ack-geprüfte) Wahrheit der
        // Runde; die serverseitige own-Wahrheit wird je CONNECT abgeglichen
        // (reconcileSessions) — ein relay.state-Broadcast danach reißt die
        // frisch ack-geprüfte Session nicht mehr an.
        val peer = peers[agent]
        if (peer?.isActive(clockNow()) == true) return false
        if (pendingHello.values.any { it.agentId == agent }) return false
        val budget = prekeyFailures[agent] ?: 0
        if (budget >= AgentPrekeyPolicy.MAX_ATTEMPTS) return false
        val ackFails = helloAckFailures[agent] ?: 0
        if (ackFails > HelloAckFailurePolicy.MAX_RETRIES) return false
        val due = nextHelloAt[agent] ?: 0
        return clockNow() >= due
    }

    private fun startHandshake(agent: String) {
        if (stopped || wire.isClosed()) return
        if (!needsHello(agent)) return
        val identity = identityProvider() ?: run {
            logSink("identity fehlt (fail-closed) — kein handshake")
            return
        }
        val agentKeyJson = wire.getJson("/key_get?agent_id=${
            URLEncoder.encode(agent, Charsets.UTF_8)
        }")
        when (val keys = AgentPrekeyPolicy.classify(agentKeyJson)) {
            is AgentPrekeyPolicy.KeyGetResult.Ok -> {
                synchronized(stateLock) { prekeyFailures.remove(agent) }
                val sessionId = "fb-" + CryptoEngine.hex(CryptoEngine.secureRandomBytes(8))
                val chatId = "chat-" + CryptoEngine.hex(CryptoEngine.secureRandomBytes(6))
                val peer = PhoneCryptoPeer(
                    agentId = agent,
                    agentIkPubHex = keys.ikPub,
                    agentSpkPubHex = keys.spkPub,
                    identityIk = CryptoEngine.X25519KeyPair(identity.idPrivRaw, CryptoEngine.fromHex(identity.idPubHex)),
                    identitySpk = CryptoEngine.X25519KeyPair(identity.spkPrivRaw, CryptoEngine.fromHex(identity.spkPubHex)),
                    keyGen = keyGen,
                )
                val hello = peer.makeHello(sessionId, chatId, deviceId = planDeviceId())
                synchronized(stateLock) {
                    pendingHello[sessionId] = PendingHello(agent, peer, clockNow())
                }
                val code = wire.postJson("/crypto_hello", hello.toString())
                if (code in 200..299) {
                    logSink("crypto_hello gesendet: sid=${sessionId.take(8)} agent=${agent.take(16)}")
                } else {
                    synchronized(stateLock) { pendingHello.remove(sessionId) }
                    logSink("crypto_hello http=$code (agent=${agent.take(16)}) — kein e2e diese runde")
                    scheduleHelloRetry(agent)
                }
            }
            is AgentPrekeyPolicy.KeyGetResult.MissingPrekey -> {
                val fails = synchronized(stateLock) {
                    (prekeyFailures[agent] ?: 0) + 1
                }.also { f -> synchronized(stateLock) { prekeyFailures[agent] = f } }
                if (AgentPrekeyPolicy.shouldRetry(fails)) {
                    logSink("prekey fehlt (agent=${agent.take(16)}) versuch=$fails — retry mit abstand")
                    scheduleHelloRetry(agent)
                } else {
                    logSink("prekey nach $fails versuchen leer (agent=${agent.take(16)}) — kein e2e, ehrlich warten")
                }
            }
        }
    }

    private fun scheduleHelloRetry(agent: String) {
        synchronized(stateLock) {
            nextHelloAt[agent] = clockNow() +
                AgentPrekeyPolicy.RETRY_BACKOFF_MS * ((prekeyFailures[agent] ?: 0).coerceAtLeast(1))
        }
    }

    private fun tickDues() {
        if (stopped || wire.isClosed()) return
        for (agent in currentOnlineAgents()) {
            if (needsHello(agent)) startHandshake(agent)
        }
        sweepStalePendingHellos()
        // Spool-Re-Trigger bei lebender Session (Jäger4 F3): ein POST-Blip
        // (non-2xx) hängt die Zeilen sonst bis zum NÄCHSTEN hello_ack — das
        // Tick-Gerüst übernimmt die Flush-Schiene periodisch (≤700 ms-Zug).
        if (synchronized(stateLock) { spool.isNotEmpty() }) flushSpool()
    }

    /**
     * H-3 (Welle 12): Lost-ack-Räumen — ein [PendingHello] ohne eingehenden
     * hello_ack verliert seine Tor-Wirkung nach [PENDING_HELLO_STALE_MS]; der
     * Fail zählt Ehrlich in [helloAckFailures] (Policy-Parität: Retry 1–2,
     * danach ehrliches Warten bis zur FRISCHEN Runde mit Budget-Reset).
     */
    private fun sweepStalePendingHellos() {
        val staleAgents = synchronized(stateLock) {
            val now = clockNow()
            val out = ArrayList<String>()
            val it = pendingHello.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (now - e.value.bornAt >= PENDING_HELLO_STALE_MS) {
                    out.add(e.value.agentId)
                    it.remove()
                }
            }
            out
        }
        if (staleAgents.isEmpty()) return
        for (agent in staleAgents) {
            val fails = synchronized(stateLock) {
                (helloAckFailures[agent] ?: 0) + 1
            }.also { f -> synchronized(stateLock) { helloAckFailures[agent] = f } }
            if (HelloAckFailurePolicy.shouldRetry(fails)) {
                logSink("hello_ack frist-abgelaufen (agent=${agent.take(16)}) versuch=$fails — neu-handshake")
                synchronized(stateLock) { nextHelloAt.remove(agent) }
                startHandshake(agent)
            } else {
                logSink("hello_ack endgültig ausgeblieben (frist, agent=${agent.take(16)}) — wartet auf frische runde")
            }
        }
    }

    // ── Frames je Typ ────────────────────────────────────────────────────────

    private fun dispatchFrame(obj: JsonObject?) {
        obj ?: return
        when (val type = strOf(obj, "type")) {
            FRAME_RELAY_STATE -> applyRelayState(obj, reconcileSessions = false)
            FRAME_HELLO_ACK -> handleHelloAck(obj)
            FRAME_CHAT_EVENT_ENC -> handleChatEventEnc(obj)
            FRAME_CHAT_BACKFILL_ENC -> handleChatBackfillEnc(obj)
            FRAME_SESSION_RESET -> handleSessionReset(obj)
            else -> {
                // Log-Injection-Schutz (Jäger1 F5): der Typ kommt vom Draht —
                // NUR Vertrags-Zeichen und Kurzlänge in die Zeile.
                val safe = type.orEmpty().filter { it.isLetterOrDigit() || it in "._-" }
                    .take(32).ifBlank { "?" }
                logSink("frame verworfen (unbekannt am uhren-bein): type=$safe")
            }
        }
    }

    private fun handleHelloAck(obj: JsonObject) {
        val sessionId = strOf(obj, "session_id") ?: run {
            logSink("hello_ack ohne session_id — verworfen")
            return
        }
        val pending = synchronized(stateLock) { pendingHello.remove(sessionId) } ?: run {
            logSink("hello_ack ohne pending session: sid=${sessionId.take(8)} — verworfen")
            return
        }
        try {
            pending.peer.consumeAck(obj)
        } catch (e: Exception) {
            val fails = synchronized(stateLock) {
                (helloAckFailures[pending.agentId] ?: 0) + 1
            }.also { f -> synchronized(stateLock) { helloAckFailures[pending.agentId] = f } }
            if (HelloAckFailurePolicy.shouldRetry(fails)) {
                logSink("hello_ack-verify fehlgeschlagen (agent=${pending.agentId.take(16)}) versuch=$fails — neu-handshake")
                synchronized(stateLock) { nextHelloAt.remove(pending.agentId) }
                startHandshake(pending.agentId)
            } else {
                logSink("hello_ack-verify endgültig fehlgeschlagen (agent=${pending.agentId.take(16)}) — session bleibt zu")
            }
            return
        }
        synchronized(stateLock) {
            peers[pending.agentId] = pending.peer
            helloAckFailures.remove(pending.agentId)
            gateOpen = true
        }
        host.onSessionActive(pending.agentId)
        replayJ5Cache(pending.agentId)
        maybeRequestBackfill(pending.agentId)
        flushSpool()
    }

    /** J5-Parität: geparkte Frames des verifizierten Agenten NACH dem Ack. */
    private fun replayJ5Cache(agentId: String) {
        val replayed = ArrayList<JsonObject>()
        synchronized(stateLock) {
            val it = j5Cache.iterator()
            while (it.hasNext()) {
                val frame = it.next()
                if (strOf(frame, "agent_id") == agentId) {
                    replayed.add(frame)
                    it.remove()
                }
            }
        }
        for (frame in replayed) handleChatEventEnc(frame)
    }

    private fun handleChatEventEnc(obj: JsonObject) {
        val agentId = strOf(obj, "agent_id") ?: return
        val peer = synchronized(stateLock) { peers[agentId] }
        if (peer == null) {
            val inFlight = synchronized(stateLock) {
                pendingHello.values.any { it.agentId == agentId }
            }
            if (inFlight) {
                synchronized(stateLock) {
                    if (j5Cache.size >= J5_CACHE_MAX) {
                        j5Cache.removeFirst()
                        j5DropTotal++
                    }
                    j5Cache.add(obj)
                }
                logSink(
                    "chat.event.enc vor hello_ack — nachstellung geparkt (agent=${agentId.take(16)})" +
                        (if (j5DropTotal > 0) " drop_gesamt=$j5DropTotal" else ""),
                )
            } else {
                logSink("chat.event.enc ohne e2e-session verworfen (agent=${agentId.take(16)})")
            }
            return
        }
        val payload = try {
            peer.decryptFrame(obj)
        } catch (e: Exception) {
            // [L4]: NIE Inhalt/ct — nur Kurzel + Agenten-Köpfe.
            logSink("chat.event.enc entschlüsselung fehlgeschlagen (agent=${agentId.take(16)}) — verworfen")
            return
        }
        if (peer.hasRotateHint(obj)) {
            logSink("rotate-hinweis (hdr.rot) — frischer handshake (agent=${agentId.take(16)})")
            synchronized(stateLock) { peers.remove(agentId) }
            synchronized(stateLock) { nextHelloAt.remove(agentId) }
            startHandshake(agentId)
            return
        }
        val text = strOf(payload, "text")
        if (text.isNullOrBlank()) return
        val msgId = strOf(payload, "msg_id")
        val ts = (payload.get("ts") as? com.google.gson.JsonPrimitive)?.takeIf { it.isNumber }?.asLong ?: clockNow()
        synchronized(stateLock) { historyKnown.add(agentId) }
        host.onChatReply(agentId, text, msgId, ts)
    }

    private fun handleChatBackfillEnc(obj: JsonObject) {
        val agentId = strOf(obj, "agent_id") ?: return
        val peer = synchronized(stateLock) { peers[agentId] } ?: run {
            logSink("chat.backfill.enc ohne e2e-session verworfen (agent=${agentId.take(16)})")
            return
        }
        val payload = try {
            peer.decryptFrame(obj)
        } catch (e: Exception) {
            logSink("chat.backfill.enc entschlüsselung fehlgeschlagen (agent=${agentId.take(16)}) — verworfen")
            return
        }
        val entries = ChatBackfillRules.parseEntries(payload, clockNow())
        if (entries == null) {
            logSink("chat.backfill.enc ohne batch-feld verworfen (agent=${agentId.take(16)})")
            return
        }
        synchronized(stateLock) { historyKnown.add(agentId) }
        host.onChatHistory(agentId, entries)
    }

    private fun handleSessionReset(obj: JsonObject) {
        val sessionId = strOf(obj, "session_id")
        val agentId = strOf(obj, "agent_id")
        val targetKey = synchronized(stateLock) {
            peers.entries.firstOrNull {
                (sessionId != null && it.value.sessionId == sessionId) || it.key == agentId
            }?.key
        } ?: return
        synchronized(stateLock) {
            peers.remove(targetKey)
            historyKnown.remove(targetKey)
            gateOpen = peers.isNotEmpty()
        }
        logSink("crypto.session_reset (agent=${targetKey.take(16)}) — frischer handshake")
        synchronized(stateLock) { nextHelloAt.remove(targetKey) }
        startHandshake(targetKey)
    }

    // ── B6: Backfill je Connect × Agent (ids-only, [L7]-gebunden) ────────────

    private fun maybeRequestBackfill(agentId: String) {
        val already = synchronized(stateLock) {
            agentId in backfillRequested || agentId in historyKnown
        }
        if (already) return
        val chatId = synchronized(stateLock) { peers[agentId] }?.chatId ?: return
        val frame = ChatBackfillRules.requestFrame(chatId, BACKFILL_LIMIT) ?: return
        if (!wire.sendFrame(frame.toString())) {
            logSink("backfill_request nicht sendbar (agent=${agentId.take(16)}) — reconnect liefert")
            return
        }
        synchronized(stateLock) { backfillRequested.add(agentId) }
        logSink("backfill_request gesendet: agent=${agentId.take(16)} limit=$BACKFILL_LIMIT")
    }

    // ── Chat-Ausgabewelt ([L7]-Gate + Spool fail-soft) ───────────────────────

    private fun nextMsgId(): String {
        var seq: Int
        synchronized(stateLock) { msgSeq++; seq = msgSeq }
        return "w${clockNow()}-$seq"
    }

    /** POST /chat des verschlüsselten Sendeframes (Executor). */
    private fun postChatText(msgId: String, text: String) {
        if (stopped) return
        val peer = synchronized(stateLock) {
            peers.entries.firstOrNull { it.value.isActive(clockNow()) }?.value
        } ?: run {
            respool(msgId, text)
            return
        }
        val code = encryptAndPost(msgId, text, peer)
        if (code in 200..299) {
            logSink("chat.send.enc übermitten: http=$code agent=${peer.agentId.take(16)}")
            host.onOwnSent(msgId, true)
        } else {
            logSink("chat send http=$code — spool weiter (fail-soft)")
            respool(msgId, text)
        }
    }

    private fun respool(msgId: String, text: String) {
        spoolAppend(msgId, text)
    }

    /**
     * Spool-Zug EINVERBAND (Jäger4 F6): Cap-Überlauf wirft den ÄLTESTEN —
     * der verlorene Zug wird NICHT still: [WearOwnChatStore].markOwnSent
     * bekommt onOwnSent(ältesteId, false) (KDoc-Verband „failed = REFUSED/
     * dropt"), die Bubble bricht von queued auf failed statt ewig zu hängen.
     */
    private fun spoolAppend(id: String, text: String) {
        synchronized(stateLock) {
            val evicted = if (spool.size >= WearRelaySpoolRules.SPOOL_CAP) {
                spool.firstOrNull()?.first
            } else {
                null
            }
            val st = WearRelaySpoolRules.append(spool, id, text, droppedTotal)
            spool.clear()
            spool.addAll(st.pending)
            droppedTotal = st.droppedTotal
            host.onSpoolChanged(spool.size, droppedTotal)
            if (evicted != null) host.onOwnSent(evicted, false)
        }
    }

    /** Spool flush (nach Gate-Öffnung) — auf dem Send-Executor (FIFO). */
    private fun flushSpool() {
        executorRun {
            while (true) {
                if (stopped) return@executorRun
                val next = synchronized(stateLock) { spool.firstOrNull() } ?: return@executorRun
                val peer = synchronized(stateLock) {
                    peers.entries.firstOrNull { it.value.isActive(clockNow()) }?.value
                } ?: return@executorRun
                // Paar abräumen (POST entscheidet final; Nicht-2xx → zurück).
                synchronized(stateLock) { if (spool.isNotEmpty()) spool.removeAt(0) }
                // W31-R3: next.first = die Spool-Eintrag-id — je Retry DESSELBEN
                // Eintrags unverändert als client_msg_id am Draht.
                val code = encryptAndPost(next.first, next.second, peer)
                if (code in 200..299) {
                    logSink("spool geflusht: http=$code id_len=${next.first.length}")
                    host.onOwnSent(next.first, true)
                } else {
                    logSink("spool-flush http=$code — zurück in den spool")
                    respool(next.first, next.second)
                    // Nicht-Draht-Grund (keine Session mehr): schlafen lassen —
                    // der naächste ack/flush-Runde übernimmt.
                    return@executorRun
                }
            }
        }
    }

    /**
     * chat.send.enc verschlüsseln + POST /chat (Handy-Parität: msg_id leer,
     * Relay vergibt; hdr/nonce/ct/ts aus dem Frame). W31-R3 Spool-Idempotenz:
     * der Body trägt ZUSÄTZLICH `client_msg_id` = die Spool-Eintrag-id (bei
     * der Anlage EINMAL erzeugt, je Retry DESSELBEN Eintrags unverändert) —
     * das Relay kann ct nie lesen, deshalb als Klartext-Feld AM DRAHT (nicht
     * im ct); Alte Uhren senden das Feld nicht, alte Backends ignorieren es
     * (beide Richtungen abwärtskompatibel). Rückgabe = HTTP-Code,
     * -1 = Encrypt-Kette ohne Session (Rücksicht auf Spool).
     */
    private fun encryptAndPost(msgId: String, text: String, peer: PhoneCryptoPeer): Int {
        val chatId = peer.chatId ?: return -1
        val frame = try {
            peer.encryptFrame("chat.send.enc", chatId, mapOf("msg_id" to "", "text" to text))
        } catch (e: Exception) {
            logSink("chat-send-encrypt fehlgeschlagen (agent=${peer.agentId.take(16)})")
            return -1
        }
        val body = JsonObject().apply {
            addProperty("agent_id", peer.agentId)
            addProperty("chat_id", chatId)
            addProperty("session_id", frame.get("session_id").asString)
            add("hdr", frame.get("hdr"))
            addProperty("nonce", frame.get("nonce").asString)
            addProperty("ct", frame.get("ct").asString)
            addProperty("ts", frame.get("ts").asLong)
            addProperty("client_msg_id", msgId)
        }
        return wire.postJson("/chat", body.toString())
    }

    // ── Kleinwerk ────────────────────────────────────────────────────────────

    /** Gson-Primitive-Reader (Parität Handy-RelayClient stringOf/boolOf). */
    private fun strOf(obj: JsonObject, field: String): String? = runCatching {
        obj.get(field)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun boolOf(obj: JsonObject, field: String): Boolean = runCatching {
        obj.get(field)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
    }.getOrDefault(false)

    private fun parseObject(json: String?): JsonObject? {
        if (json.isNullOrBlank()) return null
        return try {
            JsonParser.parseString(json) as? JsonObject
        } catch (e: Exception) {
            // [L4]: kein roher Inhalt.
            logSink("frame unlesbar (len=${json.length}) — verworfen")
            null
        }
    }

    private fun syncPhase(newPhase: WearRelayPhase) {
        val changed = synchronized(stateLock) {
            if (phase != newPhase) {
                phase = newPhase
                true
            } else false
        }
        if (changed) host.onPhase(newPhase)
    }
}
