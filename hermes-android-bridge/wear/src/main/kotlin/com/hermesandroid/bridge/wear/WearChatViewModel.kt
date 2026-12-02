package com.hermesandroid.bridge.wear

import android.util.Log
import com.hermesandroid.bridge.wearcontract.AgentStatusInfo
import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.P2WChatDelta
import com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
import com.hermesandroid.bridge.wearcontract.P2WOfflineHint
import com.hermesandroid.bridge.wearcontract.P2WPinConfig
import com.hermesandroid.bridge.wearcontract.P2WVoiceReady
import com.hermesandroid.bridge.client.ChatBackfillRules
import com.hermesandroid.bridge.client.WearRelayClient
import com.hermesandroid.bridge.client.WearRelayIdentity
import com.hermesandroid.bridge.client.WearRelayOkHttpWire
import com.hermesandroid.bridge.client.WearRelayPhase
import com.hermesandroid.bridge.client.WearRelayPlan
import com.hermesandroid.bridge.client.WearRelaySendResult
import com.hermesandroid.bridge.client.WearRelayWire
import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules
import com.hermesandroid.bridge.wearcontract.WearOwnChatStore
import com.hermesandroid.bridge.wearcontract.WearTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * W30 M1 (Lane W): Zustand der Uhr-Chat-Sitzung (Brief Punkt 2) — die Uhr ist
 * ANZEIGE-SITZUNG (Spec §1): KEINE Disk-Persistenz, Snapshot bei jedem
 * (Re)Connect, In-Memory-Liste (Cap 200 via [WearChatStoreRules]).
 *
 * - Frames werden über [WearFrameCodec] gespiegelt (Gson-Konventionen
 *   getolert, siehe [WireJson]-KDoc), alle LISTEN-Regeln laufen durch die
 *   reine Maschine [WearChatStoreRules] (Snapshot/Delta/Cap/ReadUp) — nichts
 *   davon doppelt hier.
 * - Vibration NUR bei NEUER eingehender Agent-Nachricht (Delta-add,
 *   fromUser=false; KEIN Snapshot-Wiedergabefuß, keine eigene Antwort) — 1x
 *   kurz (Buzz-Technik im Screen; dieser VM-Callback ist injizierbar und
 *   damit JVM-testbar).
 * - ReadUp (M1-Grenze): der EIN Screen zeigt alles — jede neue Agent-Bubble
 *   gilt beim Eintreffen als gelesen (W2PReadUp je serverMsgId + lokale
 *   monotone Übernahme [WearChatStoreRules.applyReadUp]).
 * - PIN-Gate-Zustand ([pinGate]): P2WPinConfig → [WearPinGate.material];
 *   Verifikation LOAKAL ([WearPinGate.verify]). Ein aktives Gate sperrt beim
 *   Öffnen der App (Screen-Zustand); aktive Änderungen WÄHREND eines
 *   entsperrenen Screens updaten nur das Material
 *   (der Nutzer ist physisch an der Uhr — Re-Lock beim nächsten Öffnen).
 * - Voice-Bubbles: Bytes fließen erst auf [requestPlayback] (Spec §2
 *   „Bytes nur auf Anforderung“); RAM-Cache klein ([VOICE_BYTES_CAP] Dateien)
 *   und NIE persistiert. Eigene Diktate: [sendVoice] (Frame + Datei-Kanal,
 *   Upload-Callback fürs Datei-Löschen im Screen).
 *
 * Offline-Semantik (Brief): [connection] = Transport-Verbindung;
 * [snapshotSeen] = Handy hat bereits gespiegelt; die Ableitung der UX-Zeilen
 * läuft über [WearUiRules] (Transport weg NACH einer Session → Zeile
 * „Handy nicht verbunden …“, sonst „Starte zuerst …“ — Spec §5 wörtlich).
 */
