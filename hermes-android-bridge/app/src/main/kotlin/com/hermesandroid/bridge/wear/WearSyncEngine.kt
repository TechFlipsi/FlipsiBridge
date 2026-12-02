package com.hermesandroid.bridge.wear

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.hermesandroid.bridge.BuildConfig
import com.hermesandroid.bridge.chat.ChatHistoryStore
import com.hermesandroid.bridge.client.RelayClient
import com.hermesandroid.bridge.crypto.CryptoEngine
import com.hermesandroid.bridge.security.AppLockManager
import com.hermesandroid.bridge.auth.PairingManager
import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
import com.hermesandroid.bridge.wearcontract.P2WVoiceReady
import com.hermesandroid.bridge.wearcontract.W2PKeyPresent
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules
import com.hermesandroid.bridge.wearcontract.WearPairingRules
import com.hermesandroid.bridge.wearcontract.WearTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * W30 M1 (Lane P): Ergänzung JENSEITS des :wearcontract-Transports (Vertrag
 * §4 bleibt unverändert): das CONNECT-RAND-Signal der Transporte. Die Engine
 * braucht den Zustell-Beginn (Snapshot + PIN-Spiegel bei (Re)Connect,
 * Design-SSOT §2); das Vertrag-Interface kennt nur [WearTransport.isConnected].
 * Beide handy-seitigen Transporte implementieren dieses Interface.
 */
interface WearConnectAware {
    /** true = Verband sende-/empfangsfähig (Rand je ÜbergANG, nicht je Poll). */
    var onConnectionChanged: ((Boolean) -> Unit)?
}

/**
 * W30 M1 (Lane P) — Handy-Sync-Engine (Design-SSOT „Mitgelt-Modus“):
 * die Uhr ist Anzeige-Sitzung; diese Engine SPIEGELT den Handy-Chat.
 *
 * OBSERVE (Brief-Pflicht):
 * - ChatHistoryStore (Snapshot-Quelle): je Transport-Connect ein
 *   [P2WChatSnapshot] mit max SNAPSHOT_MAX_MSGS (50) letzten Bubbles + der
 *   Agent-Kopfzeile (agentWorking ⊔ agentStatus-Label-Welt — dieselbe Quelle
 *   wie der Handy-Chat-Kopf, Karte §3).
 * - RelayClient-Flows chatEvents / chatStatus / agentWorking / agentStatus:
 *   P2WChatDelta bei neuen/geänderten Bubbles und Status-Sprüngen —
 *   Coalesce/Debounce ~200 ms über [WearSyncRules.DeltaAccumulator],
 *   Dedup je serverMsgId (KEIN Frame-Sturm).
 * - P2WPinConfig bei Transport-Connect + je PIN-Material-Änderung
 *   ([AppLockManager.pinEpoch]) — Material exportiert über
 *   [AppLockManager.exportForWear] (entsiegelt, NIE Klartext-PIN).
 *
 * W2P-Handler (Brief/Karte §8):
 * - W2PTextSend → RelayClient.sendChat (E2E-Enc-Verband + msg_id-Bindung
 *   erben; persist=true — der Sende-Verband bleibt unverändert).
 * - W2PVoiceSend → Datei über den Datei-Kanal (Handoff je clientMsgId)
 *   → RelayClient.sendMedia(kind=„voice“ — E2E-Pflicht, Media-Pfad
 *   unverändert) → eigene Voice-Bubble als Delta (state-Kette).
 * - W2PPlaybackRequest → eingehende Media aus dem saveInboundMedia-Pfad
 *   (Entry.mediaPath / RelayClient.resolveChatMediaPath-Scan) →
 *   [P2WVoiceReady] → Datei über den Datei-Kanal (Bytes NUR auf Anfrage).
 * - W2PReadUp → ChatHistoryStore.recordStatus(„read“) LOKAL — bewusste
 *   M1-Grenze: KEIN Relay-Claim, denn der outbound „chat.read“-Weg fehlt in
 *   der App (Karte §1.4/§10) — der Adapter-Verband entscheidet später.
 *
 * TRANSPORTE (Brief): DataLayer-Produktion ([DataLayerTransportPhone]) oder
 * Tcp-Drill ([TcpServerTransport], Debug-only, [WearSyncRules.useTcpDrill]).
 */
