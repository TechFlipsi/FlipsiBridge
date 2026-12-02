package com.hermesandroid.bridge.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.hermesandroid.bridge.wearcontract.WearTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W30 M1 (Lane P) — PROD-Transport Handy→Uhr über den Wear-DataLayer
 * (Design-SSOT §1/§3/§4): JSON-Frames (Contract §2) via MessageClient,
 * Voice-Dateien (Contract §3) via ChannelClient; gesendet wird an ALLE
 * erreichbaren Nodes der Uhr-Capability „flipsibridge_wear“
 * ([CAPABILITY_WEAR] — M0 app-Verband [WearLinkManager], Quer-Doppelt-
 * Konvention siehe unten).
 *
 * Quer-Konvention (mit der Uhr-Seite LANE W PARITÄT, Karte §9.10):
 * - Frames reisen auf dem MessageClient-Pfad [FRAME_PATH] (beide Richtungen;
 *   Lane W-Parität „/chat_frame“).
 * - Datei-Kanäle (Spec §3): Playback Handy→Uhr unter [CHANNEL_VOICE_DOWN]
 *   MIT fileId-Suffix (die Uhr akzeptiert Suffix ⊔ suffix-los); Diktat
 *   Uhr→Handy unter [CHANNEL_VOICE_UP] — die Uhr öffnet bewusst OHNE
 *   Suffix (Reihen-Verband der W2PVoiceSend-Frames) — dieser Transport
 *   reicht die leere fileId an die Engine (FIFO-Verband); die Suffix-Form
 *   ist Defensiv-Superset.
 *
 * API-Parität mit :wearcontract: [WearTransport] unverändert aus dem
 * Vertrag; das ergänzende Connect-Rand-Signal ([onConnectionChanged]) läuft
 * über [WearConnectAware] (Engine-Datei) — der Vertrag-Interface-Block
 * bleibt unberührt.
 */
class DataLayerTransportPhone(context: Context) : WearTransport, WearConnectAware {

    companion object {
        private const val TAG = "WearDLPhone"

        // ── Quer-Konvention zur Uhr-Seite (Lane W) — Konstanten stehen
        // DOPPELT (Handy ↔ wear-Modul) bis die GEMEINSAME Extraktion nach
        // :wearcontract umzieht (M0-Verband WearLinkManager-Z.30-34; ein
        // EINSEITIGES Umziehen = Drill-Kill — Karte §9.10, Abweichungs-Note
        // im M1-Report: der :wearcontract-Stand 9d14a97 trägt die M0-Pfad-
        // Konstanten bewusst noch nicht).

        /** MessageClient-Pfad der JSON-Frames — Quer-Parität zur Uhr-Seite
         * (DataLayerTransportWatch.PATH_FRAME = „/wear_sync/frame“; EINE
         * Kennung auf BEIDEN Seiten, sonst kommt kein Frame an).
         * W30-Mergefix (Koordinator): die Lanes P+W lasen sich gegenseitig
         * mid-flight — die Handy-Seite stand noch auf „/chat_frame“ (früher
         * Uhr-Entwurf), die Uhr-Endfassung auf „/wear_sync/frame“. Vereinigt
         * auf den Uhr-Wert (finale beidseitige Konvention). */
        const val FRAME_PATH = "/wear_sync/frame"

        /** Datei-Kanal Diktat Uhr→Handy (Spec §3); fileId optional als
         * Pfad-SUFFIX (Handy-seitig PUFFERN-Form) — die Uhr-Seite öffnet
         * OHNE Suffix und ordnet über die Reihen-Verband (Engine-FIFO);
         * die Suffix-Form bleibt Defensiv-Superset. */
        const val CHANNEL_VOICE_UP = "/voice_up"

        /** Datei-Kanal Playback Handy→Uhr (Spec §3); fileId als Pfad-SUFFIX —
         * die Uhr akzeptiert „/voice_down“ ⊔ „/voice_down/<fileId>“
         * (Defensiv-Superset, Lane W VoiceChannelRules). */
        const val CHANNEL_VOICE_DOWN = "/voice_down"

        /** Handy-Capability (app res/values/wear.xml, M0) — der Konst-Anker der M0-Datei. */
        const val CAPABILITY_PHONE = WearLinkManager.CAPABILITY_PHONE

        /** Uhr-Capability — die Handy-App fragt sie ab (M0 app-Verband). */
        const val CAPABILITY_WEAR = WearLinkManager.CAPABILITY_WEAR
    }