class WearChatViewModel(
    private val transport: WearTransport,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onIncomingVibrate: () -> Unit = {},
    val drillActive: Boolean = false,
    /**
     * [W30 M2-L] Vault-Seam des Uhr-Pairings (Design [L9]): kein/gefakter
     * Vault = KEIN Pairing-Verband (JVM-Tests/Defekt fail-soft); MainActivity
     * setzt [WearPairingFileVault]. Key-Quelle analog injizierbar.
     */
    private val pairingVault: WearPairingVault? = null,
    private val pairingKeySource: WearPairingEngine.WearPairingKeySource? = null,
    private val pairingLog: (String) -> Unit = {},
    /**
     * [W30 M2-L2] Eigen-Bein-Draht-Fabrik (Betrieb: [WearRelayOkHttpWire];
     * JVM-Test/Defekt: null = kein eigenes Bein — Spiegel-Welt bleibt).
     */
    private val relayWireFactory: (() -> WearRelayWire)? = null,
    /** [L4]-Umschlag der Eigen-Bein-Zeilen (Kurzel/Längen, nie Inhalte). */
    private val relayLog: (String) -> Unit = {},
) {

    companion object {
        /**
         * MIME im W2PVoiceSend-Frame — EXAKT „audio/mp4“ (AAC/M4A wie
         * Handy-Media-Recorder-Config; Identisch-Kommentar zu Lane P).
         */
        const val VOICE_MIME = "audio/mp4"

        private const val TAG = "WearChatVM"

        /** RAM-Cap der Voice-Bytes (Anzeige-Sitzung — die Neuesten bleiben). */
        private const val VOICE_BYTES_CAP = 8

        /** clientMsgId-Prefix der Uhr (reservierte TCP-Kennung kollidiert nie). */
        private const val CLIENT_ID_PREFIX = "w"
    }

    /** PIN-Gate-Zustand der UI (locked = active && !unlocked). */
    data class PinGateState(
        val active: Boolean,
        val unlocked: Boolean,
    ) {
        val locked: Boolean get() = active && !unlocked
    }

    // ── UI-Flows ────────────────────────────────────────────────────────────

    private val _connection = MutableStateFlow(false)
    val connection: StateFlow<Boolean> = _connection.asStateFlow()

    private val _snapshotSeen = MutableStateFlow(false)
    val snapshotSeen: StateFlow<Boolean> = _snapshotSeen.asStateFlow()

    private val _msgs = MutableStateFlow<List<ChatMsgInfo>>(emptyList())
    val msgs: StateFlow<List<ChatMsgInfo>> = _msgs.asStateFlow()

    private val _agent = MutableStateFlow<AgentStatusInfo?>(null)
    val agent: StateFlow<AgentStatusInfo?> = _agent.asStateFlow()

    private val _offlineHint = MutableStateFlow(false)
    val offlineHint: StateFlow<Boolean> = _offlineHint.asStateFlow()

    /** Voice-Bubbles: angefragt/angekündigt, Bytes noch unterwegs. */
    private val _voiceWaiting = MutableStateFlow<Set<String>>(emptySet())
    val voiceWaiting: StateFlow<Set<String>> = _voiceWaiting.asStateFlow()

    /** Voice-Bubbles: Bytes im RAM → Play-Kopf ist scharf. */
    private val _voiceReady = MutableStateFlow<Set<String>>(emptySet())
    val voiceReady: StateFlow<Set<String>> = _voiceReady.asStateFlow()

    private val _pinGate = MutableStateFlow(PinGateState(active = false, unlocked = false))
    val pinGate: StateFlow<PinGateState> = _pinGate.asStateFlow()

    /** Play-Auslieferung (Screen hält [WearVoicePlayer]); id = serverMsgId.
     * @Volatile (W31-R4): der Bein-Faden ruft die Auslieferung (Auto-Play),
     * der Main-Faden bindet/löst die Bindung ([start]/[stop]/Screen-Dispose)
     * — kein verlorenes Callback nach der Räumung. */
    @Volatile
    var onPlayBytes: ((String, ByteArray) -> Unit)? = null

    // ── Intern ──────────────────────────────────────────────────────────────

    private val voiceBytes = LinkedHashMap<String, ByteArray>()
    private val bytesLock = Any()

    /**
     * @Volatile (W31-R4): der gms-Bein-Faden schreibt das Material je
     * P2WPinConfig ([handleFrame]), der Main-Faden liest es in der
     * Verifikation ([applyPin]) — ohne Verband sah der Main-Faden das Material
     * nie/stale (Gate blieb dauerhaft zu bei korrekter PIN).
     */
    @Volatile
    private var pinMaterial: WearPinGate.Material? = null

    /**
     * Einstellige Play-Intention → Byte-Eintreffen spielt automatisch. W31-R4:
     * Check-und-Set NUR unter [bytesLock] (derselbe Monitor wie
     * [handleFileBytes]/[onOwnReset]) — der Bytes-Eingang (Bein-Faden) und die
     * Play-Intention (Main-Faden) interliert sonst: Bytes kamen EXAKT zwischen
     * Cache-Miss und Pendier-Set → kein Auto-Play, Merker blieb stehen.
     */
    private var pendingPlayId: String? = null

    private var idSeq = 0

    /**
     * [W30 M2-L] Pairing-Verband — lazy am Vault-Seam (ohne Seed null). Die
     * Engine sendet selbst über den Transport (Guide-Frames Uhr→Handy) und
     * ist JVM-testbar; die Log-Zeilen sind [L4]-redigiert (Kurzel/Längen).
     */
    val pairing: WearPairingEngine? by lazy {
        val vault = pairingVault ?: return@lazy null
        WearPairingEngine(
            transport = transport,
            vault = vault,
            keySource = pairingKeySource ?: WearPairingEngine.WearCryptoKeySource(),
            logSink = ::logQuietlyPairing,
        )
    }

    /**
     * [L4]-Umschlag: die Engine-Zeilen tragen NUR Kurzel/Längen (Verband KDoc
     * WearPairingEngine); der Logcat-Aufruf selbst läuft fail-soft (JVM-Tests
     * ohne Android-Classpath fallen still durch, kein Test-Abbruch).
     */
    private fun logQuietlyPairing(line: String) {
        runCatching { Log.i(TAG, line) }
    }

    // ── Eigen-Modus (W30 M2-L2) ─────────────────────────────────────────────

    /** Phasen des eigenen Beins (null = kein Eigen-Modus / Spiegel-Welt). */
    private val _ownStatus = MutableStateFlow<WearRelayPhase?>(null)
    val ownStatus: StateFlow<WearRelayPhase?> = _ownStatus.asStateFlow()

    /** Eigen-Bein-Brücke (@Volatile: stop()/Räumung läuft fremd — D1-F4-Verband). */
    @Volatile
    private var ownBridge: WearOwnChatBridge? = null
    /** [L4]-Umschlag: der Eigen-Bein logSink (Kurzel/Längen-Verband der Brücke). */
    private fun logQuietlyOwn(line: String) {
        runCatching { Log.i(TAG, "own: $line") }
        relayLog(line)
    }

    /** Brücke FAUL bauen (Vault-Verband; ohne Vault kein Eigen-Bein — ehrlich). */
    private fun ensureOwnBridge(): WearOwnChatBridge? {
        ownBridge?.let { return it }
        val vault = pairingVault ?: return null
        val relayUi = object : WearOwnChatBridge.WearOwnChatUi {
            override fun onOwnPhase(phase: WearRelayPhase) {
                _ownStatus.value = phase
            }

            override fun onAgentReply(text: String, msgId: String?, ts: Long) {
                // CAS-Sync (Jäger4 F4): relay-Thread × Send-/UI-Fäden — der
                // read-modify-write-Zyklus verliert sonst Concurrent-Appends
                // (sendText-Bubble zwischen Read und Write verschwindet).
                var before: List<ChatMsgInfo> = emptyList()
                val after = _msgs.updateAndGet {
                    before = it
                    WearOwnChatStore.appendAgentReply(it, text, msgId, ts)
                }
                announceIncoming(before, after)
            }

            override fun onChatHistory(entries: List<ChatBackfillRules.BackfillEntry>) {
                // B6-Ingest → In-Memory (D3; Cap/Sortierung über den Store).
                _msgs.updateAndGet { current ->
                    WearOwnChatStore.mergeBackfill(
                        current,
                        entries.map {
                            WearOwnChatStore.ChatHistoryEntry(it.msgId, it.text, it.fromAgent, it.ts)
                        },
                        clock(),
                    )
                }
            }

            override fun onOwnSent(msgId: String, ok: Boolean) {
                _msgs.updateAndGet { WearOwnChatStore.markOwnSent(it, msgId, ok) }
            }

            override fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {
                // Ehrliche Spool-Zeile (Verlust zählt — [L4] nur Zahlen).
                runCatching {
                    Log.i(TAG, "own spool: pending=$pendingCount dropped=$droppedTotal")
                }
            }

            override fun onOwnReset() {
                // §6 Rückwechsel Mitgelt: RAM-Verlauf verwerfen, kein Doppel-
                // Quellen-Verband (frischer Snapshot beim M1-Connect).
                _msgs.value = emptyList()
                _snapshotSeen.value = false
                // Spiegel-Bytes/Warte-Welt ebenfalls räumen (Jäger4 F10, §6-
                // Doktrin: keine halb geräumten Artefakte — Parität zu
                // handleConnection(false), der frische M1-Snapshot liefert neu).
                synchronized(bytesLock) {
                    voiceBytes.clear()
                    pendingPlayId = null
                }
                _voiceWaiting.value = emptySet()
                _voiceReady.value = emptySet()
            }
        }
        val created = WearOwnChatBridge(
            door = object : WearOwnEngineDoor {
                override fun beginConnectWave(): WearRelayPlan? =
                    pairing?.beginConnectWave()?.let { plan ->
                        WearRelayPlan(
                            plan.deviceId,
                            plan.relayUrl,
                            plan.pairingCodeB64,
                            plan.idPubHex,
                            plan.spkPubHex,
                        )
                    }

                override fun notifyConnectDenied(detail: String?) {
                    pairing?.notifyConnectDenied(detail)
                }

                override fun notifyEnrolled() {
                    pairing?.notifyEnrolled()
                }

                override fun notifySessionActive() {
                    pairing?.notifySessionActive()
                }

                override fun setOnMirrorRequested(callback: (() -> Unit)?) {
                    pairing?.onMirrorRequested = callback
                }
            },
            // Anonyme Funktion (keine Lambda-Labels im ctor-Verband): plain
            // `return null` ehrlich in die leere-Welt (Re-Provision [L2] zieht
            // FRISCH je Retry — kein Tap).
            freshPlan = fun(): WearRelayPlan? {
                // W31-R4: das PAAR als EIN Lese-Zug — der Retry-Runden-Faden
                // liest sonst bei Rotation ein gerissenes Paar (url i, code i-1).
                val (url, code) = vault.savedPairConfig()
                if (url.isNullOrBlank() || code.isNullOrBlank()) return null
                val identity = vault.savedIdentity() ?: return null
                return WearRelayPlan(
                    vault.deviceId(),
                    url,
                    code,
                    identity.idPubHex,
                    identity.spkPubHex,
                )
            },
            legFactory = { host, planProvider ->
                WearRelayClient(
                    wire = runCatching { relayWireFactory?.invoke() }
                        .getOrNull() ?: WearRelayOkHttpWire(),
                    host = host,
                    planProvider = planProvider,
                    identityProvider = {
                        vault.savedIdentity()?.let { ident ->
                            WearRelayIdentity(
                                ident.idPrivRaw,
                                ident.idPubHex,
                                ident.spkPrivRaw,
                                ident.spkPubHex,
                            )
                        }
                    },
                    logSink = ::logQuietlyOwn,
                )
            },
            logSink = ::logQuietlyOwn,
        )
        // S5b-Verbindungs-Raum (Welle-12-Nebenfund): das relayUi war ORPHAN —
        // ohne diese Bindung erreichte KEIN eigener Phase-/Antwort-/Spool-
        // Callback je das ViewModel (ownStatus blieb auch nach der
        // blocker-Fix-Welt null). Die Bindung gehört zur start-Route:
        created.ui = relayUi
        ownBridge = created
        return created
    }

    // ── Lebenszyklus ────────────────────────────────────────────────────────

    /** Callbacks binden + Transport starten (Brief: beim App-Öffnen). */
    fun start() {
        (transport as? WearConnectionAware)?.let { aware ->
            aware.onConnectionChanged = ::handleConnection
        }
        transport.onFrame = ::handleFrame
        transport.onFile = ::handleFileBytes
        transport.start()
    }

    /** Transport stoppen + Callbacks lösen (nach der Rückkehr keine Aufrufe mehr). */
    fun stop() {
        // W30-W14 (D1-F4): stop() räumt JETZT AUCH Eigen-Bein + relayUi-Bindung.
        // Die W12-Bindung (`created.ui = relayUi`) leitete sonst die weiter-
        // laufenden Bein-Callbacks ins VM des ZERSTÖRTEN Screens (Phantom-
        // Vibration, Verlauf-Writes ins Verwaiste VM) — und das Zombie-Bein
        // kämpfte nach dem Activity-Recreate mit dem NEUEN Bein um den Relay-
        // Slot. Erst die Bindung weg, dann das Bein zu (ui=null → kein
        // onOwnReset mehr ins alte VM); [L9]-Vault bleibt versiegelt, das
        // Bein öffnet sich wieder mit dem nächsten MODE_OWN-Durchlauf.
        val bridge = ownBridge
        ownBridge = null
        bridge?.ui = null
        bridge?.stopOwnMode()
        transport.stop()
        (transport as? WearConnectionAware)?.let { it.onConnectionChanged = null }
        transport.onFrame = null
        transport.onFile = null
        onPlayBytes = null
    }

    // ── Frames eingehend ────────────────────────────────────────────────────

    /** Ein P2W-Frame-JSON anwenden (Transport-Rückweg; JVM-Test-Einstiegspunkt). */
    fun handleFrame(json: String) {
        val frame = WearFrameCodec.decode(json) ?: return // unbekannt/kaputt → still
        when (frame) {
            is P2WChatSnapshot -> {
                _msgs.value = WearChatStoreRules.applySnapshot(frame)
                _agent.value = frame.agent
                _snapshotSeen.value = true
                _offlineHint.value = false
                pruneVoiceCache(_msgs.value)
            }
            is P2WChatDelta -> {
                // CAS-Sync (Jäger4 F4-Familie): Delta-Spiegel vs. Eigen-Bein-
                // Appends über Fäden — kein Stale-Stand schreibt zurück.
                var before: List<ChatMsgInfo> = emptyList()
                val after = _msgs.updateAndGet {
                    before = it
                    WearChatStoreRules.applyDelta(it, frame)
                }
                _agent.value = frame.agent
                _offlineHint.value = false
                announceIncoming(before, after)
                pruneVoiceCache(_msgs.value)
            }
            is P2WVoiceReady -> handleVoiceReady(frame)
            is P2WPinConfig -> {
                val material = WearPinGate.material(frame)
                pinMaterial = material
                _pinGate.value = PinGateState(
                    active = material.active,
                    unlocked = _pinGate.value.unlocked,
                )
            }
            is P2WOfflineHint -> {
                // Handy kennt Agent/Relay nicht — ehrliche Zeile (Spec §2/§5).
                _offlineHint.value = true
            }
            is P2WPairConfig -> {
                pairing?.onPairConfig(frame)
                // H-2 (Welle 12): cfg-Empfang im own-Bereitschaftszustand
                // (Erst-Provision, Mode kam VOR der Konfig) startet den
                // Eigen-Bein-Nachzieh — Reihenfolge-unempfindlich beidseitig.
                ownBridge?.ownConfigArrived()
            }
            is P2WMode -> {
                pairing?.onMode(frame)
                when (frame.mode) {
                    P2WMode.MODE_OWN -> runCatching {
                        ensureOwnBridge()?.startOwnModeWhenReady()
                    }.onFailure { e ->
                            runCatching {
                                Log.w(TAG, "own-bein start: ${e.javaClass.simpleName}")
                            }
                        }
                    P2WMode.MODE_MIRROR -> {
                        // §6: eigenes Bein sauber schließen (onOwnReset räumt
                        // den RAM-Verlauf; status ruht auf null = Spiegel-Welt).
                        ownBridge?.stopOwnMode()
                        _ownStatus.value = null
                    }
                    else -> {}
                }
            }
            else -> {}
        }
    }

    // ── Verbindung ──────────────────────────────────────────────────────────

    private fun handleConnection(up: Boolean) {
        if (!up) {
            // Voice-Bytes sind Transport-Güter (RAM-only, Anzeige-Sitzung) — weg
            // mit der Verbindung; die Chat-Liste bleibt als letztes Spiegelbild.
            synchronized(bytesLock) {
                voiceBytes.clear()
                pendingPlayId = null
            }
            _voiceWaiting.value = emptySet()
            _voiceReady.value = emptySet()
        }
        _connection.value = up
    }

    // ── Senden ──────────────────────────────────────────────────────────────

    /**
     * Nutzer-Text (W2PTextSend). KEIN optimistisches Bubl-Einfügen: das Handy
     * spiegelt die eigene Bubble über den Delta-Weg zurück (Spec §3, state-Kette).
     */
    fun sendText(text: String) {
        if (text.isBlank()) return
        val trimmed = text.trim()
        val bridge = ownBridge
        if (bridge != null && bridge.active) {
            // Eigen-Modus (roadmap §5): das eigene Bein schickt chat.send.enc
            // zum Agenten ([L7]-Gate im Client — offline/zu gate → Spool).
            // Der M1-Spiegel-Sendenweg ruht dort bewusst (§6, keine Doppel-
            // Quellen); REFUSED → ehrliche failed-Bubble statt Spiegel-Lüge.
            val outcome = bridge.sendOwnText(trimmed)
            if (outcome != null) {
                // CAS-Sync (Jäger4 F4): UI-Faden schreibt, Relay-Fäden lesen
                // und fügen hinzu — kein Lost-Update über die Bubble-Welt.
                _msgs.updateAndGet { WearOwnChatStore.appendOwnBubble(it, outcome.msgId, trimmed, clock()) }
                if (outcome.result == WearRelaySendResult.REFUSED) {
                    _msgs.updateAndGet { WearOwnChatStore.markOwnSent(it, outcome.msgId, ok = false) }
                }
                return
            }
        }
        runCatching { transport.sendFrame(WearFrameCodec.encodeTextSend(nextClientMsgId(), trimmed)) }
            .onFailure { e ->
                // [L4]-Redaktion (Jäger1 F6-Verband): NUR die Kurzel — die
                // e.message-Fassade kann künftigen Transport-Inhalt tragen.
                Log.w(TAG, "sendText-Verlust (sendFrame): ${e.javaClass.simpleName}")
            }
    }

    /**
     * Fertiges Diktat senden: W2PVoiceSend + Datei (Spec §3 — fileId =
     * clientMsgId). [onUpload] = Ergebnis des Datei-Kanals — der Screen
     * löscht die Recorder-Datei danach („Datei nach Upload löschen“).
     */
    fun sendVoice(bytes: ByteArray, onUpload: (Boolean) -> Unit = {}) {
        val id = nextClientMsgId()
        transport.sendFrame(WearFrameCodec.encodeVoiceSend(id, VOICE_MIME, bytes.size.toLong()))
        transport.sendFile(id, bytes, onUpload)
    }

    /**
     * Voice-Bubble hören (1. Tap): Bytes vorhanden → sofort [onPlayBytes];
     * sonst W2PPlaybackRequest + Wartezustand — und das Byte-Eintreffen
     * spielt automatisch (2. Tap im Screen = Stop; kein Zustand hierfür).
     */
    fun requestPlayback(serverMsgId: String) {
        // W31-R4: Cache-Blick + Pendier-Set + Waiting-Buchung ATOMAR unter
        // [bytesLock] — der Bytes-Eingang ([handleFileBytes], Bein-Faden) kann
        // das Fenster weder zwischen Miss und Pendier-Set interlieren (kein
        // verlorenes Auto-Play) noch zwischen Pendier-Set und Waiting-Buchung
        // (kein stehengebliebener Warte-Merker, dessen Entferner-Zug bereits
        // gelaufen ist).
        val bytes = synchronized(bytesLock) {
            voiceBytes[serverMsgId] ?: run {
                pendingPlayId = serverMsgId
                _voiceWaiting.update { it + serverMsgId }
                null
            }
        }
        if (bytes != null) {
            onPlayBytes?.invoke(serverMsgId, bytes)
            return
        }
        // CAS-Sync (W31-R4, Jäger4-F4-Parität): die Waiting/Ready-Set-Züge
        // laufen getrennt-korrekt (RMW über `.value = .value ± …` verliert
        // sonst Concurrent-Flops über Bein-Faden × Main-Faden).
        transport.sendFrame(WearFrameCodec.encodePlaybackRequest(serverMsgId))
    }

    // ── PIN-Gate ────────────────────────────────────────────────────────────

    /**
     * PIN prüfen (Screen-Ruf bei „✓“): true = Gate offen (bis zum nächsten
     * App-Öffnen), false = falsche/inaktive Eingabe (Screen zeigt Hinweis).
     */
    fun applyPin(pin: String): Boolean {
        val material = pinMaterial ?: return false
        if (!WearPinGate.verify(material, pin)) return false
        _pinGate.value = _pinGate.value.copy(unlocked = true)
        return true
    }

    // ── Intern ──────────────────────────────────────────────────────────────

    /**
     * Neue eingehende Agent-Bubbles (Delta-add) → 1x kurz vibrieren (EINE
     * Störung je Delta, nie je Bubble-Stapel) + ReadUp je serverMsgId
     * (Spec §2 W2PReadUp — Handy meldet das chat.read-Äquivalent intern).
     */
    private fun announceIncoming(before: List<ChatMsgInfo>, after: List<ChatMsgInfo>) {
        val newIncoming = after.filter { candidate ->
            !candidate.fromUser && before.none { it.serverMsgId == candidate.serverMsgId }
        }
        if (newIncoming.isEmpty()) return
        onIncomingVibrate()
        // §6 (Jäger4 F11): der ReadUp gehört dem M1-SPIEGEL — im Eigen-Modus
        // KEIN Spiegel-Frame (Handy kennt die own-leg msg_id nicht); die lokale
        // Gelesen-Welt bleibt, die Vibration bleibt (Uhr-lokale Welt).
        val mirrorReadUp = ownBridge?.active != true
        for (msg in newIncoming) {
            if (mirrorReadUp) {
                transport.sendFrame(WearFrameCodec.encodeReadUp(msg.serverMsgId))
            }
        }
        // W30-W14 (D1-F3): der ReadUp-Rückschreib läuft NUR noch CAS-basiert
        // aus dem JETZT aktuellen Stand — der Sendeweg darüber (Netz-IO am
        // Spiegel-Bein) öffnete das Fenster, in dem ein Concurrent-Append
        // (Senden-/Relay-Faden) vom Stale-Snapshot `current` verworfen wurde
        // (das verlorene-Bubble-Symptom der Jäger-F4-Welt). Kein Plain-Write
        // zurück in `_msgs` mehr.
        _msgs.updateAndGet { stand ->
            var s = stand
            for (msg in newIncoming) s = WearChatStoreRules.applyReadUp(s, msg.serverMsgId)
            s
        }
    }

    private fun handleVoiceReady(frame: P2WVoiceReady) {
        val hasBytes = synchronized(bytesLock) { voiceBytes.containsKey(frame.serverMsgId) }
        // W31-R4: CAS statt RMW (.value = .value ± … verliert Concurrent-Flops
        // über Bein-Faden × Main-Faden [requestPlayback]).
        _voiceWaiting.update { if (hasBytes) it - frame.serverMsgId else it + frame.serverMsgId }
        if (hasBytes) {
            _voiceReady.update { it + frame.serverMsgId }
        }
    }

    /**
     * Datei-Bytes (Datei-Kanal, fileId = serverMsgId): RAM-Cache (Cap — die
     * NEUESTEN bleiben), Waiting→Ready; ausstehende Play-Intention wird
     * automatisch ausgeliefert („1. Tap = Abspielen“ über die Wartezeit).
     */
    private fun handleFileBytes(fileId: String, bytes: ByteArray) {
        synchronized(bytesLock) {
            voiceBytes[fileId] = bytes
            while (voiceBytes.size > VOICE_BYTES_CAP) {
                val oldest = voiceBytes.keys.firstOrNull() ?: break
                voiceBytes.remove(oldest)
                _voiceReady.update { it - oldest } // W31-R4: CAS statt RMW
            }
        }
        _voiceWaiting.update { it - fileId }  // W31-R4: CAS statt RMW
        _voiceReady.update { it + fileId }    // W31-R4: CAS statt RMW
        val deliver = synchronized(bytesLock) {
            val target = pendingPlayId
            if (target == fileId) {
                pendingPlayId = null
                bytes
            } else {
                null
            }
        }
        if (deliver != null) {
            onPlayBytes?.invoke(fileId, deliver)
        }
    }

    /** Snapshot/Delta-Nacharbeit: Bytes/Warte-Zustände auf die Liste zuschneiden. */
    private fun pruneVoiceCache(msgs: List<ChatMsgInfo>) {
        val ids = msgs.filter { it.voice != null }.map { it.serverMsgId }.toSet()
        synchronized(bytesLock) {
            voiceBytes.keys.retainAll(ids)
        }
        _voiceWaiting.update { it intersect ids } // W31-R4: CAS statt RMW
        _voiceReady.update { it intersect ids }   // W31-R4: CAS statt RMW
    }

    /**
     * clientMsgId der Uhr: „w“ + clock + laufende Nummer — kollidiert
     * niemals mit der reservierten TCP-Kennung „frame“ (reservierter
     * JSON-Tag, Handy-Ids tragen „local-“ bzw. Broker-ids).
     */
    private fun nextClientMsgId(): String = synchronized(this) {
        idSeq++
        "$CLIENT_ID_PREFIX${clock()}-$idSeq"
    }
}
