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
import kotlinx.coroutines.launch

/**
 * W30 M0 (Lane 1, Handy-Seite): Wear-DataLayer-Spiegel zur Uhr-App (:wear-Modul).
 *
 * - Capability-Query „flipsibridge_wear“ — die Uhr-App deklariert sie in
 *   wear/src/main/res/values/wear.xml (Quer-Kommentar im Companion unten).
 * - MessageClient-Listener auf „/hello“ → antwortet mit „/hello_reply“
 *   (Log-Zeile je Richtung, android.util.Log).
 * - KEINE UI-Änderung an der App (Brief M0-Lane1 §C): Der M1-Sync-Layer verdrahtet
 *   [start]/[stop] — bis dahin ist die Klasse bewusst ohne Aufrufer inert.
 */
class WearLinkManager(context: Context) {

    companion object {
        private const val TAG = "WearLink"

        // ── Quer-Paarung zur Uhr-Seite ───────────────────────────────────────────
        // wear/src/main/kotlin/com/hermesandroid/bridge/wear/WearLinkManager.kt nutzt
        // dieselben vier Konstanten — Capability-Namen + Pfade MÜSSEN auf beiden
        // Seiten identisch sein. M1 (Block :wearcontract) extrahiert sie; bis dahin
        // verweist jeder Standort auf den anderen.
        /** Handy-App deklariert (res/values/wear.xml); die Uhr fragt ab. */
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

    @Volatile
    private var started = false

    // W31-R4-Freibrief: gms-Bein-Callback ([helloListener]) mutiert KEIN
    // geteiltes Zustandsstück — er startet nur eine Coroutine im eigenen
    // Scope ([replyHello] nutzt nur die gms-Clients); `started` ist @Volatile
    // und wird allein vom Main-Lebenslauf ([start]/[stop]) gezogen. Kein
    // Verband nötig: single-threaded beweisbar — Main ruft start/stop
    // ausschließlich; Bein-Faden bleibt stateless.
    private val helloListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path == PATH_HELLO) {
            scope.launch { replyHello(event.sourceNodeId) }
        }
    }

    /** Kanäle öffnen + Capability „flipsibridge_wear“ abfragen (Log-Bestandsaufnahme). */
    fun start() {
        if (started) return
        started = true
        messageClient.addListener(helloListener)
        scope.launch { queryWearCapability() }
        Log.i(TAG, "WearLink (Handy) gestartet — warte auf „/hello“ von der Uhr")
    }

    fun stop() {
        if (!started) return
        started = false
        messageClient.removeListener(helloListener)
        scope.cancel()
        Log.i(TAG, "WearLink (Handy) gestoppt")
    }

    private fun queryWearCapability() {
        try {
            val capability = Tasks.await(
                capabilityClient.getCapability(CAPABILITY_WEAR, CapabilityClient.FILTER_REACHABLE)
            )
            Log.i(TAG, "flipsibridge_wear erreichbar: ${capability.nodes.size} Knoten")
        } catch (e: Exception) {
            Log.w(TAG, "Capability-Query „flipsibridge_wear“ fehlgeschlagen: ${e.message}")
        }
    }

    private fun replyHello(sourceNodeId: String) {
        try {
            Tasks.await(messageClient.sendMessage(sourceNodeId, PATH_HELLO_REPLY, ByteArray(0)))
            Log.i(TAG, "„/hello“ von $sourceNodeId beantwortet („/hello_reply“ gesendet)")
        } catch (e: Exception) {
            Log.w(TAG, "„/hello_reply“ an $sourceNodeId fehlgeschlagen: ${e.message}")
        }
    }
}