    private val messageClient: MessageClient = Wearable.getMessageClient(context)
    private val capabilityClient: CapabilityClient = Wearable.getCapabilityClient(context)
    private val channelClient: ChannelClient = Wearable.getChannelClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override var onFrame: ((String) -> Unit)? = null
    override var onFile: ((String, ByteArray) -> Unit)? = null
    // W31-R4-Freibrief (auch onFrame/onFile): write-once-vor-start — die
    // Callback-Zieles werden im Main-Lebenslauf gesetzt (startInternal), BEVOR
    // gms die Listener registriert und liefern kann; Bein-Fäden lesen dann nur.
    override var onConnectionChanged: ((Boolean) -> Unit)? = null

    @Volatile
    private var started = false

    /** Erreichbarkeits-Stand der Uhr-Capability (letzte Capability-Message gewinnt). */
    private val reachable = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = started && reachable.get()

    // ── Listener je Client ──────────────────────────────────────────────────

    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        if (!started) return@OnMessageReceivedListener
        if (event.path != FRAME_PATH) return@OnMessageReceivedListener
        val json = event.data?.toString(Charsets.UTF_8) ?: return@OnMessageReceivedListener
        if (json.isBlank()) return@OnMessageReceivedListener
        onFrame?.invoke(json)
    }

    private val capabilityListener = CapabilityClient.OnCapabilityChangedListener { info ->
        updateReachable(info.nodes.isNotEmpty())
    }

    // W30-M1B-Compile-Fix: ChannelClient.ChannelListener existiert in play-
    // services-wearable 19.0.0 nicht mehr — ChannelClient.ChannelCallback ist
    // der Nachfolger (javap-Beweis gegen die 19.0.0-AAR: onChannelOpened(Channel),
    // onChannelClosed/onInputClosed/onOutputClosed(Channel, int, int)).
    private val channelListener = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) {
            // Datei-Kanal Diktat (Spec §3): fileId MIT Suffix direkt nutzbar;
            // OHNE Suffix (Lane-W-Empfangs-Form „/voice_up“) leert die id und
            // die ENGINE ordnet über die Reihen-Verband (FIFO je W2PVoiceSend-
            // Frame — kein Transfer-Verwurf).
            val fileId = fileIdFromPath(channel.path, CHANNEL_VOICE_UP) ?: ""
            scope.launch {
                val bytes = runCatching {
                    Tasks.await(channelClient.getInputStream(channel)).use { it.readBytes() }
                }.getOrNull()
                if (bytes == null || bytes.isEmpty()) {
                    Log.w(TAG, "Voice-Eingang „${channel.path}“ leer/fehlgeschlagen — verworfen")
                    return@launch
                }
                if (fileId.isEmpty()) {
                    Log.i(TAG, "Voice-Eingang OHNE fileId-Suffix („${channel.path}“) — Engine-FIFO ordnet")
                }
                onFile?.invoke(fileId, bytes)
            }
        }

        override fun onChannelClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) = Unit

        override fun onInputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) = Unit

        override fun onOutputClosed(channel: ChannelClient.Channel, closeReason: Int, appSpecificErrorCode: Int) {
            Log.d(TAG, "„/voice“-Ausgabe geschlossen (${channel.path.takeLast(24)})")
        }
    }

    // ── Lebenszyklus ────────────────────────────────────────────────────────

    override fun start() {
        if (started) return
        started = true
        runCatching { messageClient.addListener(messageListener) }
            .onFailure { Log.w(TAG, "MessageClient-Listener nicht registrierbar: ${it.message}") }
        runCatching { capabilityClient.addListener(capabilityListener, CAPABILITY_WEAR) }
            .onFailure { Log.w(TAG, "Capability-Listener nicht registrierbar: ${it.message}") }
        runCatching { channelClient.registerChannelCallback(channelListener) }
            .onFailure { Log.w(TAG, "Channel-Listener nicht registrierbar: ${it.message}") }
        scope.launch { queryReachability() }
        Log.i(TAG, "DataLayer-Transport (Handy) gestartet — Frames „$FRAME_PATH“, Voice „$CHANNEL_VOICE_UP/<fileId>“ / „$CHANNEL_VOICE_DOWN/<fileId>“")
    }

    override fun stop() {
        if (!started) return
        started = false
        runCatching { messageClient.removeListener(messageListener) }
        runCatching { capabilityClient.removeListener(capabilityListener) }
        runCatching { channelClient.unregisterChannelCallback(channelListener) }
        scope.cancel()
        updateReachable(false)
        Log.i(TAG, "DataLayer-Transport (Handy) gestoppt")
    }

    // ── Senden ──────────────────────────────────────────────────────────────

    override fun sendFrame(json: String) {
        if (!isConnected) {
            Log.i(TAG, "Keine erreichbare Uhr — Frame verworfen (${json.length} Zeichen)")
            return
        }
        scope.launch {
            val nodes = reachableWearNodes()
            if (nodes.isNullOrEmpty()) return@launch
            val payload = json.toByteArray(Charsets.UTF_8)
            for (node in nodes) {
                val sent = runCatching {
                    Tasks.await(messageClient.sendMessage(node.id, FRAME_PATH, payload))
                    true
                }.getOrDefault(false)
                if (!sent) Log.w(TAG, "Frame an ${node.id.take(24)} fehlgeschlagen")
            }
        }
    }

    override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        if (!isConnected) {
            Log.i(TAG, "Keine erreichbare Uhr — Datei „$fileId“ verworfen")
            done(false)
            return
        }
        scope.launch {
            var delivered = false
            val nodes = reachableWearNodes()
            if (nodes != null) {
                for (node in nodes) {
                    val ok = runCatching {
                        // W30-M1B-Compile-Fix: sendChannelRequest existiert in
                        // play-services-wearable 19.0.0 nicht — openChannel
                        // liefert den Channel direkt (Task<Channel>, Watch-Muster
                        // DataLayerTransportWatch.writeVoiceChannel); Öffnungs-
                        // Fehler deckt runCatching ab (Tasks.await wirft).
                        val channel = Tasks.await(
                            channelClient.openChannel(node.id, "$CHANNEL_VOICE_DOWN/$fileId"),
                        )
                        val stream = Tasks.await(channelClient.getOutputStream(channel))
                        stream.use { out ->
                            for (piece in com.hermesandroid.bridge.wearcontract.TcpFrameCodec.chunkForSocketWrite(bytes)) {
                                out.write(piece)
                                out.flush()
                            }
                        }
                        true
                    }.getOrDefault(false)
                    if (ok) {
                        delivered = true
                        break
                    }
                    Log.w(TAG, "Voice-Transfer „$fileId“ an ${node.id.take(24)} fehlgeschlagen")
                }
            }
            done(delivered)
        }
    }

    // ── Internes ────────────────────────────────────────────────────────────

    /** Connect-Rand je Erreichbarkeits-ÜbergANG (nur echte Ränder feuern). */
    private fun updateReachable(hasNodes: Boolean) {
        val before = reachable.getAndSet(hasNodes)
        if (before != hasNodes) {
            Log.i(TAG, "Uhr-Erreichbarkeit: $before → $hasNodes")
            onConnectionChanged?.invoke(hasNodes)
        }
    }

    private suspend fun queryReachability() {
        val count = runCatching {
            Tasks.await(
                capabilityClient.getCapability(CAPABILITY_WEAR, CapabilityClient.FILTER_REACHABLE),
            ).nodes.size
        }.getOrDefault(0)
        updateReachable(count > 0)
    }

    /** Erreichbare Uhr-Nodes (null = Query-Verband schief — kein Sende-Wurf). */
    private suspend fun reachableWearNodes(): Collection<com.google.android.gms.wearable.Node>? =
        runCatching {
            Tasks.await(
                capabilityClient.getCapability(CAPABILITY_WEAR, CapabilityClient.FILTER_REACHABLE),
            ).nodes
        }.getOrNull()

    /** fileId aus dem Pfad-Suffix (z. B. „/voice_up/<fileId>“); null ohne Suffix. */
    private fun fileIdFromPath(path: String, prefix: String): String? =
        if (path.startsWith("$prefix/")) path.removePrefix("$prefix/").takeIf { it.isNotBlank() } else null
}
