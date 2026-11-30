package com.hermesandroid.bridge.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * W30 M0 (Lane 1, Uhr-Seite): Wear-DataLayer-Anbindung der :wear-App.
 *
 * Vertrag (Roadmap-WEAROS-v3 M0):
 * - Capability-Query „flipsibridge_phone“ — die Handy-App deklariert sie in
 *   app/src/main/res/values/wear.xml (Quer-Kommentar unter [Companion];
 *   M1 extrahiert beide Namen in das :wearcontract-Modul).
 * - MessageClient-Listener auf „/hello“ → beantwortet mit „/hello_reply“.
 * - Sendet beim App-Start „/hello“ an alle gefundenen Handy-Knoten — und erneut,
 *   sobald die Handy-Capability FRISCH sichtbar wird (Drill-Ordnungsunabhängigkeit:
 *   die Handy-Seite kann nach der Uhr bereitstehen; ohne Re-Probe bliebe der
 *   Handshake sonst hängen).
 * - Zustand ausschließlich über die reine Maschine [WearLinkRules] (JVM-getestet).
 *
 * KEIN Setup, KEIN Menü, KEIN UI-Code (Uhr-UI-Regel §3): Diese Klasse hält nur
 * DataLayer + State; [MainActivity] beobachtet die Flows.
 */
class WearLinkManager(context: Context) {

    /** Debug-Zeile „letzter Hello-Ping“: Richtung + Wand-Uhr-Zeitpunkt (ms). */
    data class PingLog(val direction: PingDirection, val atMs: Long)

    enum class PingDirection { SENT, RECEIVED }

    companion object {
        private const val TAG = "WearLink"

        // ── Quer-Paarung zur Handy-Seite ─────────────────────────────────────────
        // app/src/main/kotlin/com/hermesandroid/bridge/wear/WearLinkManager.kt nutzt
        // dieselben vier Konstanten — Capability-Namen + Pfade MÜSSEN auf beiden
        // Seiten identisch sein. M1 (Block :wearcontract) extrahiert sie in ein
        // eigenes Modul; bis dahin verweist jeder Standort auf den anderen.
        /** Handy-App deklariert (app res values/wear.xml); die Uhr fragt ab. */
        const val CAPABILITY_PHONE = "flipsibridge_phone"

        /** Uhr-App deklariert (wear res values/wear.xml); die Handy-App fragt ab. */
        const val CAPABILITY_WEAR = "flipsibridge_wear"

        /** Hello-Probe (beide Seiten) → Antwort „/hello_reply“. */
        const val PATH_HELLO = "/hello"

        /** Bestätigung der Hello-Probe. */
        const val PATH_HELLO_REPLY = "/hello_reply"
    }

    private val messageClient: MessageClient = Wearable.getMessageClient(context)
    private val capabilityClient: CapabilityClient = Wearable.getCapabilityClient(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(WearLinkRules.initial())

    /** Verbindungs-State für die Statuszeile (UI: state.collectAsState()). */
    val state: StateFlow<WearLinkState> = _state.asStateFlow()

    private val _lastPing = MutableStateFlow<PingLog?>(null)

    /** Letzter Hello-Ping (Debug-Zeile; null = noch kein Ping in dieser Sitzung). */
    val lastPing: StateFlow<PingLog?> = _lastPing.asStateFlow()

    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        when (event.path) {
            PATH_HELLO_REPLY -> {
                recordPing(PingDirection.RECEIVED)
                reduceEvent(WearLinkEvent.HelloReply)
                Log.i(TAG, "„/hello_reply“ empfangen von ${event.sourceNodeId}")
            }
            PATH_HELLO -> {
                // Brief-Pflicht: Eingang „/hello“ → Antwort „/hello_reply“ (symmetrisch
                // zur Handy-Seite; keine Reply-auf-Reply-Schleife, weil „/hello_reply“
                // auf keiner Seite beantwortet wird).
                scope.launch { send(event.sourceNodeId, PATH_HELLO_REPLY) }
            }
            // Andere Pfade: M1 (Uhr-Chat-Sync) hat hier Platz.
        }
    }

    private val capabilityListener = CapabilityClient.OnCapabilityChangedListener { capabilityInfo ->
        scope.launch { syncCapability(probe = true) }
    }

    /** DataLayer-Kanäle öffnen + Hello-Probe an alle sichtbaren Handy-Knoten. */
    fun start() {
        messageClient.addListener(messageListener)
        capabilityClient.addListener(capabilityListener, CAPABILITY_PHONE)
        scope.launch { syncCapability(probe = true) }
        Log.i(TAG, "WearLink (Uhr) gestartet — Hello-Probe an flipsibridge_phone")
    }

    fun stop() {
        messageClient.removeListener(messageListener)
        capabilityClient.removeListener(capabilityListener)
        scope.cancel()
        Log.i(TAG, "WearLink (Uhr) gestoppt")
    }

    /**
     * Capability „flipsibridge_phone“ abfragen (Tasks.await außerhalb des Main-Threads)
     * und über die reine Maschine reduzieren. Mit [probe] löst ein FRISCHES PhoneSeen
     * (Start oder Capability-Callback) wieder eine Hello-Probe aus.
     */
    private suspend fun syncCapability(probe: Boolean) {
        val event: WearLinkEvent = try {
            val capability = Tasks.await(
                capabilityClient.getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
            )
            if (capability.nodes.isEmpty()) {
                WearLinkEvent.Disconnected
            } else {
                WearLinkEvent.PhoneSeen
            }
        } catch (ignored: Exception) {
            // Query-Ausfall ehrlich als „nicht verbunden“ werten — kein stiller
            // Schein-Zustand (Roadmap §Risiken: Bluetooth-Abriss sichtbar halten).
            WearLinkEvent.Disconnected
        }
        val was = _state.value
        val next = WearLinkRules.reduce(was, event)
        _state.value = next
        if (probe && next == WearLinkState.PhoneSeen && next != was) {
            sendHelloToReachableNodes()
        }
    }

    /** „/hello“ an alle erreichbaren Handy-Knoten (Start + Re-Trigger nach Capability-Fund). */
    private suspend fun sendHelloToReachableNodes() {
        val capability = try {
            Tasks.await(
                capabilityClient.getCapability(CAPABILITY_PHONE, CapabilityClient.FILTER_REACHABLE)
            )
        } catch (ignored: Exception) {
            return
        }
        capability.nodes.forEach { node -> send(node.id, PATH_HELLO) }
    }

    /** SendMessage-Stub für beide Pfade; Erfolg wird als SENT-Ping geloggt. */
    private suspend fun send(nodeId: String, path: String) {
        try {
            Tasks.await(messageClient.sendMessage(nodeId, path, ByteArray(0)))
            recordPing(PingDirection.SENT)
            Log.i(TAG, "$path → $nodeId gesendet")
        } catch (e: Exception) {
            Log.w(TAG, "$path → $nodeId fehlgeschlagen: ${e.message}")
        }
    }

    private fun recordPing(direction: PingDirection) {
        _lastPing.value = PingLog(direction, System.currentTimeMillis())
    }

    private fun reduceEvent(event: WearLinkEvent) {
        _state.value = WearLinkRules.reduce(_state.value, event)
    }
}
