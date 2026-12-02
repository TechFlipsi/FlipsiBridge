package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * W30 M2-L2 (S4): ECHTER Netz-Adapter des Uhren-Relay-Beins — OkHttp 4.12
 * (Repo-Linie aus :core wie der Handy-RelayClient, Beweis :app/RelayClient.kt
 * + core/build.gradle.kts okhttp-Literal):
 * - WS-Handshake `Bearer <code>` + `X-Device-Id` (HEADER_DEVICE_ID-Parität
 *   PairingHandshakePolicy); [L1]: KEIN X-Pairing-Password-Header am Uhr-Bein.
 *   OkHttp-Laufzeit ist async → der Wire wartet auf onOpen/onFailure
 *   (Fenster 15 s) und übersetzt synchron auf [WearRelayConnectOutcome]:
 *   101 → Established; 4xx/5xx → Denied(status, X-Bridge-Error-Kurzel);
 *   sonst/Zeit → Unreachable (ehrlich, kein Tor-Ton).
 * - HTTP (Pairing-Bearer): POST /key_publish · /crypto_hello · /chat und
 *   GET /key_get — Pflicht-Codes 2xx; /key_get 404 = null (fail-closed,
 *   AgentPrekeyPolicy entscheidet).
 * - WS-Frames: eingehend → Queue (empfangs-seitig bounded fair), senden →
 *   ws.send (false = tot).
 *
 * [L4]: NIEMALS Header-Bearer/Keys/ct-loggt — diese Klasse loggt GAR NICHT.
 */
