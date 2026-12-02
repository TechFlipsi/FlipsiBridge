package com.hermesandroid.bridge.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.hermesandroid.bridge.wearcontract.WearTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.InputStream

/**
 * W30 M1 (Lane W): Wear-DataLayer-Transport der Uhr (Brief Punkt 1) —
 * MessageClient für JSON-Frames + ChannelClient für Voice-Dateien
 * ([VoiceChannelRules.CHANNEL_VOICE_UP]/[VoiceChannelRules.CHANNEL_VOICE_DOWN]).
 *
 * Frames: abgehend unter [PATH_FRAME] an alle erreichbaren Handy-Knoten
 * (Capability „flipsibridge_phone“, M0-Quer-Konvention) — [PATH_FRAME] ist
 * GESPIEGELT zur Handy-Seite (FRAME_PATH = „/wear_sync/frame“, Lane P-
 * Quer-Konvention). ZUgehend akzeptiert der globale Message-Listener JEDE
 * DataLayer-Message als Frame-Kandidaten: Defensiv-Superset (fremde/
 * zukünftige Pfade statt eines Pfad-Zwangs; die M0-Hello-Pfade bleiben
 * ausgespart).
 *
 * Hello-Handshake (M0): „/hello“ → „/hello_reply“ bleibt als Lebend-Probe
 * erhalten (bei frisch gefundener Handy-Capability), aber KEIN
 * Connectivity-Gate mehr — [isConnected] = erreichbarer Handy-Knoten laut
 * Capability-Query (Brief-Mapping: „Transport weg“ steuert die UX-Zeile).
 *
 * Datei-Kanal (Spec §3, Kanal pro Transfer) — SUFFIX-Convention IDENTISCH
 * zur Handy-Seite (Lane P): Diktat-Kanäle öffnen als
 * „/voice_up/<clientMsgId>“ ([VoiceChannelRules.CHANNEL_VOICE_UP]), Playback
 * kommt als „/voice_down/<serverMsgId>“ an. Defensiv akzeptiert die Uhr AUCH
 * einen suffix-freien Kanal („Key = msgId“ fährt im P2WVoiceReady-Frame →
 * [WearFrameCodec.peekFileHandshakeId]-Warteschlange) — Superset statt
 * Pfad-Bruch; für die Handy-Seite ist das SUFFIX verbindlich (ihr Listener
 * verwirft suffix-freie Kanäle).
 */
class DataLayerTransportWatch(context: Context) : WearTransport, WearConnectionAware {

    companion object {
        private const val TAG = "WearDataLayer"

        // ── Quer-Paarung zur Handy-Seite (M0-Konvention, unverändert) ───────
        /** Handy-App deklariert (app values/wear.xml); die Uhr fragt ab. */
        const val CAPABILITY_PHONE = "flipsibridge_phone"

        /** Uhr-App deklariert (wear values/wear.xml); die Handy-App fragt ab. */
        const val CAPABILITY_WEAR = "flipsibridge_wear"

        /** Hello-Probe (beide Seiten) → Antwort „/hello_reply“ (M0). */
        const val PATH_HELLO = "/hello"

        /** Bestätigung der Hello-Probe (M0). */
        const val PATH_HELLO_REPLY = "/hello_reply"

        /**
         * Abgehender Frame-Pfad (M1) — IDENTISCH zur Handy-Seite (FRAME_PATH
         * = „/wear_sync/frame“, Lane P-Quer-Konvention beider Richtungen).
         */
        const val PATH_FRAME = "/wear_sync/frame"
    }

    private val messageClient: MessageClient = Wearable.getMessageClient(context)
    private val capabilityClient: CapabilityClient = Wearable.getCapabilityClient(context)
    private val channelClient: ChannelClient = Wearable.getChannelClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Datei-Übertragungen serialisieren (Kanal pro Transfer, nie parallel). */
    private val channelLock = Any()