class WearSyncEngine private constructor(
    private val appContext: Context,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        private const val TAG = "WearSyncEngine"

        /** Handoff-Deckel je Richtung (RAM-Verband; Re-Connect-Snapshot korrigiert). */
        private const val HANDOFF_CAP = 8

        /** Live-Event-Scan-Fenster je collect (neue hängen am Listen-Ende). */
        private const val CHAT_EVENTS_SCAN = 30

        private const val VOICE_KIND = "voice"

        @Volatile
        private var instance: WearSyncEngine? = null

        /**
         * W30 M2-L: Guide-Verband des Uhr-Pairings — COMPANION-Gesichert (der
         * UI-Collect darf NIEMALS auf instance=null crashen; der App-Start-
         * Verband hält fail-soft). RAM-only [D8]: deviceId/FP nie persistiert;
         * der Freigabe-Stand lebt SEPARAT im RelayClient.pairingFrame (KEIN
         * zweites Tor-Handling, Design §3).
         */
        private val _pairGuideShared =
            MutableStateFlow(WearPairingGuideRules.initial())
        val pairGuide: StateFlow<WearPairingGuideRules.GuideState> =
            _pairGuideShared.asStateFlow()

        /** UI-Einstieg Guide-Start / Re-Provision [L2] — fail-soft ohne Instanz. */
        /** D7-Default-Alias (Renaming bleibt DevicesCard-pairing.device_alias). */
        const val DEFAULT_PAIR_ALIAS = "Sirs Uhr"

        fun startPairGuide(alias: String = DEFAULT_PAIR_ALIAS): Boolean =
            instance?.startPairGuide(alias) ?: false

        /** §6 Rückwechsel own→mirror — fail-soft ohne Instanz. */
        fun endPairGuideToMirror() {
            instance?.endPairGuideToMirror()
            _pairGuideShared.value = WearPairingGuideRules.initial()
        }

        /** Start (idempotent, fail-soft — der App-OnCreate-Verband hält nie). */
        fun start(context: Context) {
            if (instance != null) return
            synchronized(this) {
                if (instance != null) return
                runCatching {
                    instance = WearSyncEngine(context.applicationContext).apply { startInternal() }
                }.onFailure { Log.w(TAG, "Wear-Sync-Start misslungen (fail-soft): ${it.message?.take(80)}") }
            }
        }

        /** Stopp (Verbands-Symmetrie zum [start]; App-Leben endet hier eh). */
        fun stop() {
            synchronized(this) {
                runCatching { instance?.shutdown() }
                instance = null
                _pairGuideShared.value = WearPairingGuideRules.initial()
            }
        }
    }

    private val deltaAccumulator = WearSyncRules.DeltaAccumulator()

    /**
     * W30 M2-L: Guide-Verband des Uhr-Pairings (Eigenständig-Modus) — die UI
     * liest den COMPANION-Flow [pairGuide] (instance-fail-soft); die Instanz
     * schreibt in denselben Verband. RAM-only [D8].
     */
    private val _pairGuide = _pairGuideShared

    /** Message-Index: Broker-msg_id → agentId (Snapshot-Load + Sende-Ergebnisse). */
    private val msgIndexByMsgId = ConcurrentHashMap<String, String>()

    // ── Voice-Handoff (Frame ⊔ Datei — je clientMsgId, beide Reihen-Fälle) ──
    private val handoffLock = Any()
    private val pendingVoiceSends = HashMap<String, W2PVoiceSend>()
    private val pendingVoiceFiles = HashMap<String, ByteArray>()

    /**
     * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster): EIN Monitor über die
     * Handy-Guide-Züge ([onW2PKeyPresent]/[onW2PPairEvent]). Der gms-Bein-Faden
     * kann ÜBERLAPPEND liefern (keine overlapp-freie Listener-Ausführung
     * garantiert) — ohne Monitor verlöre das Check-und-Schreib-Paar auf
     * [_pairGuide] die [L5]-Idempotenz: ein Wiederhol-Frame nimmt die Station
     * doppelt an (State-Spam). startPairGuide/endPairGuideToMirror (Main)
     * schreiben NUR Vollwerte — keine RMW-Kollision mit den apply-Zügen.
     */
    private val guideLock = Any()

    /**
     * W31-R4 (@Volatile nach D1-F2-Muster): Bein-/Wurzel-Zustand — geschrieben
     * NUR im Main-Lebenslauf ([startInternal] binnen des companion-start-
     * Monitors, [shutdown] am Lebensende), gelesen aus den Engine-Coroutines
     * und (transport) im Guide-Zug vom Main-Faden. Freibrief-Beweis: die
     * Start-Schreibungen geschehen, BEVOR ein reader-Faden gestartet wird
     * (happens-before je Launch-Veröffentlichung); die einzige späte
     * Schreibung ([shutdown]: transport=null) ist ehrlich fail-soft (Reader
     * sehen alt → Sendeweg fehlschlägt harmlos, oder null → ruhig ausgelassen)
     * und es gibt KEINEN Neustart derselben Instanz (companion start erzeugt
     * eine frische). @Volatile macht die Lebensende-Schreibung sichtbar.
     */
    @Volatile
    private var root: File? = null
    @Volatile
    private var transport: WearTransport? = null
    @Volatile
    private var linkManager: WearLinkManager? = null

    /**
     * Einzig gespiegelten Agent verankerter Stand (M1: der ERSTE der
     * Agenten-Liste — bewusst fixiert je App-Lauf, damit der Uhr-Chat nicht
     * mitten im Verband den Kopf wechselt; Auswahl-UI = Uhr-Verband, M2).
     */
    @Volatile
    private var mirroredAgentId: String? = null

    // ── Start/Stopp ─────────────────────────────────────────────────────────

    private fun startInternal() {
        root = runCatching { ChatHistoryStore.root(appContext) }.getOrNull()
        // Idempotente Factory (Produktion): der PIN-Zugriff braucht die Instanz,
        // MainActivity.init läuft erst nach dem App-Start — init(appContext) ist
        // verbandsgleich (dieselbe Prefs+Engine-Welt).
        runCatching { AppLockManager.init(appContext) }
        val selected = createTransport()
        transport = selected
        selected.onFrame = { json -> onFrameJson(json) }
        selected.onFile = { fileId, bytes -> onFileBytes(fileId, bytes) }
        (selected as? WearConnectAware)?.let { aware ->
            aware.onConnectionChanged = { connected ->
                if (connected) onTransportConnected() else Log.i(TAG, "Transport-Verbindung endet (Drill/DataLayer)")
            }
        }
        linkManager = WearLinkManager(appContext)
        observeAgents()
        observeChatEvents()
        observeChatStatus()
        observeAgentHead()
        observePinEpoch()
        startDeltaLoop()
        selected.start()
        // M0-Verband (Karte Z.138): der M1-Sync-Layer verdrahtet den
        // WearLinkManager-Start/Stop — Hello-Probe bleibt im Echo-Verband.
        runCatching { linkManager?.start() }
        Log.i(TAG, "Wear-Sync-Engine gestartet (Drill=${selected is TcpServerTransport})")
    }

    private fun shutdown() {
        runCatching { linkManager?.stop() }
        runCatching { transport?.stop() }
        transport = null
        scope.cancel()
        Log.i(TAG, "Wear-Sync-Engine gestoppt")
    }

    /** Transport-Auswahl: Drill nur Debug+Flag (Karte §6.8), sonst DataLayer. */
    private fun createTransport(): WearTransport {
        val drillFlag = runCatching {
            Settings.Global.getInt(appContext.contentResolver, WearSyncRules.WEAR_DRILL_TCP_FLAG, 0)
        }.getOrDefault(0)
        return if (WearSyncRules.useTcpDrill(BuildConfig.DEBUG, drillFlag)) {
            TcpServerTransport(appContext)
        } else {
            DataLayerTransportPhone(appContext)
        }
    }

    // ── Spiegel-Verband (P2W) ───────────────────────────────────────────────

    /** Transport ist sendefähig → PIN-Spiegel ZUERST (PIN-Gate!), dann Snapshot. */
    private fun onTransportConnected() {
        scope.launch(Dispatchers.IO) {
            anchorAgent()
            sendPinConfigFrame()
            val agentId = mirroredAgentId
            if (agentId == null) {
                Log.i(TAG, "Connect ohne Agenten-Verband — Snapshot ausgelassen")
                return@launch
            }
            sendSnapshotFrame(agentId)
        }
    }

    /**
     * Spiegel-Agent fixieren (ERSTER der Liste — M1-Verband, siehe
     * Feld-KDoc). Der agents-Collect triggert den Snapshot-Verband nach,
     * wenn der Anchor erst NACH dem Connect-Ereignis auftaucht.
     */
    private fun observeAgents() {
        scope.launch {
            RelayClient.agents.collect { agents ->
                if (mirroredAgentId == null) {
                    anchorAgent()
                    if (mirroredAgentId != null && transport?.isConnected == true) {
                        onTransportConnected()
                    }
                }
            }
        }
    }

    /**
     * W31-R4: Anchor-Verband — Check-und-Set für [mirroredAgentId] „ERSTER der
     * Liste, bewusst fixiert je App-Lauf“ unter EINEM Monitor. Zwei Fäden
     * ([observeAgents]-Collect auf Default × Connect-Aufruf auf IO) interliert
     * sonst: beide sehen null → beide anker → der Liste-Zwischenstand kann den
     * Kopf mitten im Verband wechseln (KDoc-Vertragsbruch).
     */
    private val anchorLock = Any()

    private fun anchorAgent() {
        synchronized(anchorLock) {
            if (mirroredAgentId != null) return
            val first = runCatching {
                RelayClient.agents.value.firstOrNull { it.agentId.isNotBlank() }?.agentId
            }.getOrNull() ?: return
            mirroredAgentId = first
            Log.i(TAG, "Spiegel-Agent fixiert: ${first.take(24)}")
        }
    }

    /** Snapshot (Contract §2): 50 letzte Bubbles + Agent-Kopf; Index-Nachbau. */
    private suspend fun sendSnapshotFrame(agentId: String) {
        val root0 = root ?: return
        val entries = runCatching { ChatHistoryStore.load(root0, agentId) }.getOrDefault(emptyList())
        val sidecar = statusesSafe(root0)
        val live = liveStatusSafe()
        for (entry in entries) {
            val brokerId = entry.msgId
            if (!brokerId.isNullOrBlank()) msgIndexByMsgId[brokerId] = agentId
        }
        val msgs = WearSyncRules.snapshot(
            entries.map {
                WearSyncRules.msgInfo(
                    agentId = agentId,
                    chatId = it.chatId,
                    seq = it.seq,
                    fromAgent = it.fromAgent,
                    text = it.text,
                    status = it.status,
                    mediaKind = it.mediaKind,
                    mediaMime = it.mediaMime,
                    mediaSize = it.mediaSize,
                    msgId = it.msgId,
                    laterStates = listOf(
                        it.msgId?.let { id -> sidecar[id] },
                        it.msgId?.let { id -> live[id] },
                    ),
                )
            },
        )
        val frame = P2WChatSnapshot(agent = agentStatusInfo(agentId), msgs = msgs)
        transport?.sendFrame(WearFrameRouter.toJson(frame))
        Log.i(TAG, "Snapshot gesendet: ${msgs.size} Bubbles (Agent ${agentId.take(24)})")
    }

    /** PIN-Spiegel (Contract §2): Connect + pinEpoch-Sprung — nie Material-Log. */
    private fun sendPinConfigFrame() {
        val material = runCatching { AppLockManager.get().exportForWear() }.getOrNull()
        val frame = WearSyncRules.pinConfig(material)
        if (frame == null) {
            Log.i(TAG, "PIN-Spiegel ausgelassen (Keystore-Verband kaputt — fail-soft)")
            return
        }
        transport?.sendFrame(WearFrameRouter.toJson(frame))
        Log.i(TAG, "PIN-Spiegel gesendet (active=${frame.active})")
    }

    /** Delta-Frame-Zug (Agent-Kopf + add/upd) — EINE Quelle je Bubble-Stand. */
    private fun sendDeltaFrame(agentId: String?, add: List<com.hermesandroid.bridge.wearcontract.ChatMsgInfo>, upd: List<com.hermesandroid.bridge.wearcontract.ChatMsgInfo>) {
        val id = agentId ?: mirroredAgentId ?: return
        val head = agentStatusInfo(id)
        transport?.sendFrame(WearFrameRouter.toJson(WearSyncRules.delta(head, add, upd)))
    }

    /** Agent-Kopf (Karte §3): working aus agentWorking, Label aus agentStatus-Slot. */
    private fun agentStatusInfo(agentId: String): com.hermesandroid.bridge.wearcontract.AgentStatusInfo {
        val working = runCatching { RelayClient.agentWorking.value[agentId]?.working }.getOrNull() == true
        val label = runCatching { RelayClient.agentStatus.value[agentId]?.label }.getOrNull()
        return com.hermesandroid.bridge.wearcontract.AgentStatusInfo(working = working, label = label)
    }

    /** 200-ms-Faden: Coalesce-Fenster ziehen + EIN Delta je Zug. */
    private fun startDeltaLoop() {
        scope.launch {
            while (isActive) {
                delay(WearSyncRules.DEBOUNCE_MS)
                val (add, upd) = deltaAccumulator.drain()
                if (add.isEmpty() && upd.isEmpty()) continue
                val agentId = mirroredAgentId ?: continue
                sendDeltaFrame(agentId, add, upd)
            }
        }
    }

    private fun statusesSafe(root0: File): Map<String, String> =
        runCatching { ChatHistoryStore.loadStatuses(root0) }.getOrDefault(emptyMap())

    private fun liveStatusSafe(): Map<String, String> =
        runCatching { RelayClient.chatStatus.value }.getOrDefault(emptyMap())

    // ── Observe: Verlauf + Status + Kopf ────────────────────────────────────

    /**
     * Live-Agenten-Antworten (chatEvents) → Delta. Dedup je
     * (agentId|chatId|ts|text) — der ts/seq-Verband der Synthese-Formel hält
     * die Bubble-Bindung identisch zur Platte (keine Doppelt-Bubble über
     * Delta-add → Snapshot-Replay, siehe [WearSyncRules.msgInfoLive]).
     */
    private fun observeChatEvents() {
        scope.launch {
            var seen = HashSet<String>(256)
            RelayClient.chatEvents.collect { events ->
                for (event in events.takeLast(CHAT_EVENTS_SCAN)) {
                    val key = "${event.agentId}|${event.chatId}|${event.ts}|${event.text}"
                    if (seen.add(key)) {
                        deltaAccumulator.push(WearSyncRules.msgInfoLive(event.agentId, event.chatId, event.ts, event.text))
                    }
                }
                if (seen.size > 3 * 200) seen = HashSet(seen)
            }
        }
    }

    /** Status-Sprünge (chatStatus, Key msg_id) → Bubble-Neubau + Delta. */
    private fun observeChatStatus() {
        scope.launch {
            var previous = emptyMap<String, String>()
            RelayClient.chatStatus.collect { current ->
                for ((msgId, status) in current) {
                    if (previous[msgId] != status) reflectStatusChange(msgId)
                }
                previous = current
            }
        }
    }

    /**
     * Bubble eines Status-Sprungs neu falten (Persist-Snapshot → Side-Car →
     * Live — monotone shouldApply-Kette) und ins Delta schreiben. Index-Miss
     * = die Uhr hat die Bubble nie gesehen → kein Delta nötig.
     */
    private fun reflectStatusChange(msgId: String) {
        scope.launch(Dispatchers.IO) {
            val agentId = msgIndexByMsgId[msgId] ?: return@launch
            val root0 = root ?: return@launch
            val entry = runCatching {
                ChatHistoryStore.load(root0, agentId).firstOrNull { it.msgId == msgId }
            }.getOrNull() ?: return@launch
            val msg = WearSyncRules.msgInfo(
                agentId = agentId,
                chatId = entry.chatId,
                seq = entry.seq,
                fromAgent = entry.fromAgent,
                text = entry.text,
                status = entry.status,
                mediaKind = entry.mediaKind,
                mediaMime = entry.mediaMime,
                mediaSize = entry.mediaSize,
                msgId = entry.msgId,
                laterStates = listOf(statusesSafe(root0)[msgId], liveStatusSafe()[msgId]),
            )
            deltaAccumulator.push(msg)
        }
    }

    /**
     * Agent-Kopf-Spiegel (working ⊔ Label-Zeile): je Sprung ein Kopf-Delta
     * mit LEEREN add/upd-Listen — die Uhr-Regel ersetzt die Liste nicht
     * (Contract-Verband: agent-Feld ist Kopf-Stand, getrennt von msgs).
     */
    private fun observeAgentHead() {
        scope.launch {
            var previous = emptyMap<String, RelayClient.AgentActivity>()
            RelayClient.agentWorking.collect { current ->
                for ((agentId, activity) in current) {
                    if (previous[agentId] != activity) sendAgentHeadDelta(agentId)
                }
                previous = current
            }
        }
        scope.launch {
            var previous = emptyMap<String, com.hermesandroid.bridge.client.AgentStatusRules.AgentStatusSlot>()
            RelayClient.agentStatus.collect { current ->
                for ((agentId, slot) in current) {
                    if (previous[agentId] != slot) sendAgentHeadDelta(agentId)
                }
                previous = current
            }
        }
    }

    /** Kopf-Delta NUR für den gespiegelten Agenten (Fremd-Keys = kein Uhr-Stand). */
    private fun sendAgentHeadDelta(agentId: String) {
        if (agentId != mirroredAgentId) return
        sendDeltaFrame(agentId, emptyList(), emptyList())
    }

    // ── PIN-Spiegel ─────────────────────────────────────────────────────────

    /** pinEpoch-Sprünge (set/clear/migrate) → frisches P2WPinConfig. */
    private fun observePinEpoch() {
        scope.launch {
            val manager = runCatching { AppLockManager.get() }.getOrNull()
            if (manager == null) {
                Log.w(TAG, "PIN-Epochen-Beobachtung aus (AppLockManager nicht initialisiert)")
                return@launch
            }
            manager.pinEpoch.drop(1).collect { sendPinConfigFrame() }
        }
    }

    // ── W30 M2-L: Uhr-Pairing-Guide (Eigenständig-Modus, Design §5/§6) ──────

    /**
     * Guide-Start/Re-Provision [L2] (Handy führt, Uhr tippt nie): P2WMode(own)
     * + frisches P2WPairConfig über den LIVINGEN Link — die Uhr ersetzt
     * Code+relayUrl im Vault [L9] und läuft §5 erneut. Ohne Link/Stand =
     * ehrliche ABORTED-Kurzel („no_link“/„cfg_incomplete“), false.
     * [L4]: Log-Zeile trägt nur LÄNGEN (code_len/url_len), nie Inhalt.
     */
    fun startPairGuide(alias: String = DEFAULT_PAIR_ALIAS): Boolean {
        val current = transport
        if (current == null || !current.isConnected) {
            _pairGuide.value = WearPairingGuideRules.GuideState(
                WearPairingGuideRules.Stage.ABORTED, null, null, "no_link", emptySet())
            Log.i(TAG, "Uhr-Pairing-Start ohne Wear-Link abgebrochen (no_link)")
            return false
        }
        val relayUrl = (RelayClient.serverUrl
            ?: runCatching { PairingManager.restoreUrlIfPrefsLost() }.getOrNull())
            ?.trim().orEmpty()
        val code = runCatching { PairingManager.getCode() }.getOrDefault("")
        val agentId = mirroredAgentId
            ?: runCatching {
                RelayClient.agents.value.firstOrNull { it.agentId.isNotBlank() }?.agentId
            }.getOrNull().orEmpty()
        if (relayUrl.isBlank() || code.isBlank() || agentId.isBlank() || alias.isBlank()) {
            _pairGuide.value = WearPairingGuideRules.GuideState(
                WearPairingGuideRules.Stage.ABORTED, null, null, "cfg_incomplete", emptySet())
            Log.i(TAG, "Uhr-Pairing-Start ohne Konfig-Stand abgebrochen (cfg_incomplete)")
            return false
        }
        val cfg = P2WPairConfig(
            relayUrl = relayUrl,
            // Bearer-Kopplungscode Base64 (RFC 4648 — Norm wie hashBase64); [L1]:
            // das W17.2-Passwort reist bewusst NIE in diesem Frame.
            pairingCodeB64 = WearPairingRules.base64Of(code.toByteArray(Charsets.UTF_8)),
            agentId = agentId,
            alias = alias,
        )
        _pairGuide.value = WearPairingGuideRules.initial()
        // Konfig ZUERST, dann Modus-Wort (§5 Schritt 2, Fix Welle 12 H-2):
        // der Uhren-Vault wird VOR dem Modus-Wort gefüllt — startet die Uhr
        // das Eigen-Bein beim Mode-Eintreffen (ownConfigArrived-Verband,
        // Warteschiene), ist der Plan dort unmittelbar belastbar. Umgekehrte
        // Reihenfolge (alt: Mode zuerst) blieb bei Erst-Provision am leeren
        // Vault plan-los hängen; die Uhr wartet jetzt zusätzlich (beidseitig
        // reihenfolge-unempfindlich).
        current.sendFrame(WearFrameRouter.toJson(cfg))
        current.sendFrame(WearFrameRouter.toJson(P2WMode(mode = P2WMode.MODE_OWN)))
        Log.i(
            TAG,
            "Uhr-Pairing-Konfig übertragen (url_len=${relayUrl.length} code_len=${code.length} " +
                "agent_len=${agentId.length} alias_len=${alias.length})",
        )
        return true
    }

    /**
     * Rückwechsel own→mirror (§6): P2WMode(mirror) über den Link, Guide-Speicher
     * SOFORT räumen (D8) — Identity/Registry-Entry bleiben Uhren-seitig.
     */
    fun endPairGuideToMirror() {
        val current = transport
        if (current != null && current.isConnected) {
            current.sendFrame(WearFrameRouter.toJson(P2WMode(mode = P2WMode.MODE_MIRROR)))
        }
        _pairGuide.value = WearPairingGuideRules.initial()
        Log.i(TAG, "Uhr-Modus Rückwechsel zum Spiegel geschaltet (Guide-Speicher geräumt)")
    }

    /**
     * w2p_key_present (§5 Schritt 4): Uhr-Fingerprint selbst ableiten
     * (fingerprintOfPub/fingerprintDisplay — 2-Quell-Abgleich Quelle 1), ERSTE
     * Annahme je Guide ([L5]); deviceId NUR im Guide-Speicher (D8, RAM).
     */
    private fun onW2PKeyPresent(frame: W2PKeyPresent) {
        synchronized(guideLock) {
            // [L4]: Fingerprint ist reine Ableitung (Pubs, kein Private-Material) —
            // die Log-Zeile trägt nur Längen, nie Hex-Inhalt/Code-Material.
            val fpDisplay = runCatching {
                CryptoEngine.fingerprintDisplay(
                    CryptoEngine.fingerprintOfPub(CryptoEngine.fromHex(frame.ikPubHex)))
            }.getOrNull()
            val updated = WearPairingGuideRules.applyKeyPresent(
                _pairGuide.value, frame.deviceId, fpDisplay) ?: return
            _pairGuide.value = updated
            Log.i(
                TAG,
                "Uhr-Fingerprint abgeleitet (dev_len=${frame.deviceId.length} " +
                    "ik_len=${frame.ikPubHex.length} fp_len=${fpDisplay?.length ?: 0})",
            )
        }
    }

    /** w2p_pair_event je Guide-Station ([L5]-Idempotenz in den Regeln). */
    private fun onW2PPairEvent(frame: W2PPairEvent) {
        synchronized(guideLock) {
            val updated = WearPairingGuideRules.applyPairEvent(
                _pairGuide.value, frame.step, frame.ok, frame.detail) ?: return
            _pairGuide.value = updated
        }
    }

    // ── W2P-Verband ─────────────────────────────────────────────────────────

    /**
     * Gson-Router (Karte §10): ankommende Frames → die vier W2P-Handler.
     *
     * Lane J (Bug 1, Drill-3-Beweiskette): JEDES W2P-Feld bekommt eine
     * Empfangs-Zeile im Logcat — der Drill-3-Fall (Uhr-Text-Frame: kein
     * Journal, kein POST /chat, Verlustort unbekannt) ist damit am nächsten
     * Drill je Seite lesbar (Empfang ja/nein → Uhr-Transport ↔ Handy-Kette).
     */
    private fun onFrameJson(json: String) {
        when (val frame = WearFrameRouter.fromJson(json)) {
            is W2PTextSend -> {
                Log.i(TAG, "w2p_text erhalten: client=${frame.clientMsgId.take(24)} text_len=${frame.text.length}")
                onW2PTextSend(frame)
            }
            is W2PVoiceSend -> {
                Log.i(TAG, "w2p_voice_send erhalten: client=${frame.clientMsgId.take(24)} mime=${frame.mime.take(16)} size=${frame.sizeBytes}")
                onW2PVoiceSend(frame)
            }
            is W2PPlaybackRequest -> {
                Log.i(TAG, "w2p_playback_req erhalten: server=${frame.serverMsgId.take(24)}")
                onW2PPlaybackRequest(frame)
            }
            is W2PReadUp -> {
                Log.i(TAG, "w2p_read_up erhalten: server=${frame.serverMsgId.take(24)}")
                onW2PReadUp(frame)
            }
            is W2PKeyPresent -> {
                // [L4]: Längen statt Inhalt — Hex/Code landen NIE im Logcat.
                Log.i(
                    TAG,
                    "w2p_key_present erhalten: dev_len=${frame.deviceId.length} " +
                        "ik_len=${frame.ikPubHex.length} spk_len=${frame.spkPubHex.length}",
                )
                onW2PKeyPresent(frame)
            }
            is W2PPairEvent -> {
                // step/Detail sind Vertrags-Kurzel (Allowlist-geprüft in der
                // Rules-Faser) — kein Schlüssel-/Code-Material möglich.
                Log.i(TAG, "w2p_pair_event erhalten: step=${frame.step} ok=${frame.ok} detail=${frame.detail ?: "-"}")
                onW2PPairEvent(frame)
            }
            is P2WPairConfig -> {
                // Richtungs-Abwehr (Design §6 Race-Verband): P2W kehrt nicht
                // zurück. [L4] P2WPairConfig-Pfad EXPLIZIT LOGFREI (Design §9 —
                // keinerlei Feld-Spiegel, nicht einmal Längen; Code-Material
                // kann so nie in Logcat landen).
            }
            is P2WMode -> {
                Log.i(TAG, "p2w_mode am EMPFANG verworfen (Eigene-Richtung/Race)")
            }
            else -> {
                // [L4]-Redaktion (Review-Fix): NIEMALS der Roh-Body (alte Form
                // „json.take(48)“ hätte pairingCodeB64 in Logcat gelegt) — nur
                // der Typ-Strand + Länge. Welle 12 (Jäger2): BEKANNTER Typ mit
                // kaputtem Feld bekommt die EIGENE Diagnose („typ bekannt,
                // felder kaputt“ statt der „kein W2P-Typ“-Fehletikette — der
                // Drill-3-Verband trennt Ursachen Empfang vs. Parse).
                val rawType = WearFrameRouter.peekType(json)
                val safeType = rawType?.filter { it.isLetterOrDigit() || it in "._-" }
                    ?.take(32)?.ifBlank { "?" } ?: "?"
                val warum = when {
                    rawType == null -> "ohne typ-strand"
                    WearFrameRouter.isKnownType(json) -> "typ bekannt, felder kaputt"
                    else -> "kein W2P-Typ"
                }
                Log.i(TAG, "Frame verworfen ($warum): type=$safeType len=${json.length}")
            }
        }
    }

    /** W2PTextSend → RelayClient.sendChat (Karte §8; E2E/msg_id-Verband erbt). */
    private fun onW2PTextSend(frame: W2PTextSend) {
        val agentId = mirroredAgentId
        if (agentId == null || frame.clientMsgId.isBlank() || frame.text.isBlank()) {
            Log.w(TAG, "w2p_text verworfen (Agent fehlt/Felder leer)")
            return
        }
        Log.i(TAG, "w2p_text → sendChat (Agent ${agentId.take(24)}, text_len=${frame.text.length})")
        val sentAtMs = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            RelayClient.sendChat(agentId, frame.text, sentAtMs) { ok, _, msgId ->
                val brokerId = msgId?.takeIf { it.isNotBlank() }
                pushOutboundBubble(
                    agentId = agentId,
                    brokerMsgId = brokerId,
                    sentAtMs = sentAtMs,
                    text = frame.text,
                    sentOk = ok,
                    mediaKind = null,
                    mediaMime = null,
                    mediaSize = null,
                )
            }
        }
    }

    /** Ein-/Ausgang des Voice-Verband — je Frame eine Datei (beide Reihen-Fälle). */
    private fun onW2PVoiceSend(frame: W2PVoiceSend) {
        if (frame.clientMsgId.isBlank()) {
            Log.w(TAG, "w2p_voice_send ohne clientMsgId — verworfen")
            return
        }
        var waiting: ByteArray? = null
        synchronized(handoffLock) {
            waiting = pendingVoiceFiles.remove(frame.clientMsgId)
            if (waiting == null) {
                if (pendingVoiceSends.size >= HANDOFF_CAP) {
                    pendingVoiceSends.keys.firstOrNull()?.let { pendingVoiceSends.remove(it) }
                }
                pendingVoiceSends[frame.clientMsgId] = frame
            }
        }
        val file = waiting
        if (file != null) sendVoiceToAgent(frame, file)
    }

    /** Datei-Eingang: Match zum W2PVoiceSend-Frame (je fileId; OHNE Suffix
     * ordnet der FIFO der wartenden Frames — Lane-W-Diktat-Verband, der
     * Uhr-Kanal kommt ohne Suffix). Cap-Verband siehe [HANDOFF_CAP]. */
    private fun onFileBytes(fileId: String, bytes: ByteArray) {
        var frame: W2PVoiceSend? = null
        synchronized(handoffLock) {
            val waiting = if (fileId.isNotBlank()) {
                pendingVoiceSends.remove(fileId)
            } else {
                pendingVoiceSends.entries.firstOrNull()?.let { first ->
                    pendingVoiceSends.remove(first.key)
                    first.value
                }
            }
            if (waiting != null) {
                frame = waiting
            } else if (fileId.isNotBlank()) {
                if (pendingVoiceFiles.size >= HANDOFF_CAP) {
                    pendingVoiceFiles.keys.firstOrNull()?.let { pendingVoiceFiles.remove(it) }
                }
                pendingVoiceFiles[fileId] = bytes
            } else {
                Log.i(TAG, "Datei ohne fileId und kein wartender Diktat-Frame — verworfen")
            }
        }
        frame?.let { sendVoiceToAgent(it, bytes) }
    }

    /** Datei an den bestehenden Handy-Media-Pfad (sendMedia — E2E-Pflicht). */
    private fun sendVoiceToAgent(frame: W2PVoiceSend, bytes: ByteArray) {
        val agentId = mirroredAgentId
        if (agentId == null || bytes.isEmpty()) {
            Log.w(TAG, "Voice-Datei verworfen (Agent fehlt/leer): ${frame.clientMsgId.take(24)}")
            return
        }
        if (frame.sizeBytes > 0 && frame.sizeBytes != bytes.size.toLong()) {
            Log.w(TAG, "Voice-Größenabweichung ${frame.sizeBytes} ↔ ${bytes.size} — Transfer läuft (Adapter-Verband)")
        }
        val mime = frame.mime.takeIf { it.isNotBlank() } ?: WearSyncRules.MIME_VOICE
        val sentAtMs = System.currentTimeMillis()
        val safeTail = frame.clientMsgId.take(24).filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "diktat" }
        val name = "voice-$safeTail.m4a"
        scope.launch(Dispatchers.IO) {
            RelayClient.sendMedia(
                agentId = agentId,
                kind = VOICE_KIND,
                name = name,
                mime = mime,
                bytes = bytes,
                sentAtMs = sentAtMs,
            ) { ok, _, _, finalMsgId ->
                val brokerId = finalMsgId?.takeIf { it.isNotBlank() }
                pushOutboundBubble(
                    agentId = agentId,
                    brokerMsgId = brokerId,
                    sentAtMs = sentAtMs,
                    text = VOICE_KIND,
                    sentOk = ok,
                    mediaKind = VOICE_KIND,
                    mediaMime = mime,
                    mediaSize = bytes.size.toLong(),
                )
            }
        }
    }

    /** W2PPlaybackRequest → Bytes (app-privat, resolve-Scan) → Ready + Datei. */
    private fun onW2PPlaybackRequest(frame: W2PPlaybackRequest) {
        if (frame.serverMsgId.isBlank()) {
            Log.w(TAG, "w2p_playback_req ohne serverMsgId — verworfen")
            return
        }
        scope.launch(Dispatchers.IO) {
            val agentId = mirroredAgentId
            if (agentId == null) {
                Log.i(TAG, "Playback ohne Spiegel-Agent — ausgelassen")
                return@launch
            }
            val root0 = root
            val entry = if (root0 == null) null else runCatching {
                ChatHistoryStore.load(root0, agentId).firstOrNull { it.msgId == frame.serverMsgId }
            }.getOrNull()
            // eingehende Media laden (saveInboundMedia-Pfad): Entry-Verweis,
            // sonst der media_id-Prefix-Scan des bestehenden Media-Pfades.
            val path = entry?.mediaPath?.takeIf { File(it).isFile }
                ?: entry?.mediaId?.let { mediaId -> runCatching { RelayClient.resolveChatMediaPath(mediaId) }.getOrNull() }
            val bytes = path?.let { runCatching { File(it).readBytes() }.getOrNull() }
            if (bytes == null || bytes.isEmpty()) {
                Log.i(TAG, "Playback „${frame.serverMsgId.take(24)}“ — Datei nicht ladbar")
                return@launch
            }
            val mime = entry?.mediaMime?.takeIf { it.isNotBlank() } ?: WearSyncRules.MIME_VOICE
            val ready = P2WVoiceReady(
                serverMsgId = frame.serverMsgId,
                mime = mime,
                sizeBytes = bytes.size.toLong(),
            )
            val current = transport ?: return@launch
            current.sendFrame(WearFrameRouter.toJson(ready))
            current.sendFile(frame.serverMsgId, bytes) { delivered ->
                if (!delivered) Log.w(TAG, "Playback-Datei „${frame.serverMsgId.take(24)}“ nicht ausgeliefert")
            }
            Log.i(TAG, "Playback-Datei ${bytes.size} Bytes in die Kette („${frame.serverMsgId.take(24)}“)")
        }
    }

    /**
     * W2PReadUp → ChatHistoryStore.recordStatus(„read“) — W30 M1-GRENZE
     * (Brief): LOKAL, bewusst KEIN Relay-Claim. Der App-Code hat NOCH KEINEN
     * outbound „chat.read“-Weg (Karte §1.4/§10) — der Backend-Verband
     * entscheidet separat; dieser Pfad spiegelt nur die Platte.
     * Synthetische ids (kein Broker) werden NICHT ins Side-Car gejagt.
     */
    private fun onW2PReadUp(frame: W2PReadUp) {
        if (frame.serverMsgId.isBlank() || frame.serverMsgId.startsWith(WearSyncRules.SYNTHETIC_PREFIX)) return
        scope.launch(Dispatchers.IO) {
            val root0 = root ?: return@launch
            runCatching { ChatHistoryStore.recordStatus(root0, frame.serverMsgId, WearChatStoreRules.STATE_READ) }
            reflectStatusChange(frame.serverMsgId)
        }
    }

    /** Eigene (outbound) Bubble ins Delta + idx-Verband je Broker-msg_id. */
    private fun pushOutboundBubble(
        agentId: String,
        brokerMsgId: String?,
        sentAtMs: Long,
        text: String,
        sentOk: Boolean,
        mediaKind: String?,
        mediaMime: String?,
        mediaSize: Long?,
    ) {
        if (brokerMsgId != null) msgIndexByMsgId[brokerMsgId] = agentId
        val msg = WearSyncRules.msgInfo(
            agentId = agentId,
            chatId = "",
            seq = sentAtMs,
            fromAgent = false,
            text = text,
            status = if (sentOk) null else WearChatStoreRules.STATE_FAILED,
            mediaKind = mediaKind,
            mediaMime = mediaMime,
            mediaSize = mediaSize,
            msgId = brokerMsgId,
        )
        deltaAccumulator.push(msg)
    }
}