class WearRelayOkHttpWire(
    private val wsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
    /** Fenster je WS-Handshake (ms). */
    private val handshakeWindowMs: Long = 15_000L,
) : WearRelayWire {

    private companion object {
        /** Scheiben-Takt der Empfangs-Wait-Schleife (stop()-schonend). */
        const val RECEIVE_SLICE_MS = 200L
    }

    private val stateLock = Any()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var bearer: String = ""
    @Volatile private var httpBase: String = ""
    @Volatile private var closed = false

    /**
     * W30-W14 (Jäger-Delta D2-F2): der Ton des ZUGEGANGENEN WS-Close
     * (4403/4404/4405, Race-Slot/Live-Kick). Der Close kann NACH dem onOpen
     * in die verlassene Connect-Queue laufen — die Kurzel wird hier JEDEM
     * Connect-Runde frisch aufbewahrt, damit die Maschine am Runden-Tod noch
     * ehrlich abrufen kann (statt generisch „Netz weg“). null = kein Ton.
     */
    @Volatile private var closeTone: String? = null

    private val incoming = LinkedBlockingQueue<String>()

    override fun connect(request: WearRelayConnectRequest): WearRelayConnectOutcome {
        val base = WearRelayUrlRules.build(fromWsToBase(request.wsUrl))?.httpBase
            ?: request.wsUrl.replace(Regex("^wss?://"), "").let { "http://$it" }.removeSuffix("/ws")
        synchronized(stateLock) {
            bearer = request.bearer
            httpBase = base
            closed = false
            closeTone = null // JEDE Runde frisch — kein Alt-Ton aus der Vor-Runde
        }
        val outcome = LinkedBlockingQueue<WearRelayConnectOutcome>()
        val wsRequest = Request.Builder()
            .url(request.wsUrl)
            .header("Authorization", "Bearer ${request.bearer}")
            .header(PairingHandshakePolicy.HEADER_DEVICE_ID, request.deviceId)
            .build()
        val ws = wsClient.newWebSocket(wsRequest, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                outcome.put(WearRelayConnectOutcome.Established)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!closed) incoming.put(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed = true
                val code = response?.code ?: 0
                outcome.put(
                    if (code >= 400) WearRelayConnectOutcome.Denied(
                        code,
                        response?.header("X-Bridge-Error"),
                    ) else WearRelayConnectOutcome.Unreachable(t?.message),
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                // W30-W14 (D2-F2): die W30-W12-Close-Töne landen NICHT mehr
                // generisch in der Netz-Ecke — der Dreiton-Bund am Race-Slot
                // (4403 code-in-use · 4404 device-revoked · 4405 device-cap)
                // reist als Kurzel in der Denied-Welt (Parität zum 403-Kanal),
                // alles andere bleibt ehrlich Unreachable.
                val tone = PairingHandshakePolicy.closeCodeTone(code)
                if (tone != null) {
                    synchronized(stateLock) { closeTone = tone }
                    outcome.put(WearRelayConnectOutcome.Denied(code, tone))
                } else {
                    outcome.put(WearRelayConnectOutcome.Unreachable("ws closed: $code"))
                }
            }
        })
        synchronized(stateLock) { webSocket = ws }
        val answered = outcome.poll(handshakeWindowMs, TimeUnit.MILLISECONDS)
        if (answered == null) {
            // Zombie-Schutz (Jäger3 F3): niemals beantworteter Handshake — der
            // Socket stirbt HIER (cancel), sonst leakt er auf der Uhr und faltet
            // später onOpen/frames in die NÄCHSTE Runde (closed=false-Schwinde).
            closed = true
            synchronized(stateLock) { if (webSocket === ws) webSocket = null }
            runCatching { ws.cancel() }
            return WearRelayConnectOutcome.Unreachable("handshake-fenster abgelaufen")
        }
        return answered
    }

    /**
     * Empfangs-Scheibe (Jäger3 F8-Verband): max. 200-ms-Poll-Züge bis zum
     * Slice-Ende, mit EHRICHTEM Früh-Abbruch bei zugegangen Draht — nach
     * stop()/Bruch wartet der Rest-Faden keine Ganz-Scheibe (bis 6 s) mehr.
     */
    override fun receiveFrame(sliceMs: Long): String? {
        var waited = 0L
        while (true) {
            val remaining = sliceMs - waited
            if (remaining <= 0) return null
            val slice = if (remaining > RECEIVE_SLICE_MS) RECEIVE_SLICE_MS else remaining
            val got = runCatching { incoming.poll(slice, TimeUnit.MILLISECONDS) }.getOrNull()
            if (got != null) return got
            if (closed) return null
            waited += slice
        }
    }

    override fun sendFrame(json: String): Boolean {
        if (closed) return false
        return synchronized(stateLock) {
            val ws = webSocket ?: return false
            runCatching { ws.send(json) }.getOrDefault(false)
        }.also { ok -> if (!ok) closed = true }
    }

    /** Testsammelsy (JVM-Testband): Bearer/URL setzen ohne WS-Handshake. */
    internal fun primeForTest(base: String, bearerCode: String) {
        httpBase = base
        bearer = bearerCode
    }

    /** Ton des zugangenen Close (D2-F2) — die Maschine liest ihn am Runden-Tod. */
    override fun lastCloseTone(): String? = closeTone

    /** Bearer-gated JSON-POST (key_publish/crypto_hello/chat). */
    override fun postJson(path: String, body: String): Int = runCatching {
        val request = Request.Builder()
            .url("$httpBase$path")
            .header("Authorization", "Bearer $bearer")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(request).execute().use { it.code }
    }.getOrDefault(0)

    /** Bearer-gated JSON-GET (key_get) — null = HTTP-/Netz-/Parse-Fehler. */
    override fun getJson(path: String): JsonObject? = runCatching {
        val request = Request.Builder()
            .url("$httpBase$path")
            .header("Authorization", "Bearer $bearer")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code != 200) return null
            response.body?.string()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { JsonParser.parseString(it) as? JsonObject }
        }
    }.getOrNull()

    override fun isClosed(): Boolean = closed

    override fun close() {
        closed = true
        synchronized(stateLock) {
            val ws = webSocket
            webSocket = null
            incoming.clear()
            if (ws != null) runCatching { ws.close(1000, null) }
        }
    }

    /** ws(ws)://…/ws → http(s)://… (Route-Basis für die HTTP-Beine). */
    private fun fromWsToBase(wsUrl: String): String = wsUrl
        .replace(Regex("^wss://"), "https://")
        .replace(Regex("^ws://"), "http://")
        .removeSuffix("/ws")
}