    /**
     * Warteschlange für zu erwartende Voice-Dateien (Spec §2/§3: Key fährt im
     * P2WVoiceReady-Frame, der Kanal selbst ist key-frei) — FIFO je
     * ankommendem Kanal; Reset bei Verbindungsverlust.
     *
     * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster): die Warteschlange
     * wird von DREI Fäden gezogen — der gms-Message-Listener-Faden fügt den
     * Handshake-Key je Frame an ([dispatchFrame]), die IO-Bein-Fäden verschieben
     * aus dem FIFO ([shiftPendingVoiceId]) und Probe-/Stop-Fäden räumen bei
     * Verbindungsverlust bzw. [stop]. Der Android-GMS-Callback-Dispatch ist
     * NICHT serialisiert (keine overlapp-freie Listener-Ausführung garantiert)
     * — ohne EINEN Monitor interlierten addLast/clear/removeFirst und zer-
     * rissen das ArrayDeque (verlorene FIFO-Keys / Index-Out-Of-Bounds). Alle
     * drei Züge hängen jetzt an EINEM Monitor ([pendingVoiceIdDown] selbst).
     */
    private val pendingVoiceIdDown = ArrayDeque<String>()

    @Volatile
    private var connected = false

    @Volatile
    private var nodeIds: List<String> = emptyList()

    @Volatile
    private var announced = false

    override val isConnected: Boolean get() = connected

    override var onFrame: ((String) -> Unit)? = null

    override var onFile: ((String, ByteArray) -> Unit)? = null

    /** Transition-Callback (VM bindet — Name gespiegelt zu Lane P). */
    override var onConnectionChanged: ((Boolean) -> Unit)? = null

    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        when (event.path) {
            PATH_HELLO -> {
                // M0-Pflicht bleibt: Hello wird beantwortet (keine Reply-Schleife).
                scope.launch { sendMessage(event.sourceNodeId, PATH_HELLO_REPLY) }
            }
            PATH_HELLO_REPLY -> {
                // Lebend-Beweis — Connectivity liegt bei der Capability-Query.
                Log.i(TAG, "„/hello_reply“ empfangen von ${event.sourceNodeId}")
            }
            else -> dispatchFrame(event.path, event.data)
        }
    }

    private val capabilityListener = CapabilityClient.OnCapabilityChangedListener {
        scope.launch { probe(sendHelloOnFreshPhone = true) }
    }

    private val channelCallback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) {
            val path = channel.path
            if (!VoiceChannelRules.isVoiceDown(path)) return
            scope.launch(Dispatchers.IO) { readVoiceChannel(channel, path) }
        }
    }

    /** Listener registrieren + Hello-Probe an alle sichtbaren Handy-Knoten (M0-Pflicht). */
    override fun start() {
        messageClient.addListener(messageListener)
        capabilityClient.addListener(capabilityListener, CAPABILITY_PHONE)
        scope.launch { runCatching { Tasks.await(channelClient.registerChannelCallback(channelCallback)) } }
        scope.launch {
            probe(sendHelloOnFreshPhone = true)
        }
        Log.i(TAG, "WearTransport (Uhr) gestartet — Capability $CAPABILITY_PHONE")
    }

    override fun stop() {
        messageClient.removeListener(messageListener)
        capabilityClient.removeListener(capabilityListener)
        // Fire-and-forget (Task wird ignoriert) — stop() hängt nie.
        runCatching { channelClient.unregisterChannelCallback(channelCallback) }
        connected = false
        nodeIds = emptyList()
        synchronized(pendingVoiceIdDown) { pendingVoiceIdDown.clear() } // W31-R4: im Warteschlangen-Monitor
        scope.cancel()
    }

    override fun sendFrame(json: String) {
        val nodes = nodeIds
        if (nodes.isEmpty()) return
        for (node in nodes) {
            scope.launch {
                try {
                    Tasks.await(messageClient.sendMessage(node, PATH_FRAME, json.toByteArray(Charsets.UTF_8)))
                } catch (ignored: Exception) {
                    Log.w(TAG, "Frame → $node fehlgeschlagen: ${ignored.message}")
                }
            }
        }
    }

    override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        val node = nodeIds.firstOrNull()
        if (node == null) {
            done(false)
            return
        }
        scope.launch(Dispatchers.IO) {
            val ok = synchronized(channelLock) { writeVoiceChannel(node, fileId, bytes) }
            done(ok)
        }
    }

    // ── Intern: Verbindung ──────────────────────────────────────────────────

    /**
     * Capability-Query (Tasks.await außerhalb des Main-Threads) → Knotenliste
     * + Verbindungs-Transition. Mit [sendHelloOnFreshPhone] löst ein FRISCHES
     * Phone- Wiedererscheinen (auch nach Verlust) die Hello-Probe aus (M0-
     * Drill-Ordnungsunabhängigkeit: die Handy-Seite kann nach der Uhr bereitstehen).
     */
    private suspend fun probe(sendHelloOnFreshPhone: Boolean) {
        val nodes = try {
            Tasks.await(
                capabilityClient.getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE),
            ).nodes.map { it.id }
        } catch (ignored: Exception) {
            // Query-Ausfall ehrlich als „nicht verbunden“ werten — kein stiller Schein-Zustand.
            emptyList()
        }
        nodeIds = nodes
        val nowUp = nodes.isNotEmpty()
        val freshPhone = nowUp && !announced
        val changed = nowUp != connected
        connected = nowUp
        if (freshPhone) {
            announced = true
        }
        if (!nowUp) {
            announced = false
            synchronized(pendingVoiceIdDown) { pendingVoiceIdDown.clear() } // W31-R4: im Warteschlangen-Monitor
        }
        if (changed) {
            onConnectionChanged?.invoke(nowUp)
        }
        if (sendHelloOnFreshPhone && freshPhone) {
            nodes.forEach { node -> sendMessage(node, PATH_HELLO) }
        }
    }

    /** Fire-and-forget-Message (Hello-/Reply-Pfad) — M0-Senden-Muster. */
    private suspend fun sendMessage(nodeId: String, path: String) {
        try {
            Tasks.await(messageClient.sendMessage(nodeId, path, ByteArray(0)))
        } catch (e: Exception) {
            Log.w(TAG, "$path → $nodeId fehlgeschlagen: ${e.message}")
        }
    }

    // ── Intern: Frames ──────────────────────────────────────────────────────

    private fun dispatchFrame(path: String?, data: ByteArray) {
        val json = String(data, Charsets.UTF_8)
        if (json.isBlank()) return
        // Datei-Handshake vor der Zustellung in die Warteschlange (Spec §2/§3)
        // — W31-R4: Anhang im Warteschlangen-Monitor (der gms-Listener-Faden
        // interliest hier mit den IO-Bein-Fäden/Stop ohne dieses Verband).
        WearFrameCodec.peekFileHandshakeId(json)?.let {
            synchronized(pendingVoiceIdDown) { pendingVoiceIdDown.addLast(it) }
        }
        try {
            onFrame?.invoke(json)
        } catch (ignored: Exception) {
            Log.w(TAG, "onFrame-Callback fehlgeschlagen: ${ignored.message}")
        }
    }

    // ── Intern: Voice-Datei-Kanal ───────────────────────────────────────────

    /** Empfang: InputStream komplett lesen → fileId (Suffix VOR Warteschlange) → onFile. */
    private fun readVoiceChannel(channel: ChannelClient.Channel, path: String) {
        try {
            val input: InputStream = Tasks.await(channelClient.getInputStream(channel))
            val bytes = input.readBytes()
            runCatching { input.close() }
            runCatching { channelClient.close(channel) }
            val fileId = VoiceChannelRules.fileIdFromPathSuffix(path) ?: shiftPendingVoiceId()
            if (fileId == null) {
                Log.w(TAG, "Voice-Kanal ohne Handshake-Schlüssel verworfen ($path)")
                return
            }
            if (!connected) return
            try {
                onFile?.invoke(fileId, bytes)
            } catch (ignored: Exception) {
                Log.w(TAG, "onFile-Callback fehlgeschlagen: ${ignored.message}")
            }
        } catch (ignored: Exception) {
            Log.w(TAG, "Voice-Kanal-Empfang fehlgeschlagen: ${ignored.message}")
            runCatching { channelClient.close(channel) }
        }
    }

    private fun shiftPendingVoiceId(): String? {
        synchronized(pendingVoiceIdDown) {
            return if (pendingVoiceIdDown.isEmpty()) null else pendingVoiceIdDown.removeFirst()
        }
    }

    /**
     * Senden (Kanal pro Transfer, Spec §3): Kanal mit fileId-SUFFIX öffnen
     * („/voice_up/<clientMsgId>“ — Lane P-Pflicht), OutputStream → Bytes →
     * sauber schließen. Serialisieren via [channelLock].
     */
    private fun writeVoiceChannel(nodeId: String, fileId: String, bytes: ByteArray): Boolean {
        var channel: ChannelClient.Channel? = null
        var output: java.io.OutputStream? = null
        return try {
            val opened = Tasks.await(
                channelClient.openChannel(nodeId, VoiceChannelRules.channelUpPath(fileId)),
            )
            channel = opened
            output = Tasks.await(channelClient.getOutputStream(opened))
            output.write(bytes)
            output.flush()
            true
        } catch (ignored: Exception) {
            Log.w(TAG, "Voice-Kanal-Sendung fehlgeschlagen ($fileId): ${ignored.message}")
            false
        } finally {
            runCatching { output?.close() }
            runCatching { channel?.let { channelClient.close(it) } }
        }
    }
}

/**
 * Reine Kanal-Pfad-Regeln (Spec §3: Kanäle „/voice_up“/„/voice_down“) —
 * SUFFIX-Konvention IDENTISCH zur Handy-Seite (DataLayerTransportPhone,
 * Lane P): der fileId reist als Pfad-Suffix („/voice_up/<id>“ bzw.
 * „/voice_down/<id>“); die Handy-Seite verwirft suffix-freie Kanäle, die
 * Uhr akzeptiert defensively auch suffix-frei (FIFO aus P2WVoiceReady).
 * JVM-getestet (VoiceChannelRulesTest).
 */
object VoiceChannelRules {

    /** Kanal für Uhr → Handy (Spec §3). */
    const val CHANNEL_VOICE_UP = "/voice_up"

    /** Kanal für Handy → Uhr (Spec §3). */
    const val CHANNEL_VOICE_DOWN = "/voice_down"

    /** true für „/voice_down“ und „/voice_down/<fileId>“ (exakt diese Prefixe). */
    fun isVoiceDown(path: String?): Boolean =
        path != null && (path == CHANNEL_VOICE_DOWN || path.startsWith("$CHANNEL_VOICE_DOWN/"))

    /** true für „/voice_up“ und „/voice_up/<fileId>“. */
    fun isVoiceUp(path: String?): Boolean =
        path != null && (path == CHANNEL_VOICE_UP || path.startsWith("$CHANNEL_VOICE_UP/"))

    /**
     * fileId aus dem Kanal-Suffix („/voice_down/<fileId>“) — null OHNE Suffix
     * (Aufrufer verschiebt dann aus der P2WVoiceReady-Warteschlange).
     */
    fun fileIdFromPathSuffix(path: String?): String? {
        if (path == null) return null
        if (!path.startsWith("$CHANNEL_VOICE_DOWN/")) return null
        val id = path.substring(CHANNEL_VOICE_DOWN.length + 1)
        return id.takeIf { it.isNotEmpty() }
    }

    /** Kanal-Pfad des Diktats MIT fileId-Suffix („/voice_up/<clientMsgId>“). */
    fun channelUpPath(fileId: String): String = "$CHANNEL_VOICE_UP/$fileId"
}
