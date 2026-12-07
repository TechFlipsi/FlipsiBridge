@file:OptIn(ExperimentalMaterial3Api::class)

package com.hermesandroid.bridge.ui.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import com.hermesandroid.bridge.R
import com.hermesandroid.bridge.chat.CallHistoryPrefs
import com.hermesandroid.bridge.chat.ChatHistoryStore
import com.hermesandroid.bridge.chat.ChatRestoreGateRules  // Restore-Gatter-Soll (Heil-Load)
import com.hermesandroid.bridge.chat.GlobalSearchRules
import com.hermesandroid.bridge.chat.HistorySeal  // P24: SealBreach-Fang (Restore/Backfill)
import com.hermesandroid.bridge.chat.SearchIndex
import com.hermesandroid.bridge.BuildConfig
import com.hermesandroid.bridge.client.CallRules
import com.hermesandroid.bridge.client.ChatBackfillRules
import com.hermesandroid.bridge.client.ChatStatusRank
import com.hermesandroid.bridge.client.ChatSendQueueRules
import com.hermesandroid.bridge.client.RelayClient
import com.hermesandroid.bridge.executor.ActionExecutor
import com.hermesandroid.bridge.media.MediaProtocol
import com.hermesandroid.bridge.media.VoiceMemoRecorder
import com.hermesandroid.bridge.security.CapabilityGate
import com.hermesandroid.bridge.ui.FlipsiColors
import com.hermesandroid.bridge.ui.components.AgentStatusDot
import com.hermesandroid.bridge.ui.assistant.AssistantShareBus
import com.hermesandroid.bridge.ui.call.CallActiveStrip
import com.hermesandroid.bridge.ui.call.CallAudioRoute
import com.hermesandroid.bridge.ui.call.CallOutgoingOverlay
import com.hermesandroid.bridge.ui.call.CallRingingOverlay
import com.hermesandroid.bridge.ui.call.CallSpeechRecognizer
import com.hermesandroid.bridge.ui.rules.LocalWindowSizeClass
import com.hermesandroid.bridge.ui.rules.WindowFoldRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Inhaltsverzeichnis (Abschnitte, keine Zeilennummern):
 * Anrufe: callTalkStart, callTalkStop, callScreengrabExecute, callScreengrabTap, callSendSttTurn, callToggleHandsFree
 * Verlauf: ConversationBody, ConversationSearchBar, ConversationSearchResults, callDedupeText, formatTimestamp
 * Senden: submitQuoted, submitMedia, sendPickedUri, submitVoiceFile, toggleVoice, startVoiceHold, endVoiceHold, cancelVoiceRecording
 * Sonstiges: ChatScreen, AgentListBody, ConversationHeader, formatElapsed, screengrabDownscaleBytes, SendErrorBanner, FpCheckNotice, mediaKindRes, openAgent, closeConversation, ChatVoiceRecorderKeeper, AgentListRow
 */

/**
 * Chat-Screen (Route 2): Agenten-Liste mit Online-Punkt und Nachrichten-
 * Vorschau; je Agent eine eigene Conversation (Verlauf + Eingabe-Leiste +
 * Senden-Button).
 *
 * PH2-MERGE: REAL-Daten aus dem Relay — Agenten-Liste aus dem relay.state-
 * Hallo-Frame (RelayClient.agents), eingehende Agenten-Antworten aus den
 * chat.event-Frames (RelayClient.chatEvents), Senden via POST /chat
 * (RelayClient.sendChat). Liefert das Relay keine Agenten, zeigt die Liste
 * den ehrlichen Leerzustand (kein Demo-Fallback mehr).
 */
@Composable
fun ChatScreen(
    padding: PaddingValues,
    // Der Herz-Tap öffnet DIREKT das Unterstützen-Sheet im Chat
    // (ConversationBody) — kein Umweg über die Einstellungen.
    // Optionaler Öffnen-Wunsch aus dem Dashboard —
    // ein Tap auf einen Agenten-Slot startet hier DIREKT in der Conversation
    // dieses Agenten (statt der Liste). Einmalig: der Konsum-Callback räumt
    // den Pending-Merker in BridgeScreen ab, ein späterer Chat-Tab-Besuch
    // landet wieder auf der Agenten-Liste.
    openAgentId: String? = null,
    onOpenedAgent: () -> Unit = {},
    // „Conversation offen“ nach oben melden —
    // BridgeScreen versteckt die untere NavigationBar, solange eine offene
    // Conversation den Chat beansprucht (Platz für Bubbles + Composer), und
    // holt sie beim Verlassen (Liste/Tab-Wechsel) sofort zurück.
    onConversationOpen: (Boolean) -> Unit = {},
    // ── Wahre Auswahl-Spiegel-Ebene (Lane-B-Verband je EXPANDED) ─────────────
    // Der 2-Spalten-Verband (AgentListPane links) trägt den
    // Spiegel-Merker chatAgentChoice; die WAHRE Auswahl lebt HIER
    // (selectedAgentId — auch der Agenten-Wechsel aus der rechten
    // Conversation via Back muss den linken Ember-Slot räumen). Der Rück-
    // Verband meldet die wahre agentId je Composition (SideEffect — dasselbe
    // Muster wie onConversationOpen; null = Liste, keine offene Conversation).
    // Default = KEIN Verband: der Handy-Pfad (einspaltig) verhält sich exakt
    // wie bisher; je expanded bindet BridgeScreen den Spiegel (aktiviert NUR
    // je Falt-Verband chatTwoPane).
    onSelectedAgentChange: (String?) -> Unit = {},
) {
    // PH2-MERGE: echte Agenten-Liste vom Relay; leer = ehrlicher Leerzustand.
    val relayAgents by RelayClient.agents.collectAsState()
    val chatEvents by RelayClient.chatEvents.collectAsState()
    // B5 (Multi-Gerät): Sync-Echo fremder eigener Nachrichten + Anmelde-Tor-Frame.
    val chatSyncEvents by RelayClient.chatSyncEvents.collectAsState()
    // B6 (Multi-Gerät): Backfill-Verband (dezent, nicht blockierend).
    val backfillSyncing by RelayClient.backfillSyncing.collectAsState()
    val backfillEpochs by RelayClient.backfillEpochs.collectAsState()
    val statusSnapshot by RelayClient.statusSnapshot.collectAsState()
    // PH2-T10: Zustell-/Lese-Status je msg_id + Arbeitsstatus je Agent.
    val chatStatus by RelayClient.chatStatus.collectAsState()
    val agentWorking by RelayClient.agentWorking.collectAsState()
    // Gateway-Modell-Katalog je agent (agent.models-Frames) —
    // die Sendeklammer (submitQuoted) bindet die Auswahl an die Server-Liste:
    // sendbar ist ALLEIN ein exakter Listen-Wert → getippte Namen (stale
    // Prefs alter Versionen) erreichen den Relay-Weg technisch nicht mehr.
    val agentModelsForSend by RelayClient.agentModels.collectAsState()
    // MEDIA-T1: empfangene Agenten-Medien + Upload-Fortschritt je media_id.
    val chatMedia by RelayClient.chatMediaEvents.collectAsState()
    val mediaUploads by RelayClient.mediaUploads.collectAsState()
    // MEDIA-T1: Picker-Lese-Scope (URI-Bytes auf IO, UI-Update auf Main).
    val context = LocalContext.current
    val mediaScope = rememberCoroutineScope()

    // Kein Demo-Fallback — erfundene „Agent 1-3“-
    // Einträge und Beispiel-Verläufe lügen über den Kopplungsstand. Ohne
    // Relay-Agenten zeigt die Liste den ehrlichen Leerzustand (siehe
    // AgentListBody), der Verlauf startet leer.
    val agents = relayAgents.map { entry ->
        ChatAgent(
            id = entry.agentId.hashCode(),
            name = entry.displayName,
            online = entry.online,
            agentId = entry.agentId,
        )
    }

    // PH2-T10: Zuordnung eigene lokale Nachricht → Broker-msg_id (die App
    // bekommt sie aus der POST-/chat-Antwort).
    // Zustell-Chips mit rememberSaveable + Saver: die Chip-Stände (bis
    // delivered/read des Brokers) überleben die Rotation.
    var msgIdByLocalId by rememberSaveable(stateSaver = MsgIdByLocalIdSaver) {
        mutableStateOf(mapOf<Long, String>())
    }

    // Fehlgeschlagene lokale Sends je local_id merken — der Chip zeigt
    // '✕ Fehlgeschlagen', obwohl nichts rausging.
    // Bewusst AUCH saveable: nach einer Rotation wäre der Chip sonst wieder
    // grün, obwohl der Send endgültig gescheitert ist.
    var failedLocalIds by rememberSaveable(stateSaver = FailedLocalIdsSaver) {
        mutableStateOf(setOf<Long>())
    }

    // Send-Fehler je Agent (agentId → Meldung) — das Banner zeigt nur den
    // Fehler des AKTIVEN Agenten; onBack/Dismiss cleart genau den Eintrag
    // des Agenten (kein Leak in die nächste Conversation).
    // Saveable je Saver-Muster der Nachbarschaft — failedLocalIds (Chip ✕)
    // und der Fehlertext überleben das Drehen (sonst Banner weg, Grund
    // unsichtbar).
    var sendErrors by rememberSaveable(stateSaver = SendErrorsSaver) {
        mutableStateOf(mapOf<String, String>())
    }

    var selectedAgentId by rememberSaveable { mutableStateOf(-1) }
    // ── idBySeq-Kaskade (Sprung-Auflösung der globalen Suche) ───────────────
    // Je Zustell-Pfad (Disk-Restore, Backfill-Restore, Live-Append
    // chatEvents) sammelt die Schleife lokal „agentId:seq → lokale id“ und
    // schreibt sie EINMAL je Loop in die KASKADE — der Sprung-Resolver liest
    // sie, wenn ein Treffer keine msg_id trägt (Alt-Daten).
    // Die Map lebt je RelayClient-OBJEKT (prozess-eben) statt
    // plain remember — die Rotation wirft sie nicht mehr weg (die globalen
    // Sprünge der laufenden Session bleiben je Drehen auflösbar).
    val idBySeq by RelayClient.chatIdsBySeq.collectAsState()
    // C-Hook 3: offener globaler Sprung-Anker (Agent-Wechsel-Gate, KEIN
    // stiller Konsum) + bereits aufgelöste lokale Ziel-Id für den
    // ConversationBody-Verband (searchOpen/searchFocusTarget setzt der
    // Screen-Effekt selbst — Brücke wie historyPrependCount).
    // Saveable — der offene Anker überlebt die Rotation; der
    // Resolver-Effekt startet je Mount neu und konsumiert erst NACH der
    // Landung (der Anker wird nicht still weggeworfen je Drehen). Ziel-Id
    // ebenso (autoSaver-null ist im runtime-saveable erlaubt — null geht
    // requireCanBeSaved als leer durch).
    var pendingGlobalJump by rememberSaveable(stateSaver = JumpAnchorSaver) {
        mutableStateOf<GlobalSearchRules.JumpAnchor?>(null)
    }
    var globalJumpTargetId by rememberSaveable { mutableStateOf<Long?>(null) }
    // Verlauf startet leer — echte Nachrichten kommen aus dem Relay
    // (chatEvents/chatMedia-Einpflege unten). Kein Beispiel-Verlauf mehr.
    var messages by rememberSaveable(stateSaver = ChatMessageListSaver) { mutableStateOf(listOf<ChatMessage>()) }
    var inputText by rememberSaveable { mutableStateOf("") }
    // Wartender Share-/Panel-Prompt (wird unten vom
    // Zustell-Poller gefüllt; Composer-Öffnungs-Wipes übernehmen ihn).
    // Saveable — ein wartender Prompt überlebt die Rotation,
    // der Composer-Wipe übernimmt ihn wie beim Conversation-Open (Parität
    // des zugehörigen Verbands).
    var pendingSharePrompt by rememberSaveable { mutableStateOf<String?>(null) }

    // PH-FIX-CHAT-A (F1/J1): Bereits in `messages` übernommene chatEvents als
    // SCHLÜSSEL (chatId|ts) — NICHT als Positionszähler. Grund:
    // (a) der 200er-Cap von chatEvents (RelayClient.MAX_CHAT_EVENTS) lässt
    //     die Listengröße bei 200 einfrieren → ein auf `chatEvents.size`
    //     keyender Effekt startet nie wieder → alle weiteren Antworten
    //     erschienen STILL nicht mehr in der UI;
    // (b) ein positionsbasierter Zähler überlebt den Prozess-Tod via
    //     Saved-State und verwirft die ersten N NEUEN Events der nächsten
    //     Session (drop(N) auf die frische, leere Liste).
    //     Schlüssel sind an die Event-Identität gebunden: neue Session =
    //     neue chatId/ts = neue Schlüssel, nichts wird verworfen.
    //     saveable, damit eine Rotation die Events der Session nicht ein
    //     zweites Mal anhängt; Cap = MAX_CONSUMED_EVENT_KEYS (chatEvents
    //     selbst capped bei 200 — ältere Schlüssel können nicht mehr
    //     referenziert werden).
    var consumedEventKeys by rememberSaveable(stateSaver = ConsumedEventKeysSaver) {
        mutableStateOf(listOf<String>())
    }

    // ── B5/B6 (Multi-Gerät) — Konsum-/Prepend-Merker ─────────────────────────
    // B5: Sync-Echo-Konsum (eigene Merker-Kette — ein Echo und ein event können
    // je chatId+ts gleiche Schlüssel teilen? Nein: unterschiedliche ts; trotzdem
    // bewusst EIGENE Kette, der Loop-Schutz bleibt ablesbar).
    var consumedSyncKeys by rememberSaveable(stateSaver = ConsumedEventKeysSaver) {
        mutableStateOf(listOf<String>())
    }
    // B6: Prepend-Zähler je Agent-Hash — ConversationBody hält den Blickpunkt
    // (Index-Kompensation), statt ans Ende zu zerrn („Scroll-Position nicht
    // springen lassen"). Konsumiert je Zähreff, sonst stale. Der Stand lebt
    // je RelayClient-OBJEKT gehoist — der Backfill-Prepend riss je Rotation
    // den Blickpunkt (Zähler weg, Ans Ende zerrn wieder).
    val historyPrependCounts by RelayClient.historyPrependCounts.collectAsState()
    // B6: konsumierte Backfill-Epochen (Prepend je gelandeter Batch genau
    // EINMAL). Je RelayClient-OBJEKT gehoist — der je-Mount neu startende
    // Effekt liest den Konsum-Stand FRISCH aus dem Objekt (kein Re-Backfill
    // der gelandeten Epochen je Drehen, kein Doppel-Prepend).
    // Lese-/Mark-Pfad: RelayClient.backfillEpochsConsumed.value +
    // RelayClient.markBackfillEpochConsumed (frisch je Batch-Iteration).

    // PH-FIX-CHAT-A (F1): msg_id → elapsed_ms der zugehörigen Agenten-Antwort
    // (für 'Antwort nach X s') — wird direkt beim Übernehmen gefüllt, statt
    // über INCOMING_ID_BASE-Index-Basteln zu rechnen. Der 200er-Cap von
    // chatEvents (RelayClient) verschiebt damit keine Zuordnung mehr.
    var elapsedMsByMsgId by rememberSaveable(stateSaver = ElapsedMsByMsgIdSaver) {
        mutableStateOf(mapOf<Long, Long>())
    }

    // PH-FIX-CHAT-A (F1, Restore-Race): true sobald in dieser Session eine
    // eigene Nachricht angehängt wurde — der Disk-Restore darf die Live-
    // Einträge dann nicht mehr komplett ersetzen (sonst fliegt eine frisch
    // gesendete Nachricht aus der Anzeige, während ihr Persist-Versand noch
    // läuft; s. Restore-Merge im LaunchedEffect(historyRestored) unten).
    var liveMessagesPresent by remember { mutableStateOf(false) }

    // SIRS-02 (P2, Volltest 03.11.2026): Verlauf vom Disk-Store laden — der
    // Chat-Verlauf überlebt App-Restart/force-stop (vorher: „Noch keine
    // Nachrichten“ nach dem Neustart, Bubbles nur im rememberSaveable-Bundle).
    // Genau EINMAL je Prozess: der saveable Flag übersteht die Rotation — ein
    // erneutes Laden würde den In-Session-Verlauf (msgIdByLocalId-Chips,
    // frische Bubbles) durch den Disk-Stand ersetzen. Sichtbar erst hinter dem
    // AppLock-Gate (ChatScreen rendert nur nach Unlock).
    val historyContext = LocalContext.current
    var historyRestored by rememberSaveable { mutableStateOf(false) }
    // P24 (MERGE-LANE 18.11.): SealBreach-Fang — ein Siegel-Verstoß beim
    // Verlauf-Restore zeigt den FEHLERZUSTAND (Banner + Verlauf-löschen-Weg)
    // statt Coroutine-Crash. Saveable wie historyRestored (Konfig-Wechsel);
    // nach Prozess-Neustart läuft der Load erneut und meldet frisch.
    var historySealBreach by rememberSaveable { mutableStateOf(false) }
    // „Genau EINMAL je Prozess“ gilt je Gatter-Stand WEITER — der
    // Saveable-Soll-Faser zuliebe (chat/ChatRestoreGateRules, getestet)
    // darf GENAU EIN Heil-Load laufen, wenn
    // das Prozesstod-Bundle den Gatter-Flag TRUE restauriert, der Verlauf
    // aber LEER restaurierte (Saver-/Alt-Bundle-Form) — sonst verhungerte
    // der VOLL-Store für die ganze Screen-Lebenszeit hinter dem Early-
    // Return (H4-Klasse „leer trotz VOLL-Store“). Der Tried-Merker hält
    // den Heil-Load einmalig und öffnet KEINEN Reload-Loop (auch bei
    // leerer Platte nicht); er ist bewusst NICHT saveable — nach
    // Prozess-Neustart zählt der Load wieder als frischer Versuch.
    // PH-6: dezenter Suchindex-Aufbau-Hinweis (kein Blockieren; Fenster-Deckel
    // in der Hinweis-Effekt-Schleife unten — nie ein Ewigzähler).
    var searchIndexBuilding by remember { mutableStateOf(false) }
    // W4-FIX-JAG2 (C1): auch der Status-Snapshot der restaurierten Einträge
    // ist saveable — der Saver-Verband der anderen Maps (B8/B7/J1). Vorher
    // nur `remember`: die Rotation zerstörte die Map, während
    // `historyRestored` (saveable) TRUE blieb → kein erneuter Disk-Load →
    // die restaurierten Bubbles downgradeten auf den Leer-Chip (✓✓ → ✓),
    // obwohl die Disk-Zwillinge in `messages` (saveable) übrig blieben.
    var restoredStatusById by rememberSaveable(stateSaver = RestoredStatusSaver) {
        mutableStateOf<Map<Long, String>>(emptyMap())
    }
    // HAKEN-FIX (2): persistenter High-Water je local_id (saveable, Rotation) —
    // der HÖCHSTE je beobachtete Stand jeder msg_id-Bindung. Füllt die
    // Lücke, die die Live-Map-Eviction (>500 msg_ids, z. B. Medien-Chunks)
    // reißt: chatStatus[msg_id] fehlt danach (null), der Chip bleibt trotzdem
    // auf dem höchsten Stand (Fusion unten, Nie-unter-Höchststand).
    var statusHighWaterByLocalId by rememberSaveable(stateSaver = RestoredStatusSaver) {
        mutableStateOf<Map<Long, String>>(emptyMap())
    }
    // HAKEN-FIX (2): High-Water-Sammler — je chatStatus-Änderung (und je neuer
    // msg_id-Bindung, egal in welcher Reihenfolge) werden ALLE Bindungen
    // nachgezogen (nicht nur gerenderte: die Conversation kann zu sein, wenn
    // der Read-Frame eintrifft). Fuse = rang-monotone Anhebung, failed
    // (Sweep) blockt wie live, read heilt.
    LaunchedEffect(chatStatus, msgIdByLocalId) {
        if (msgIdByLocalId.isEmpty()) return@LaunchedEffect
        var raised: MutableMap<Long, String>? = null
        for ((localId, msgId) in msgIdByLocalId) {
            val live = chatStatus[msgId] ?: continue
            val current = statusHighWaterByLocalId[localId]
            val fused = ChatStatusRank.fuse(current, live)
            if (fused != null && fused != current) {
                (raised ?: HashMap<Long, String>()).also { it[localId] = fused }
                    .let { raised = it }
            }
        }
        raised?.let { statusHighWaterByLocalId = statusHighWaterByLocalId + it }
    }
    // Gatter-Soll über die reine Faser chat/ChatRestoreGateRules
    // (JVM-getestet). Der saveable Flag kann TRUE
    // restaurieren (Prozesstod-Bundle), während der Verlauf LEER restauriert
    // (Saver-/Alt-Bundle-Form); der frühere unbedingte Early-Return
    // verhungerte dann den EINZIGEN Disk-Load der Screen-Lebenszeit
    // („leer trotz VOLL-Store“). GENAU EIN Heil-Load für diesen Shape,
    // alle anderen Pfade byte-identisch; KEIN Reload-Loop (Tried-Merker).
    var historyRestoreTried by remember { mutableStateOf(false) }
    LaunchedEffect(historyRestored, messages.isEmpty()) {
        if (!ChatRestoreGateRules.shouldLoad(
                gateRestored = historyRestored,
                gateTried = historyRestoreTried,
                messagesEmpty = messages.isEmpty(),
            )
        ) {
            return@LaunchedEffect
        }
        historyRestoreTried = true
        // P24 (MERGE-LANE 18.11.): SealBreach-FANG — loadAll/loadStatuses sind
        // fail-closed (Verlauf-Laden verweigert laut HistorySeal.readGuard
        // ehrlich LAUT statt Stilltode). Der Fang hält den Screen lebendig:
        // FEHLERZUSTAND (Banner + Verlauf-löschen-Weg) statt Coroutine-Crash,
        // der Live-Verband läuft verlaufslos weiter. historyRestored wird
        // trotzdem gesetzt → kein Reload-Loop je Rekombposition.
        val (entries, statusByMsgId) = try {
            // HAKEN-FIX (1): der Side-Car (Platte = höchster bekannter Chip-Stand
            // je msg_id) wandert in denselben IO-Sprung wie der Verlaus-Load.
            withContext(Dispatchers.IO) {
                val root = ChatHistoryStore.root(historyContext.applicationContext)
                ChatHistoryStore.loadAll(root) to ChatHistoryStore.loadStatuses(root)
            }
        } catch (breach: HistorySeal.SealBreach) {
            historySealBreach = true
            null to emptyMap()
        }
        if (entries != null && entries.isNotEmpty()) {
            var nextId = RESTORED_ID_BASE
            val restored = ArrayList<ChatMessage>(entries.size)
            val statusById = HashMap<Long, String>()
            // HAKEN-FIX (1): msg_id-Bindungen der Disk-Zwillinge — der Restore
            // baut die Platte↔Broker-Kette wieder auf: restaurierte Chips
            // hören ab JETZT auf dieselben chat.status-Frames wie
            // Live-Bubbles (msgIdByLocalId-Verband; Spool-Re-Flush nach
            // Reconnect trifft sie live).
            val restoredMsgIdByLocalId = HashMap<Long, String>()
            // seq→id der restaurierten Zeilen — lokal
            // sammeln, EIN Write nach der Schleife (Sprung-Auflösung Alt-Daten).
            val builtIdsBySeq = HashMap<String, Long>()
            // PH-FIX-CHAT-A (F1, Restore-Race): Dedup-Schlüssel des Disk-
            // Standes — Live-Einträge mit gleichem Schlüssel werden beim
            // Merge unten gedroppt (ihr persistiertes Zwilling liegt schon
            // in `restored`), noch NICHT persistierte bleiben stehen.
            val restoredKeys = HashSet<String>(entries.size)
            for (entry in entries) {
                val id = nextId++
                // seq = Store-Zeilen-Identität je Agent.
                builtIdsBySeq["${entry.agentId}:${entry.seq}"] = id
                // W4-B (Zitieren): EIGENE Bubbles persistieren den Zitat-Draht-
                // Text (Platte-Wahrheit, s. submitQuoted) — der Restore faltet
                // ihn zurück in reine Antwort + ChatQuote-Snapshot, damit die
                // restaurierte Bubble wie die Live-Bubble rendern (Zitat-Block
                // über der Antwort). Agenten-Bubbles bleiben Echo (nie gefaltet).
                val restoredWire = if (!entry.fromAgent) {
                    ChatQuoteRules.splitWireText(entry.text)
                } else null
                // Die Platte trägt den Bubble-Text
                // von Media-Verweisen mit PERSIST-Sprache-Label („Foto“/„Video“)
                // — der Restore baut die Zeile aus mediaKindRes je LOCALE neu,
                // damit ein Sprachwechsel nicht den eingefrorenen Literal zeigt
                // (ohne Persist-Metadaten: ehrlich der Disk-Text).
                val mediaLabelText = entry.mediaKind?.let { kind ->
                    entry.mediaName?.let { name ->
                        val label = historyContext.getString(mediaKindRes(kind))
                        "[$label] $name" +
                            (entry.mediaSize?.let { " (${MediaProtocol.formatBytes(it)})" } ?: "")
                    }
                }
                restored.add(
                    ChatMessage(
                        id = id,
                        agentId = entry.agentId.hashCode(),
                        fromAgent = entry.fromAgent,
                        text = restoredWire?.reply ?: mediaLabelText ?: entry.text,
                        time = entry.time,
                        // Datum-Chip: die Platte trägt nur HH:mm —
                        // restaurierte Einträge bleiben OHNE Tages-Schlüssel
                        // (kein erfundenes Datum; sie bekommen einfach keinen
                        // Chip, Live- und künftige persistierte Einträge schon).
                        // MEDIA-T1: persistierte Media-Verweise (Pfad kann nach
                        // App-Update/Device-Wechsel weg sein → Text-Label bleibt).
                        media = entry.mediaKind?.let { kind ->
                            ChatMediaInfo(
                                mediaId = entry.mediaId ?: "",
                                kind = kind,
                                name = entry.mediaName ?: entry.text,
                                mime = entry.mediaMime ?: "",
                                size = entry.mediaSize ?: 0L,
                                localPath = entry.mediaPath?.takeIf { java.io.File(it).exists() } ?: "",
                            )
                        },
                        quoted = restoredWire?.let { wire ->
                            ChatQuote(
                                fromAgent = wire.fromAgent,
                                // Restoremögliches Maximum: Ursprung + Zitat-Text
                                // (Draht trägt keinen Namen — Label „Du“/„KI“).
                                senderName = "",
                                text = wire.quoteText,
                            )
                        },
                        // Call-Einträge (kind=call) restaurieren
                        // als Anruf-Bubble/Verpasst-Zeile — Anzeige baut das
                        // Widget je Locale aus den Feldern.
                        call = entry.callInfo?.let { info ->
                            ChatCallInfo(
                                direction = info.direction,
                                missed = info.missed,
                                durationSec = info.durationSec,
                            )
                        },
                    ),
                )
                restoredKeys.add(
                    // Call-Einträge dedupen über ihre Call-Felder —
                    // leerer Text würde zwei Anrufe derselben Minute zu
                    // Zwillingen machen (ein Verlauf fände den anderen weg).
                    ChatTimelineMerge.dedupeKey(
                        entry.agentId.hashCode(), entry.fromAgent,
                        callDedupeText(entry.text, entry.callInfo), entry.time,
                    ),
                )
                // HAKEN-FIX (1): Chip des Zwilling-Senders ⊔ Side-Car-Höchst-
                // stand (Platte trägt den höchsten bekannten Stand — der
                // reine Sendezeit-Snapshot (null = 1 Haken) allein war der
                // Neustart-Kipp). failed-Schranke des Side-Cars bleibt,
                // read heilt (Parität: ChatStatusRank).
                val entryMsgId = entry.msgId?.takeIf { it.isNotBlank() }
                entryMsgId?.let { restoredMsgIdByLocalId[id] = it }
                val diskChip = ChatStatusRank.fuse(
                    entry.status,
                    entryMsgId?.let { msgId -> statusByMsgId[msgId] },
                )
                diskChip?.let { statusById[id] = it }
            }
            // Sendet Besitzer, bevor der IO-Load
            // fertig ist, flog die Nachricht vorher aus der Anzeige (das
            // `messages = restored` ersetzte die komplette Liste). Jetzt:
            // Disk-Stand + die Live-Einträge dieser Session, die noch NICHT
            // auf der Platte liegen (Dedupe über restoredKeys).
            messages = if (liveMessagesPresent) {
                // W4-B (Zitieren): Live-Bubbles mit Antwort-Verweis dedupen
                // über ihren DRAHT-Text (so steht der Zwilling auf der Platte)
                // — im Restore-Race (Persist-Write schafft es in den Load)
                // würden reply-Text vs. Draht-Text sonst Dubletten bauen.
                restored + messages.filter { live ->
                    val liveKey = if (live.quoted != null) {
                        ChatTimelineMerge.dedupeKey(
                            live.agentId, live.fromAgent,
                            ChatQuoteRules.wireText(live.text, live.quoted),
                            live.time,
                        )
                    } else {
                        // Call-Live-Zeilen dedupen über ihre Call-
                        // Felder (Parität zum Platte-Schlüssel oben).
                        ChatTimelineMerge.dedupeKey(
                            live.agentId, live.fromAgent,
                            callDedupeText(live.text, live.call), live.time,
                        )
                    }
                    liveKey !in restoredKeys
                }
            } else {
                restored
            }
            restoredStatusById = statusById
            // HAKEN-FIX (1): die restaurierten Bindungen schalten die Chip-
            // Live-Kette wieder an (id-Raum getrennt: live < RESTORED_ID_BASE
            // ≤ restored — keine Kollision im msgIdByLocalId-Verband).
            if (restoredMsgIdByLocalId.isNotEmpty()) {
                msgIdByLocalId = msgIdByLocalId + restoredMsgIdByLocalId
            }
            // EIN Write je Restore-Loop (Objekt-Kaskade).
            RelayClient.addChatIdsBySeq(builtIdsBySeq)
        }
        historyRestored = true
    }

    // PH-6 (MERGE-LANE 18.11.): Volltext-Suchindex primen (Lazy-Hook —
    // Hintergrund-IO-Executor, NIE blockierend, noop wenn schon geprimt) und
    // den dezenten Aufbau-Hinweis führen: RAM-Index leer, WÄHREND Verlauf-
    // Dateien existieren (und kein Siegel-Verstoß die Meldung trägt) = Aufbau
    // läuft. EINE Zeile, kein Blockieren, Fenster-Deckel ~10 s (kein Ewigzähler;
    // leeres Verlauf zeigt nie einen Aufbau-Hinweis).
    LaunchedEffect(historyRestored) {
        if (!historyRestored) return@LaunchedEffect
        ChatHistoryStore.ensureSearchIndexAsync(ChatHistoryStore.root(historyContext.applicationContext))
        val indexRoot = ChatHistoryStore.root(historyContext.applicationContext)
        var ticks = 0
        while (ticks < 6) {
            val files = indexRoot.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            val building = !historySealBreach &&
                files?.isNotEmpty() == true &&
                ChatHistoryStore.searchIndexEntryCount() == 0
            searchIndexBuilding = building && ticks < 5
            if (!searchIndexBuilding) break
            kotlinx.coroutines.delay(2_000L)
            ticks++
        }
        searchIndexBuilding = false
    }

    // PH-FIX-CHAT-A (F1, Sortierung): Agenten-Antworten beim EINTREFFEN in
    // dieselbe Verlaufsliste übernehmen. Die alte Composition-Konkatenation
    // (messages + incomingMessages) hängt jede eigene Nachricht ÜBER alle
    // bis dahin empfangenen Agenten-Antworten (Live-Anzeige falsch sortiert;
    // nach Restart korrekt, weil der Disk-Store nach seq sortiert). Der
    // Relay liefert WS-Frames geordnet → Ankunfts-Reihenfolge = chronologisch.
    // Bewusst NACH dem Disk-Restore (historyRestored-Gate): Frames, die vor
    // dem Restore empfangen wurden, liegen schon persistiert in der Liste —
    // ChatTimelineMerge.freshUnseen filtert diese Dubletten heraus.
    // Der Key ist die LISTE selbst (Identität ändert sich mit JEDEM
    // Frame — auch wenn die Größe am 200er-Cap eingefroren bleibt), plus
    // historyRestored. Konsumiert wird per Event-Schlüssel (chatId|ts),
    // NICHT per Positions-Zähler — der Cap verschiebt Positionen, und ein
    // stale Zähler nach Prozess-Tod (Saved-State) verwürfe sonst die ersten
    // N NEUEN Events der nächsten Session.
    LaunchedEffect(chatEvents, historyRestored) {
        if (!historyRestored) return@LaunchedEffect
        val consumed = consumedEventKeys.toHashSet()
        val fresh = chatEvents.filterNot { event ->
            ChatTimelineMerge.eventKey(event.chatId, event.ts) in consumed
        }
        if (fresh.isEmpty()) return@LaunchedEffect
        // Restore-Dedupe NUR gegen die restaurierten Disk-Zwillinge
        // (id ≥ RESTORED_ID_BASE): Frames von vor dem Restore. Live
        // übernommene Nachrichten sind bereits über consumedEventKeys
        // abgedeckt — ein legitimer Doppeltext (gleiche Minute) bleibt so
        // erhalten (frühere dedupe-gegen-ALLES-Variante hätte ihn gefressen).
        val restoredTwins = messages.filter { it.id >= RESTORED_ID_BASE }
        val unseen = ChatTimelineMerge.freshUnseen(
            restoredTwins,
            fresh,
            agentIdOf = { it.agentId.hashCode() },
            textOf = { it.text },
            timeOf = { formatTimestamp(it.ts) },
        )
        if (unseen.isNotEmpty()) {
            var nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
            val appended = unseen.map { event ->
                ChatMessage(
                    id = nextId++,
                    agentId = event.agentId.hashCode(),
                    fromAgent = true,
                    text = event.text,
                    time = formatTimestamp(event.ts),
                    // Datum-Chip: Tages-Schlüssel der Antwort.
                    date = ChatDateRules.dayKey(event.ts),
                )
            }
            messages = messages + appended
            // seq der Live-Ankömmlinge = Persist-ts
            // (RelayClient.persistChatBubble schreibt Entry.seq = ts) — lokal
            // je Event sammeln, EIN Write je Ankommens-Batch: frische Treffer
            // (inkrementeller Index-Feed) bleiben springbar.
            val builtIdsBySeq = HashMap<String, Long>()
            unseen.zip(appended).forEach { (event, msg) ->
                builtIdsBySeq["${event.agentId}:${event.ts}"] = msg.id
            }
            // EIN Write je Ankommens-Batch (Objekt-Kaskade).
            RelayClient.addChatIdsBySeq(builtIdsBySeq)
            // Vorlesen je Agent-Pref vorlesen_<agentId> —
            // angeschaltet = jede frisch übernommene Agenten-Antwort wird vom
            // GERÄT vorgelesen (Android-TTS-Singleton, Queue statt Überlappung). Der Prefs-Stand
            // wird bewusst ZUR LAUFZEIT gelesen (nicht gecached): der Regler im
            // ChatModelSheet wirkt sofort auf die nächste Antwort. Medien-Bubbles
            // kommen über den chatMedia-Verband und werden nicht vorgelesen.
            unseen.zip(appended).forEach { (event, msg) ->
                if (ChatSpeechPrefs.enabled(context, event.agentId)) {
                    ChatSpeechSpeaker.enqueue(context, msg.id, event.text)
                }
            }
            // elapsed_ms an die msg_id binden — 'Antwort nach X s' bleibt
            // auch nach dem 200er-Cap von chatEvents richtig zugeordnet.
            elapsedMsByMsgId = elapsedMsByMsgId +
                unseen.zip(appended).mapNotNull { (event, msg) ->
                    event.elapsedMs?.let { msg.id to it }
                }
        }
        // Auch deduplizierte (Restore-Zwillinge) als konsumiert markieren —
        // sonst blieben sie für immer im fresh-Filter (harmlos, aber sinnlos).
        consumedEventKeys = (consumedEventKeys + fresh.map {
            ChatTimelineMerge.eventKey(it.chatId, it.ts)
        }).takeLast(MAX_CONSUMED_EVENT_KEYS)
    }

    // ── B5 (Multi-Gerät): Sync-Echo-Übernahme ────────────────────────────────
    // Ein-Blase-Verband wie chatEvents, aber fromAgent = FALSE (die Nachricht
    // stammt vom NUTZER auf einem anderen Gerät) + Ursprungs-msg_id-Bindung —
    // die Chips laufen über denselben Broker-Kanal (chat.status trifft die
    // msg_id auf jedem Gerät). Loop-Schutz liegt im RelayClient (Ingest-only):
    // hier gibt es bewusst KEINEN Send-Pfad und KEIN Vorlesen.
    LaunchedEffect(chatSyncEvents, historyRestored) {
        if (!historyRestored) return@LaunchedEffect
        val consumed = consumedSyncKeys.toHashSet()
        val fresh = chatSyncEvents.filterNot { event ->
            ChatTimelineMerge.eventKey(event.chatId, event.ts) in consumed
        }
        if (fresh.isEmpty()) return@LaunchedEffect
        val restoredTwins = messages.filter { it.id >= RESTORED_ID_BASE }
        val unseen = ChatTimelineMerge.freshUnseenIngest(
            restoredTwins,
            fresh,
            agentIdOf = { it.agentId.hashCode() },
            textOf = { it.text },
            timeOf = { formatTimestamp(it.ts) },
            fromAgentOf = { false },
        )
        if (unseen.isNotEmpty()) {
            var nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
            val appended = unseen.map { event ->
                ChatMessage(
                    id = nextId++,
                    agentId = event.agentId.hashCode(),
                    fromAgent = false,
                    text = event.text,
                    time = formatTimestamp(event.ts),
                    date = ChatDateRules.dayKey(event.ts),
                )
            }
            messages = messages + appended
            // HAKEN-Kette (B5): die Echo-Blase trägt die Ursprungs-msg_id —
            // chat.status-/Snapshot-Frames des Brokers heben ihren Chip auf
            // JEDEM Gerät monotone an (ChatStatusRank-Kette).
            msgIdByLocalId = msgIdByLocalId + unseen.zip(appended)
                .mapNotNull { (event, msg) ->
                    event.msgId?.takeIf(String::isNotBlank)?.let { msg.id to it }
                }
        }
        consumedSyncKeys = (consumedSyncKeys + fresh.map {
            ChatTimelineMerge.eventKey(it.chatId, it.ts)
        }).takeLast(MAX_CONSUMED_EVENT_KEYS)
    }

    // ── B6 (Multi-Gerät): Status-Snapshot-Anhebung ───────────────────────────
    // ids-only msg_id→Status-Snapshot hebt die Bindungen (msgIdByLocalId) auf
    // den HÖCHSTEN bekannten Stand: restoredStatusById ⊔ statusHighWater über
    // ChatStatusRank.fuse — die Haken-Fusion fällt NIE zurück.
    LaunchedEffect(statusSnapshot, msgIdByLocalId) {
        if (statusSnapshot.isEmpty() || msgIdByLocalId.isEmpty()) return@LaunchedEffect
        val highWater = ChatBackfillRules.raiseBindingStatuses(
            statusHighWaterByLocalId, msgIdByLocalId, statusSnapshot,
        )
        if (highWater != statusHighWaterByLocalId) {
            statusHighWaterByLocalId = highWater
        }
        val restored = ChatBackfillRules.raiseBindingStatuses(
            restoredStatusById, msgIdByLocalId, statusSnapshot,
        )
        if (restored != restoredStatusById) {
            restoredStatusById = restored
        }
    }

    // ── B6 (Multi-Gerät): Backfill-Verlauf-Prepend ───────────────────────────
    // chat.backfill.enc ist in der Platte CHRONOLOGISCH einsortiert (Chat-
    // HistoryStore.mergeBackfill) — der Screen liest den Disk-Stand je gelandeter
    // Batch EINMAL (Consumed-Epochen) und setzt die frischen Zeilen VOR den
    // bestehenden Stand. Dedupe: msgIdByLocalId-Bindungen + Schlüssel-Filter
    // (Parität zum Disk-Restore) — keine Doppel-Bubble, kein Verlust der Live-Bubbles.
    LaunchedEffect(backfillEpochs) {
        for ((agentId, epoch) in backfillEpochs) {
            // Konsum-Stand FRISCH je Batch-Iteration (Objekt-ebene
            // — der Mark schützt die SELF-Iteration im selben Lauf vor Wiedereintritt).
            if ((RelayClient.backfillEpochsConsumed.value[agentId] ?: 0L) >= epoch) continue
            val agentHash = agentId.hashCode()
            val root = ChatHistoryStore.root(context.applicationContext)
            // P24 (MERGE-LANE 18.11.): SealBreach-Fang — der Backfill-Load
            // wirft bei Siegel-Verstoß ehrlich laut; der Fang konsumiert die
            // Batch-Epoch (KEIN Retry-Loop — jede Wiederholung wirft denselben
            // Verstoß erneut), zeigt den Fehlerzustand, der Screen läuft weiter.
            val entries: List<ChatHistoryStore.Entry>? = try {
                withContext(Dispatchers.IO) {
                    ChatHistoryStore.load(root, agentId)
                }
            } catch (breach: HistorySeal.SealBreach) {
                historySealBreach = true
                RelayClient.markBackfillEpochConsumed(agentId, epoch)
                null
            }
            if (entries == null) continue
            val seenKeys = messages.map {
                ChatTimelineMerge.dedupeKey(it.agentId, it.fromAgent, it.text, it.time)
            }.toHashSet()
            var nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
            val prepended = ArrayList<ChatMessage>()
            val bindings = HashMap<Long, String>()
            // seq→id je Backfill-Batch (lokal sammeln,
            // EIN Write je Batch — Sprung-Auflösung der Disk-Zeilen).
            val builtIdsBySeq = HashMap<String, Long>()
            for (entry in entries) {
                val key = ChatTimelineMerge.dedupeKey(agentHash, entry.fromAgent, entry.text, entry.time)
                if (key in seenKeys) continue
                val id = nextId++
                builtIdsBySeq["${agentId}:${entry.seq}"] = id
                prepended += ChatMessage(
                    id = id,
                    agentId = agentHash,
                    fromAgent = entry.fromAgent,
                    text = entry.text,
                    time = entry.time,
                    // B6-Prepend trägt den Tages-Schlüssel — ein Backfill über
                    // Tag-Grenzen rendert korrekte Datum-Chips im Verlauf.
                    date = ChatDateRules.dayKey(entry.seq),
                )
                seenKeys += key
                entry.msgId?.takeIf(String::isNotBlank)?.let { bindings[id] = it }
            }
            RelayClient.markBackfillEpochConsumed(agentId, epoch)
            if (prepended.isEmpty()) continue
            messages = prepended + messages
            RelayClient.addHistoryPrependCount(agentHash, prepended.size)
            msgIdByLocalId = msgIdByLocalId + bindings
            // EIN Write je Backfill-Batch.
            RelayClient.addChatIdsBySeq(builtIdsBySeq)
        }
    }

    // Rot-Banner (Fingerprint-ABWEICHUNG / Session-Reset).
    val e2eBanner by RelayClient.e2eBanner.collectAsState()
    // Verdecktes FP-Abgleich-Ergebnis je Agent — Statuszeile unter
    // dem Chat-Kopf (keine Chat-Bubble; Verarbeitung + Status im RelayClient).
    val fpCheckResults by RelayClient.fpCheckResults.collectAsState()

    // ── W4-B (Zitieren): Zitieren-Verband ────────────────────────────────────

    // Aktiver Antwort-Verweis (Snapshot der Bubble, die der Longpress gewählt
    // hat). null = kein Zitier-Modus. Saveable je Verband-Regel —
    // die Wahl folgt der Conversation (selectedAgentId + Draft sind saveable,
    // d. h. Dieselbe Bubble-Kontext steht nach dem Drehen wieder): der
    // Zitier-Modus bleibt erhalten statt konservativ zu verlieren. Der alte
    // Alt-Begründ („nie ein Zitat an die falsche Bubble kleben“) stammte aus
    // der Vor-Saveable-Welt; closeConversation/Agenten-Wechsel räumen den
    // Verweis weiterhin HART (unverändert).
    var replyQuote by rememberSaveable(stateSaver = ChatQuoteSaver) {
        mutableStateOf<ChatQuote?>(null)
    }

    // Dashboard-Tap auf einen Agenten-Slot → direkt
    // die Conversation dieses Agenten öffnen (echte Relay-IDs matchen; der
    // Demo-Fallback hat leere agentId und matcht bewusst nie). onOpenedAgent
    // räumt den Pending-Merker ab → der nächste Tab-Besuch startet wieder
    // normal auf der Liste. Eingabe/Zitat starten je Conversation neu
    // (gleicher Verband wie der normale Listen-Tap).
    // onOpenedAgent NUR bei echtem Match — der Aufruf verbraucht den
    // Pending-Merker nur, wenn wirklich eine Conversation aufgeht.
    // Ohne Match bleibt
    // der Merker bewusst stehen (der nächste Tab-Besuch startet dann MIT
    // der Öffnung statt auf der Liste — bewusst, kein Verlust des Taps).

    // ── Neu-Sendung bestätigt → Heilung des 'Fehlgeschlagen'-Eintrags ──────
    // Die Warteschlange sendet den Rahmen neu (persist=false, keine
    // Doppel-Zeile), aber die Bubble des ERSTEN Versuchs bleibt '✕ Fehlge-
    // schlagen' (failedLocalIds + Platte-Zeile). Die Quittung (Agent + Draht-
    // Text + Anzeige-Minute, Regel ChatSendQueueRules.heals) identifiziert
    // genau diese Bubble: Chip auf den normalen Stand zurück (Gesendet ⊔
    // delivered/read-Verband der msg_id), Fehl-Banner weg, msg_id-Bindung
    // nachgezogen (spätere Zustell-Frames der Neu-Sendung greifen). Idempotent
    // (Liste stirbt je Prozess; Savers überleben das Drehen).
    val retryHealed by RelayClient.chatRetryHealed.collectAsState()
    LaunchedEffect(retryHealed) {
        for (healed in retryHealed) {
            // S5-Korrektur: EINE Quittung heilt GENAU EINEN Eintrag — die
            // Zuordnung liegt komplett in der Regel (ChatSendQueueRules.
            // healExactlyOne, erster passender Eintrag in Nachrichten-
            // reihenfolge; die Bubble trägt nur „HH:mm“, keine Millisekunden).
            val candidates = messages
                .filter { msg -> msg.id in failedLocalIds && !msg.fromAgent }
                .map { msg ->
                    ChatSendQueueRules.FailedBubble(
                        localId = msg.id,
                        agentId = agents.firstOrNull { a -> a.id == msg.agentId }?.agentId.orEmpty(),
                        wireText = ChatQuoteRules.wireText(msg.text, msg.quoted),
                        time = msg.time,
                    )
                }
            val healId = ChatSendQueueRules.healExactlyOne(candidates, healed)
            if (healId == null) continue
            failedLocalIds = failedLocalIds - healId
            healed.msgId?.takeIf(String::isNotBlank)?.let { mid ->
                msgIdByLocalId = msgIdByLocalId + (healId to mid)
            }
            sendErrors = sendErrors - healed.agentId
        }
    }

    LaunchedEffect(openAgentId) {
        if (openAgentId != null) {
            agents.firstOrNull { it.agentId == openAgentId }?.let { match ->
                selectedAgentId = match.id
                // Ein wartender Share-Prompt überlebt die
                // Öffnung — der Wipe übernimmt ihn statt zu leeren.
                inputText = pendingSharePrompt ?: ""
                pendingSharePrompt = null
                replyQuote = null
                onOpenedAgent()
            }
        }
    }

    /**
     * W4-B (Zitieren): Antwort mit Zitier-Verband — Ratchet-Vertrag: kein
     * neuer Frame-Typ. Der DRAHT-Text enthält das Zitat im bestehenden Körper
     * (ChatQuoteRules.wireText → `text`-Feld von chat.send / chat.send.enc);
     * die LIVE-Bubble zeigt die reine Antwort + den strukturierten Zitat-
     * Block über ihr. Die Platte-Wahrheit ist der Draht-Text (persistiert
     * RelayClient.sendChat ohnehin mit dem GESAMTEN text-Arg) — der Restore
     * faltet ihn unten mit ChatQuoteRules.splitWireText zurück.
     */
    fun submitQuoted(
        agent: ChatAgent,
        text: String,
        quote: ChatQuote?,
        // Modell- und Denken-Auswahl reist mit der
        // Nachricht (Transport-Layer); 'Auto'/'aus' = null = kein Feld.
        composerModel: String? = null,
        composerEffort: String? = null,
    ): Long {
        val quoteSnapshot = quote?.takeIf { ChatQuoteRules.quoteSpan(it.text).isNotEmpty() }
        val wire = ChatQuoteRules.wireText(text, quoteSnapshot)
        // W4-FIX-JAG2 (C6): EIN Zeitstempel für UI-Bubble UND Persist-Versand.
        // Vorher tippte die UI nowTime() beim Anhängen und RelayClient.persist
        // beim HTTP-Ergebnis (System.currentTimeMillis() dort) — lag zwischen
        // beidem ein Minuten-Roll (z. B. beim Antwort-Timeout > 1 min),
        // unterschieden sich die dedupeKey-Minuten ("23:59" vs. "00:00") und
        // der Restore-Merge baute Doppel-Bubbles. formatTimestamp(sentAt) ist
        // exakt der Persist-Formatter (HH:mm, Locale.GERMANY) am selben ts.
        val sentAtMs = System.currentTimeMillis()
        val nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
        messages = messages + ChatMessage(
            id = nextId,
            agentId = agent.id,
            fromAgent = false,
            text = text,
            time = formatTimestamp(sentAtMs),
            quoted = quoteSnapshot,
            // Datum-Chip: Tages-Schlüssel der eigenen Nachricht —
            // Grundlage der Tageswechsel-Gruppierung im Verlauf.
            date = ChatDateRules.dayKey(sentAtMs),
        )
        // PH-FIX-CHAT-A (F1, Restore-Race): ab jetzt darf der Disk-Restore die
        // Liste nicht mehr komplett ersetzen (s. Restore-Merge oben).
        liveMessagesPresent = true
        if (agent.agentId.isBlank()) {
            // Demo-Fallback-Eintrag: kein echter Agent hinterlegt —
            // bewusst KEIN Relay-Versand und KEINE Fake-Antwort.
        } else {
            // PH2-MERGE: echter Versand über den Relay-Broker; bei aktiver
            // E2E-Session verschlüsselt RelayClient.sendChat selbst (chat.send.enc).
            // W4-B (Zitieren): der VERSAND trägt den Draht-Text (Zitat gefaltet
            // in den bestehenden chat.send-Körper) — die Persistenz der Platte
            // folgt dem Draht → der Restore faltet zurück.
            // W4-FIX-JAG2 (C6): der Persist-Timestamp = der UI-Bubble-Ts —
            // eine Uhr, keine Minuten-Roll-Kluft zwischen Anzeige und Platte.
            RelayClient.sendChat(
                agent.agentId, wire, sentAtMs,
                // Sendbar ist NUR ein Wert der Server-Liste
                // (agent.models) — Freitext-Feld ist AUS:, stale getippte
                // App-Prefs werden hier final abgefangen → null = Auto, der
                // Gateway entscheidet. Kein Modell-Name hat den Draht ohne
                // Server-Vertrag (Generik-Regel: alles dynamisch).
                model = sendableModel(composerModel, agentModelsForSend[agent.agentId]),
                // B1 (Flagship-Review 17.11.): EFFORT_OFF (bewusstes „aus“) geht
                // als KEIN effort-Feld auf den Draht — der Gateway-Standard
                // bleibt; nur low/high/max sind App-Wünsche.
                effort = sendableEffort(composerEffort),
            ) { ok, error, msgId ->
                if (!ok) {
                    failedLocalIds = failedLocalIds + nextId
                    sendErrors = sendErrors + (
                        agent.agentId to
                            context.getString(
                                R.string.chat_send_failed,
                                error ?: context.getString(R.string.chat_send_failed_unknown),
                            )
                        )
                } else if (msgId != null) {
                    msgIdByLocalId = msgIdByLocalId + (nextId to msgId)
                }
            }
        }
        return nextId
    }

    // ── MEDIA-T1: Medien-/Datei-Versand (Picker, Voice, Upload) ───────────

    // Saveable — das offene Anhang-Sheet überlebt die Rotation
    // (ModalBottomSheet rendert je Mount neu; die Offen-Entscheidung bleibt).
    var attachSheetOpen by rememberSaveable { mutableStateOf(false) }
    // Holen-Verband für eingehende Medien —
    // die bytes liegen bereits app-privat (chat.media.enc-Reassembly);
    // resolveChatMediaPath findet die Datei am media_id-Präfix. null = die
    // Voice-Zeile zeigt ehrlich „Nicht abrufbar — erneut holen“.
    LaunchedEffect(Unit) {
        ChatMediaDownload.handler = { _agentId, mediaId, onDone ->
            onDone(RelayClient.resolveChatMediaPath(mediaId))
        }
    }
    // Rotations-Überlebens-Pfad: die Recorder leben PROZESS-
    // eben im KEEPER (ChatVoiceRecorderKeeper) statt im Composition-Stand —
    // remember{}-Recorder starben je Rotation mitten in der Aufnahme (Media-
    // Recorder + Datei weg, Mikro-Claim still gefallen, Fahne verloren). Der
    // Anzeige-Flag ist saveable; je Mount gleicht die Mount-Faser die Flag an
    // den KEEPER-Wahrstand an (echter Neustart = Wahrstand leer → Flag runter).
    var voiceRecording by rememberSaveable { mutableStateOf(false) }
    val voiceRecorder = remember { ChatVoiceRecorderKeeper.fallback(context) }
    // Hold-to-Record-Verband — VoiceHoldRecorder-
    // Fassade (0,5 s-Kante je GESTE und RECORDER an derselben Zahl) + Wisch-
    // Abbruch-Marke der Fahne. Die TAP-Fallback-Sessionen (Assist-Start,
    // Berechtigungs-Fortsetzung) laufen unangetastet über voiceRecorder (B1).
    // Durch die Rotation abgebrochene Hold-GESTEN enden ehrlich am Tap-
    // Fallback (toggleVoice beendet die laufende Spur und sendet) oder am
    // Verlassen-Cancel des Keeper — die Aufnahme selbst geht nicht verloren.
    val voiceHoldRecorder = remember { ChatVoiceRecorderKeeper.hold(context) }
    var voiceHoldCancelling by rememberSaveable { mutableStateOf(false) }
    // Mount-Verband des Keeper: je Mount Claim (wartender Verlassen-Cancel
    // der vorigen Composition wird unwirksam — Epoch-Verband) + Anzeige-Flag
    // an den Recorder-Wahrstand; je Dispose der befristete Hard-Cancel: die
    // Rotation re-claimed binnen der Gnadenfrist (neue Epoche → Cancel
    // verwirft sich selbst), ein ECHTES Verlassen (Tab-/Route-Weg, Lock-Gate)
    // feuert — kein Zombie-Recorder, kein Mikro-Claim über den Screen weg
    // (Verband mit Rotations-Überlebens-Pfad statt Composition-Todesfall).
    val voiceMountToken = remember { Any() }
    DisposableEffect(voiceMountToken) {
        ChatVoiceRecorderKeeper.onScreenMounted()
        if (voiceRecording && !voiceRecorder.isRecording && !voiceHoldRecorder.isRecording) {
            voiceRecording = false
            voiceHoldCancelling = false
        }
        if (!voiceRecording && voiceHoldCancelling) {
            voiceHoldCancelling = false
        }
        onDispose {
            ChatVoiceRecorderKeeper.onScreenDisposed()
        }
    }
    // Echtes Verlassen der Conversation (Agenten-Wechsel, Back zur Liste)
    // bricht die Aufnahme SOFORT ab; die Bubble-Wiedergabe stoppt mit —
    // kein unsichtbarer Player über
    // den Rückweg). Die Rotation dagegen kehrt mit DEMSELBEN saveable
    // selectedAgentId zurück → kein Wechsel → kein Cancel: die Aufnahme läuft
    // über das Drehen hinweg.
    var voiceLastAgentId by remember { mutableStateOf(selectedAgentId) }
    LaunchedEffect(selectedAgentId) {
        if (selectedAgentId != voiceLastAgentId) {
            voiceLastAgentId = selectedAgentId
            if (voiceHoldRecorder.isRecording) {
                voiceHoldRecorder.cancelNow()
            }
            if (voiceRecorder.isRecording) {
                voiceRecorder.cancel()
            }
            voiceRecording = false
            voiceHoldCancelling = false
            ChatVoicePlayback.stop()
        }
    }

    /**
     * MEDIA-T1: Medium als lokale Bubble anhängen + verschlüsselten Upload
     * anstoßen (RelayClient.sendMedia, fail-closed ohne E2E-Session).
     */
    fun submitMedia(agent: ChatAgent, kind: String, name: String, mime: String, bytes: ByteArray) {
        val sentAtMs = System.currentTimeMillis()
        val nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
        // Label über Ressource (DE/EN) — Gate-Wrap-Context löst in der App-Sprache.
        val label = context.getString(mediaKindRes(kind))
        val sizeText = MediaProtocol.formatBytes(bytes.size.toLong())
        val bubbleText = "[$label] $name ($sizeText)"
        // EIGENE Medien persistieren — ohne localPath schlägt der
        // Play-Button der eigenen Bubble still fehl.
        val ownLocalPath = RelayClient.persistOutboundMedia(name, bytes) ?: ""
        messages = messages + ChatMessage(
            id = nextId,
            agentId = agent.id,
            fromAgent = false,
            text = bubbleText,
            time = nowTime(),
            // Datum-Chip: Tages-Schlüssel der eigenen Medien-Nachricht.
            date = ChatDateRules.dayKey(sentAtMs),
            media = ChatMediaInfo(
                mediaId = "",
                kind = kind,
                name = name,
                mime = mime,
                size = bytes.size.toLong(),
                localPath = ownLocalPath,
            ),
        )
        liveMessagesPresent = true
        if (agent.agentId.isBlank()) {
            // Demo-Fallback: kein echter Agent, kein Fake-Upload.
        } else {
            // Der ANHÄNGEN-ts (sentAtMs) reist mit —
            // RelayClient persistiert den Disk-Zwilling mit DEMSELBEN ts
            // (C6-Verband: kein Minuten-Roll zwischen Live-Bubble und Disk).
            RelayClient.sendMedia(
                agent.agentId, kind, name, mime, bytes,
                sentAtMs = sentAtMs,
            ) { ok, error, mediaId, msgId ->
                if (!ok) {
                    failedLocalIds = failedLocalIds + nextId
                    // Ressource + %-Parameter wie chat_send_failed —
                    // kein „Media:"-Präfix, kein Literal.
                    sendErrors = sendErrors + (
                        agent.agentId to context.getString(
                            R.string.chat_upload_failed_desc,
                            error ?: context.getString(R.string.chat_send_failed_unknown),
                        )
                        )
                } else {
                    if (mediaId != null) {
                        // media_id in die Bubble schreiben → Upload-Fortschritt bindet.
                        messages = messages.map { msg ->
                            if (msg.id == nextId && msg.media != null) {
                                msg.copy(media = msg.media.copy(mediaId = mediaId))
                            } else msg
                        }
                    }
                    if (msgId != null) {
                        // W4-01c (App-Lane A, W4-APP-03): msg_id-Spiegel-Verband —
                        // die Media-Bubble hört ab jetzt denselben ChatStatus-
                        // Chip-Verband wie Text: chat.status (Key msg_id) liefert
                        // queued→delivered→read → Chip „✓ Gesendet → ✓✓ Zuge-
                        // stellt → ✓✓ Gelesen (grün)" IN der Media-Bubble
                        // (Chip-Zeile in ChatWidgets.MessageBubble rendert
                        // bereits für Medien-Bubbles — die msg_id-Bindung war
                        // die fehlende Faser). B3-Verband (Relay W4-B3, 14:29):
                        // die msg_id kommt aus der FINAL-Chunk-Response je
                        // Chunk-POST (Relay erzeugt je POST eine Broker-msg_id;
                        // der Adapter nimmt die Completing-Chunk-ID für den
                        // chat.read.enc-Receipt). null bei Nutzer-/Alt-Relay
                        // ohne B3-Fix → Chip bleibt ehrlich „✓ Gesendet".
                        // Demo-Eintrag (blank agentId) sendet nie → kein Chip,
                        // unangetastet.
                        msgIdByLocalId = msgIdByLocalId + (nextId to msgId)
                    }
                }
            }
        }
    }

    /** Gewählte Picker-URI einlesen (50-MB-Deckel, Name/Mime via Resolver). */
    fun sendPickedUri(agent: ChatAgent, uri: android.net.Uri, forcedKind: String?) {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: ""
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "datei"
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        val kind = forcedKind ?: when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "voice"
            else -> "file"
        }
        mediaScope.launch(Dispatchers.IO) {
            val bytes = runCatching {
                resolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (bytes == null || bytes.isEmpty()) {
                    sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_unreadable))
                } else if (bytes.size.toLong() > MediaProtocol.MAX_BYTES) {
                    sendErrors = sendErrors + (
                        agent.agentId to context.getString(
                            R.string.chat_media_too_large,
                            MediaProtocol.formatBytes(MediaProtocol.MAX_BYTES),
                        )
                        )
                } else {
                    submitMedia(agent, kind, name, mime, bytes)
                }
            }
        }
    }

    fun openAgent(): ChatAgent? = agents.firstOrNull { it.id == selectedAgentId }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        val agent = openAgent() ?: return@rememberLauncherForActivityResult
        uri?.let { sendPickedUri(agent, it, "image") }
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val agent = openAgent() ?: return@rememberLauncherForActivityResult
        uri?.let { sendPickedUri(agent, it, null) }
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val agent = openAgent() ?: return@rememberLauncherForActivityResult
        if (granted) {
            runCatching { voiceRecorder.start() }.onSuccess { voiceRecording = true }
        } else {
            sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_permission_missing))
        }
    }

    // ── Hold-to-Record — Voice-Hold-APIs am runden Knopf ─────────────────────

    /**
     * Fertige AAC-Datei als Voice-Medium senden — der GEMEINSAME Sendeweg des
     * Hold-Pfads (P30b) und des Tap-Fallbacks (B1): identische Bubble, identischer
     * Upload, identische Fehlerbehandlung.
     */
    fun submitVoiceFile(agent: ChatAgent, file: File) {
        val bytes = runCatching { file.readBytes() }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_generic_error))
            return
        }
        submitMedia(agent, "voice", file.name, "audio/mp4", bytes)
    }

    /** Voice-Record starten/stopen — Stopp sendet die fertige AAC-Datei. */
    fun toggleVoice() {
        val agent = openAgent() ?: return
        if (voiceRecorder.isRecording) {
            val file = voiceRecorder.stop()
            voiceRecording = false
            if (file == null) {
                sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_too_short))
                return
            }
            submitVoiceFile(agent, file)
        } else if (voiceHoldRecorder.isRecording) {
            // HOLD-Aufnahme OHNE Release-Verband (Geste von einem
            // System-Dialog/Call abgebrochen) — der Tap-Fallback beendet sie
            // und sendet (derselbe Sendeweg wie der Geste-Release).
            val file = voiceHoldRecorder.finish(VoiceHoldOutcome.SEND)
            voiceHoldCancelling = false
            voiceRecording = false
            if (file == null) {
                sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_too_short))
                return
            }
            submitVoiceFile(agent, file)
        } else {
            val granted = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.RECORD_AUDIO,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                runCatching { voiceRecorder.start() }
                    .onSuccess { voiceRecording = true }
                    .onFailure {
                        sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_record_failed))
                    }
            } else {
                micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    // ── Hold-Funktionen — onStart/onEnd/Abbruch ──────────────────────────────

    /**
     * P30b onStart (DRÜCKEN am Mikro-Knopf): Aufnahme auf der VoiceHoldRecorder-
     * Fassade starten. Rückgabe = Press übernommen:
     * - true → Geste hat die Sequenz (Aufnahme läuft bzw. der START_DENIED-Pfad
     *   öffnete den Berechtigungs-Dialog) — der Klick des kurzen Taps ist still.
     * - false → Press gehört B1s Tap-Fallback (Text im Feld = Send, Aufnahme
     *   läuft = Stop+Send, Recorder-Fail = Toggle-Neuversuch).
     */
    fun startVoiceHold(): Boolean {
        val agent = openAgent() ?: return false
        // Text im Feld = der Knopf ist gerade SEND (Icon-Morph) — kein Voice-Hold.
        if (inputText.isNotBlank()) return false
        // EINE Audio-Spur: Fallback-Session läuft → Geste verzichtet (der Tap
        // des Releases beendet sie über toggleVoice).
        if (voiceRecording) return false
        voiceHoldCancelling = false
        val granted = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            // START_DENIED-Pfad (B2-Vertrag): der Host-Launcher ist an der
            // Reihe. true = Press übernommen, damit der Klick nicht parallel
            // einen zweiten Berechtigungs-Request nachschiebt.
            micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            return true
        }
        val started = voiceHoldRecorder.start()
        if (!started) {
            // B2-Vertrag: START_DENIED (Recorder-Fail) — Release-Aktion entfällt;
            // der Click-Fallback darf B1s Toggle einen Neuversuch geben.
            sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_record_failed))
            return false
        }
        voiceRecording = true
        return true
    }

    /**
     * P30b onEnd (LOSLASSEN): SEND → stop + senden; TOO_SHORT (< 0,5 s) →
     * verwerfen + Too-Short-Hinweis; SWIPE_CANCELLED/START_DENIED → verwerfen,
     * still. Läuft keine Geste-Session (Press verweigert bzw. Fallback-Aufnahme),
     * greift hier nichts — der Click hat den Pfad bereits bedient.
     */
    fun endVoiceHold(outcome: VoiceHoldOutcome, holdMs: Long) {
        // Wisch-Marke räumen — die Fahne rollt zurück, egal wie der Release ausgeht.
        voiceHoldCancelling = false
        if (!voiceHoldRecorder.isRecording) return
        val agent = openAgent()
        val file = voiceHoldRecorder.finish(outcome)
        voiceRecording = false
        if (agent == null) return
        when (outcome) {
            VoiceHoldOutcome.SEND -> if (file == null) {
                sendErrors = sendErrors + (agent.agentId to context.getString(R.string.chat_media_too_short))
            } else {
                submitVoiceFile(agent, file)
            }
            VoiceHoldOutcome.TOO_SHORT -> sendErrors = sendErrors +
                (agent.agentId to context.getString(R.string.chat_media_too_short))
            // SWIPE_CANCELLED / START_DENIED: still verwerfen (kein Send-Fehler).
            else -> {}
        }
        // [holdMs] = Geste-Haltezeit (Druck→Release); die Verwerfen-Kante sitzt
        // an VoiceHoldRules.MIN_HOLD_MS — je GESTE und RECORDER dieselbe Zahl.
    }

    /** P30b: harter Abbruch der Aufnahme (Fahne-X /Conversation-Verlassen). */
    fun cancelVoiceRecording() {
        voiceHoldCancelling = false
        if (voiceHoldRecorder.isRecording) {
            voiceHoldRecorder.cancelNow()
            voiceRecording = false
        }
        if (voiceRecorder.isRecording) {
            voiceRecorder.cancel()
            voiceRecording = false
        }
    }

    // MEDIA-T1: empfangene Agenten-Medien in die Verlaufsliste übernehmen
    // (analog chatEvents: Schlüssel = mediaId, Cap gegen Doppel-Übernahme).
    var consumedMediaKeys by rememberSaveable(stateSaver = ConsumedEventKeysSaver) {
        mutableStateOf(listOf<String>())
    }
    // ASSISTENTEN-Start verbrauchen (einmalig) — der
    // Trampoline (AssistEntryActivity) setzte pendingVoice; BridgeScreen
    // startet deshalb in Route 2 und hier springt die Sprachaufnahme an:
    // der Nutzer redet direkt, das Ende sendet die Sprachnachricht.
    // Der Key hängt an Conversation + Agentenstand, damit der Merker nicht
    // schon im ersten Frame verbrennt, bevor Route-2/openAgentId
    // selectedAgentId gesetzt hat: solange openAgent()
    // null liefert, bleibt der Merker UNGEBRUCHEN.
    LaunchedEffect(selectedAgentId, agents) {
        if (com.hermesandroid.bridge.AssistLaunch.pendingVoice && openAgent() != null) {
            com.hermesandroid.bridge.AssistLaunch.pendingVoice = false
            if (!voiceRecording) {
                toggleVoice()
            }
        }
    }
    // ── Share-/Panel-Zustellung verbrauchen ──────────────────────────────────
    // Der Effekt hängt NICHT an (selectedAgentId, agents) — eine Zustellung
    // bei OFFENEM Chat feuerte sonst nie (Keys unverändert) und
    // die beiden Composer-Wipes (onOpen/openAgentId-Effekt) fraßen den Prompt
    // im Warm-Start. Fix: zustellungspollierender Effect (2 Hz, billig) +
    // pendingSharePrompt-Merker, den die Wipes übernehmen statt zu leeren.
    // KEIN Auto-Send: der Nutzer prüft und sendet selbst (ehrlich).
    // chipLabel/Kontext-Chip im Composer: eigenes Verband — Grenze im Report.
    LaunchedEffect(Unit) {
        while (true) {
            val delivery = AssistantShareBus.consume()
            if (delivery != null) {
                inputText = delivery.prompt
                pendingSharePrompt = delivery.prompt
            }
            delay(500)
        }
    }
    // Merker abbauen, sobald der Prompt im Feld steht und die Aufräum-
    // Effekte derselben Interaktion durchgelaufen sind — sonst würde ein alter
    // Prompt beim nächsten Conversation-Wechsel wiederauferstehen.
    LaunchedEffect(inputText, pendingSharePrompt) {
        if (pendingSharePrompt != null && inputText == pendingSharePrompt) {
            delay(400)
            if (inputText == pendingSharePrompt) pendingSharePrompt = null
        }
    }
    LaunchedEffect(chatMedia, historyRestored) {
        if (!historyRestored) return@LaunchedEffect
        val consumed = consumedMediaKeys.toHashSet()
        val fresh = chatMedia.filterNot { it.mediaId in consumed }
        if (fresh.isEmpty()) return@LaunchedEffect
        var nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
        val appended = fresh.map { event ->
            // Label über Ressource (DE/EN) — im Effekt-Kontext kein
            // stringResource möglich, context.getString am Gate-Wrap.
            val label = context.getString(mediaKindRes(event.kind))
            ChatMessage(
                id = nextId++,
                agentId = event.agentId.hashCode(),
                fromAgent = true,
                text = "[$label] ${event.name} (${MediaProtocol.formatBytes(event.size)})",
                time = formatTimestamp(event.ts),
                // Datum-Chip: Tages-Schlüssel der Medien-Antwort.
                date = ChatDateRules.dayKey(event.ts),
                media = ChatMediaInfo(
                    mediaId = event.mediaId,
                    kind = event.kind,
                    name = event.name,
                    mime = event.mime,
                    size = event.size,
                    localPath = event.localPath,
                ),
            )
        }
        messages = messages + appended
        consumedMediaKeys = (consumedMediaKeys + fresh.map { it.mediaId })
            .takeLast(MAX_CONSUMED_EVENT_KEYS)
    }

    // Conversation schließen: zurück zur Liste, Eingabe leeren — und PH2-FIX
    // Das Fehler-Banner des GESCHLOSSENEN Agenten clearen, damit
    // es nicht in die nächstgeöffnete Conversation (oder zurück in die Liste)
    // leakt. Nur echte Agenten (nicht-blank agentId) haben einen Banner-Eintrag.
    fun closeConversation() {
        val open = agents.firstOrNull { it.id == selectedAgentId }
        if (open != null && open.agentId.isNotBlank()) {
            sendErrors = sendErrors - open.agentId
        }
        selectedAgentId = -1
        inputText = ""
        // W4-B (Zitieren): der aktive Antwort-Verweis stirbt mit der
        // Conversation — nie ein Zitat aus Verlaufsliste A in Agent B kleben.
        replyQuote = null
        // Ein ausstehender (aufgelöster) Sprung-Schalter
        // stirbt mit dem Schließen — er würde sonst bei der NÄCHSTEN offenen
        // Conversation plötzlich einen Such-Sprung feuern (kein Alt-Zustand).
        globalJumpTargetId = null
    }

    // Back in der Conversation: erst zurück zur Agenten-Liste; die Route-Back-
    // Behandlung (Route → Home, BridgeScreen) greift erst danach, weil dieser
    // neuere BackHandler Vorrang hat, solange er enabled ist.
    // B7-LIVE (03.11.): Offen-Prüfung vorzeichenfest über die Agenten-Liste —
    // `selectedAgentId >= 0` hielt den System-Back in JEDEM Live-Chat deakti-
    // viert (Live-IDs = agentId.hashCode(), z. B. ein Live-Name → -1167182811),
    // Back sprang zur Route statt zur Agenten-Liste.
    BackHandler(enabled = AttachSheetRules.isConversationOpen(selectedAgentId, agents.map { it.id })) {
        closeConversation()
    }

    // PH-FIX-CHAT-A (F1): EINE Verlaufsliste — Agenten-Antworten werden beim
    // Eintreffen in `messages` übernommen (LaunchedEffect oben), nicht per
    // Composition hinten angehängt. Vorschau-Zeile und Conversation lesen
    // denselben chronologischen Stand.
    val allMessages = messages

    val agent = agents.firstOrNull { it.id == selectedAgentId }
    // Offen-Status vorzeichenfest ableiten (AttachSheet-Verband) und nach
    // JEDER Composition melden. SideEffect + 
    // structural-equality-Write: gleicher Wert = keine Recompose-Kaskaden,
    // ein echter Wechsel (open/close) flippt die NavigationBar oben.
    val conversationOpen = AttachSheetRules.isConversationOpen(
        selectedAgentId,
        agents.map { it.id },
    )
    SideEffect {
        onConversationOpen(conversationOpen)
    }
    // Wahre Auswahl-Spiegel-Ebene je Pane-Kontext (Param-Doc
    // oben) — roher agentId-Mirror (null = Liste) exakt zur Compare-Faser
    // der Wahl-Fläche (entry.agentId == selectedAgentId).
    SideEffect {
        onSelectedAgentChange(agents.firstOrNull { it.id == selectedAgentId }?.agentId)
    }

    // ── Globaler Sprung-Resolver mit Agent-Wechsel-Gate (KEIN stiller ───────
    // Konsum). Keys re-frieren den Effekt neu: Agent-Liste,
    // offener Agent, msg_id-Bindungs-Stand, seq-Kaskade — der Anker wartet
    // bewusst auf den nächsten Key-Diff statt sich still zu verwerfen.
    // (1) Ziel-Agent nicht offen → Umschalten OHNE Konsum; der openAgent-Key
    //     feuert nach dem Umschalten erneut. Unbekannte Agent-Id: nichts tun
    //     (Anker bleibt, ehrlich kein Sprung).
    // (2) Auflösbar (msgId-Rückweg zuerst, sonst seq-Kaskade) UND Verlauf des
    //     Zielagenten bereit → Ziel-Id an den Screen-Verband (searchOpen=false
    //     + searchFocusTarget setzt der ConversationBody-Effekt dort selbst)
    //     und Konsum.
    // (3) Unauflösbar → NICHT konsumieren (wartet); der Screen-Effekt meldet
    //     den Konsum zurück, sobald der Sprung real gelandet ist.
    LaunchedEffect(
        pendingGlobalJump,
        openAgent()?.agentId,
        agents,
        msgIdByLocalId.size,
        idBySeq,
    ) {
        val jump = pendingGlobalJump ?: return@LaunchedEffect
        val opened = openAgent()
        if (opened?.agentId != jump.agentId) {
            agents.firstOrNull { it.agentId.isNotBlank() && it.agentId == jump.agentId }
                ?.let { match -> selectedAgentId = match.id }
            return@LaunchedEffect
        }
        val targetMsgId = if (jump.msgId != null) {
            msgIdByLocalId.entries.firstOrNull { it.value == jump.msgId }?.key
        } else {
            null
        } ?: idBySeq["${jump.agentId}:${jump.localId}"]
        // „Verlauf des Zielagenten bereit“ = die Id liegt genau im Filter-
        // Verband, den der ConversationBody als Gespräch liest (Parität zum
        // conversation-Argument am Mount unten) — sonst scrollt der Sprung
        // ins Leere und wäre gelogen.
        if (targetMsgId == null || allMessages.none { it.id == targetMsgId && it.agentId == opened.id }) {
            return@LaunchedEffect
        }
        globalJumpTargetId = targetMsgId
        pendingGlobalJump = null
    }

    // ═══ ANRUF: Call-Mount ═════════════════════════════════════════════════════
    // Ankommender Anruf = Vollbild-Karte (Overlay über Liste UND Conversation),
    // laufender Anruf = Status-Zeile (Strip) über der Route (WA-Muster). Die
    // Session lebt in RelayClient.callSession; die Verbände hier sind nur
    // Aufnahme (P5 half-duplex) + Screenshot-Fluss (G12, §7.2) + Bindung.
    // Flat-Indent des bestehenden if/else bewusst unangetastet (nur Umklammerung).
    val callSession by RelayClient.callSession.collectAsState()
    val callAlias = callSession?.let { cs ->
        CallRules.displayName(
            relayAgents.firstOrNull { it.agentId == cs.agentId }?.displayName,
            cs.agentId,
        )
    }
    val callSteerCapabilityOn = CapabilityGate.isEnabled(CallRules.CAP_INTERACTION)
    // Eigener Recorder-Namespace neben dem Composer (ComposerUi bleibt unangetastet):
    // Call-Turns sind half-duplex-Verband (§3.1), kein Composer-Verwechslungsweg.
    // Dieselbe Rotations-Überlebens-Faser wie die Composer-Spur
    // (Keeper-Instanz, saveable Flag, Mount-Claim/Dispose-Cancel).
    val callRecorder = remember { ChatVoiceRecorderKeeper.call(context) }
    var callTalkRecording by rememberSaveable { mutableStateOf(false) }
    val callMountToken = remember { Any() }
    DisposableEffect(callMountToken) {
        ChatVoiceRecorderKeeper.onScreenMounted()
        // Anzeige-Flag an den KEEPER-Wahrstand: nach echt-Verlassen-Cancel
        // startet der Screen ohne Geister-Aufnahme; nach Rotation läuft die
        // Spur weiter (Chunk-Cap-Effekt unten übernimmt den Deckel wieder).
        if (callTalkRecording && !callRecorder.isRecording) {
            callTalkRecording = false
        }
        onDispose {
            ChatVoiceRecorderKeeper.onScreenDisposed()
        }
    }
    // Saveable — die Call-Status-/Fehler-/Partial-Zeile überlebt
    // die Rotation (der Phasen-Effekt räumt sie weiter bei Phasenende; je
    // Mount mit Phase != ACTIVE setzt sie sich selbst auf null).
    var callInfoLine by rememberSaveable { mutableStateOf<String?>(null) }
    // Freihand-Spracherkennung ist gescheitert (Fatal/Provider/Mikro)
    // — die Anruf-Leiste rahmt darauf hin die Sprechtaste. Saveable wie die
    // Info-Zeile (Rotation überlebt derselbe ehrliche Stand).
    var callSttFailed by rememberSaveable { mutableStateOf(false) }
    // Bestätigungs-Chip saveable (der Ablauf-Effekt startet je
    // Mount neu). screengrabBusy bewusst NICHT saveable: die Send-Coroutine
    // stirbt mit der Composition (rememberCoroutineScope) — ein restauriertes
    // true würde den Knopf OHNE laufenden Send dauerhaft sperren; der Reset
    // je Mount ist der ehrliche Stand.
    var screengrabConfirmOpen by rememberSaveable { mutableStateOf(false) }
    var screengrabBusy by remember { mutableStateOf(false) }
    var callDurationTick by remember { mutableStateOf(0L) }

    /** P5-Turn aufnehmen: Barge-in stoppt die Agent-Ausgabe (§3.1). */
    fun callTalkStart() {
        val cs = callSession ?: return
        if (cs.phase != CallRules.Phase.ACTIVE || callTalkRecording) return
        ChatSpeechSpeaker.stopAll()  // Barge-in: Nutzerrede stoppt TTS (§3.1)
        val micGranted = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            callInfoLine = context.getString(R.string.chat_media_permission_missing)
            return
        }
        if (runCatching { callRecorder.start() }.isFailure) {
            callInfoLine = context.getString(R.string.chat_media_record_failed)
            return
        }
        callTalkRecording = true
        callInfoLine = null
        // Sprechtaste startet — Hervorhebung zurückräumen.
        callSttFailed = false
    }

    /** P5-Turn senden (loslassen) oder verwerfen — Chunk-Cap per Auto-Stopp. */
    fun callTalkStop(cancelled: Boolean = false) {
        if (!callTalkRecording) return
        callTalkRecording = false
        if (cancelled) {
            // cancel() löscht die Teilaufnahme selbst (Recorder-Verband).
            runCatching { callRecorder.cancel() }
            return
        }
        val file = runCatching { callRecorder.stop() }.getOrNull()
        val cs = callSession
        if (file == null || cs == null || cs.phase != CallRules.Phase.ACTIVE) {
            file?.delete()
            return
        }
        mediaScope.launch(Dispatchers.IO) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            file.delete()  // Call-Turn lebt NUR als E2E-Chunk (keine Platte/Lokalkopie)
            if (bytes == null) {
                callInfoLine = context.getString(R.string.chat_media_generic_error)
                return@launch
            }
            RelayClient.sendCallAudio(cs.agentId, bytes) { ok, error ->
                if (!ok) {
                    callInfoLine = context.getString(R.string.call_screengrab_talk_failed) +
                        (error ?: context.getString(R.string.chat_send_failed_unknown))
                }
            }
        }
    }

    /** §7.2 Privacy-Kette: EXIF/Geo-Inherent-Strip (Neukompression) + Downscale ≤ 1400 px. */
    fun screengrabDownscaleBytes(b64: String): ByteArray? = runCatching {
        val raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
            ?: return@runCatching null
        val edge = maxOf(bitmap.width, bitmap.height)
        val scaled = if (edge > CallRules.SCREENGRAB_MAX_EDGE_PX) {
            val factor = CallRules.SCREENGRAB_MAX_EDGE_PX.toFloat() / edge
            android.graphics.Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * factor).toInt().coerceAtLeast(1),
                (bitmap.height * factor).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            null
        }
        val out = java.io.ByteArrayOutputStream()
        (scaled ?: bitmap).compress(
            android.graphics.Bitmap.CompressFormat.JPEG,
            CallRules.SCREENGRAB_JPEG_QUALITY,
            out,
        )
        bitmap.recycle()
        scaled?.recycle()
        out.toByteArray()
    }.getOrNull()

    fun callScreengrabExecute() {
        val cs = callSession ?: return
        // J1-FIX: G12-Konsent ist call-scoped — nur im LAUFENDEN Call (ENDED/
        // Zombie-Session kann keinen Screengrab mehr auslösen).
        if (cs.phase != CallRules.Phase.ACTIVE) return
        screengrabBusy = true
        mediaScope.launch {
            val shot = ActionExecutor.takeScreenshot()
            if (!shot.success) {
                screengrabBusy = false
                callInfoLine = context.getString(R.string.call_screengrab_failed_reason, shot.message.take(80))
                return@launch
            }
            val b64 = (shot.data as? Map<*, *>)?.get("image") as? String
            // Downscale/Neukompression auf IO (Bitmap-Arbeit gehört nicht aufs Main).
            val bytes = b64?.let { withContext(Dispatchers.IO) { screengrabDownscaleBytes(it) } }
            if (bytes == null) {
                screengrabBusy = false
                // SR-Bedarf: call_screengrab_failed
                callInfoLine = context.getString(R.string.call_screengrab_failed)
                return@launch
            }
            // §7.2 Privacy-Kette: Neukompression (EXIF/Geo strippt inherent),
            // Downscale ≤ 1400 px, KEIN MediaStore, KEINE Lokalkopie.
            RelayClient.sendScreengrab(
                cs.agentId,
                CallRules.screengrabName(cs.callId, System.currentTimeMillis()),
                "image/jpeg",
                bytes,
            ) { ok, error ->
                screengrabBusy = false
                callInfoLine = if (ok) {
                    // SR-Bedarf: call_screengrab_sent
                    context.getString(R.string.call_screengrab_sent)
                } else {
                    context.getString(R.string.call_screengrab_failed_reason, error?.take(80) ?: "?")
                }
            }
        }
    }

    /** G12-Fluss: 3-s-Bestätigungs-Chip (§7.2 Standard), Capability-Schranke, RAM-only. */
    fun callScreengrabTap() {
        if (screengrabBusy) return
        if (!CapabilityGate.isEnabled(CallRules.CAP_SCREEN_CAPTURE)) {
            callInfoLine = context.getString(R.string.call_screengrab_cap_missing)
            return
        }
        if (!screengrabConfirmOpen) {
            // SR-Bedarf: call_screengrab_confirm_hint
            callInfoLine = context.getString(R.string.call_screengrab_confirm_hint)
            screengrabConfirmOpen = true
            return
        }
        screengrabConfirmOpen = false
        callScreengrabExecute()
    }

    // ── STT on-device: Freihand-Verband ──────────────────────────────────────
    // Variante A („Ton verlässt das Handy NICHT“): Sprache wird am Gerät
    // transkribiert (CallSpeechRecognizer, on-device-Gate) und als Chat-TEXT-
    // Turn im Call-Kontext gesendet — die Push-to-Talk-Aufnahme (E2E-Chunk)
    // bleibt als Fallback am selben Mikro-Knopf (Lang-Drücken = Modus-Wahl).
    val callSttSupported = remember { CallSpeechRecognizer.handsFreeSupported(context) }

    // Nutzer-Wahl Freihand vs Push-to-Talk als Saveable — ein
    // Tab-Wechsel MITTEN im Anruf remountet den Screen und würde die getätigte
    // Wahl sonst still überschreiben. Key callId: je NEUEM Anruf startet der
    // Modus bewusst frisch (A1-Default); die Wahl gilt NUR diesen Anruf.
    var callHandsFree by rememberSaveable(callSession?.callId) { mutableStateOf(false) }
    var callHandsFreeChosen by rememberSaveable(callSession?.callId) { mutableStateOf(false) }
    var callSttListening by remember { mutableStateOf(false) }

    /**
     * A1: Freihand-Turn senden — erkannter TEXT als normaler Chat-Text im
     * Call-Kontext (chat.send E2E; der Adapter markiert die Antwort im akzep-
     * tierten Anruf als TTS-Chunk, call_chunk_seq §3.3). Die User-Bubble
     * erscheint wie WhatsApp-Transkript im Verlauf; RelayClient persistiert
     * den Disk-Zwilling selbst (sendChat-Verband) — hier NUR die Live-Bubble.
     * Ein Turn, der erst nach dem Auflegen
     * (Phase != ACTIVE, z. B. im ENDED-Fenster) ankommt, wird NICHT still
     * verworfen — er geht als normaler Chat-Text in denselben Thread (das
     * just erkannte Diktat bleibt sichtbar; Chat-Kontext = derselbe Agent/
     * Chat, kein eingefrorener Call-Zustand nötig). Ohne Anrufsitzung (cs =
     * null, Tab schon geräumt) bleibt der Drop — dokumentierte Grenze.
     */
    fun callSendSttTurn(text: String) {
        val cs = callSession ?: return
        val clean = CallRules.sttTurnText(text) ?: return
        val sentAtMs = System.currentTimeMillis()
        val nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
        messages = messages + ChatMessage(
            id = nextId,
            agentId = cs.agentId.hashCode(),
            fromAgent = false,
            text = clean,
            time = formatTimestamp(sentAtMs),
            date = ChatDateRules.dayKey(sentAtMs),
        )
        liveMessagesPresent = true
        callInfoLine = null  // Partial-Overlay räumen (Turn ist raus)
        if (cs.agentId.isNotBlank()) {
            // NUR Sprach-Turns aus dem AKTIVEN Anruf
            // tragen die optionalen Körper-Felder call_id + spoken (chat.send.enc:
            // innere ct-Map; Klartext: JSON-Felder — alte Gegenstellen ignorieren
            // beide). Post-Hangup-Turns bleiben normale Chat-Texte.
            val inActiveCall = cs.phase == CallRules.Phase.ACTIVE
            RelayClient.sendChat(
                cs.agentId,
                clean,
                sentAtMs,
                callId = if (inActiveCall) cs.callId else null,
                spoken = inActiveCall,
            ) { ok, error, _ ->
                if (!ok) {
                    callInfoLine = context.getString(R.string.call_screengrab_talk_failed) +
                        (error ?: context.getString(R.string.chat_send_failed_unknown))
                }
            }
        }
    }

    /**
     * A1-Callbacks: Partial = Live-Transkript-Overlay + Barge-in (§3.1,
     * nicht-leerer Partial stoppt die Agenten-TTS), Turn = Senden, Fatal =
     * sichtbarer Hinweis + Auto-Fallback auf Push-to-Talk (callHandsFree
     * false — KEIN stiller Tod des Freihand-Modus).
     */
    val callStt = remember {
        CallSpeechRecognizer(context, object : CallSpeechRecognizer.Callbacks {
            override fun onPartial(text: String) {
                // Barge-in: Nutzerrauschen stoppt die Agenten-Ausgabe (§3.1).
                runCatching { ChatSpeechSpeaker.stopAll() }
                callInfoLine = text
            }

            override fun onTurn(text: String) {
                callSendSttTurn(text)
            }

            override fun onListeningChanged(listening: Boolean) {
                callSttListening = listening
            }

            override fun onFatal(errorCode: Int) {
                // Fail-soft (§A1): Freihand stirbt nie still — Modus fällt
                // SICHTBAR auf Push-to-Talk zurück, der Hinweis sagt warum.
                callHandsFree = false
                callSttListening = false
                // Merk-Markierung für die Leiste — die Sprechtaste
                // wird hervorgehoben, weil sie jetzt der Weg ist.
                callSttFailed = true
                callInfoLine = context.getString(R.string.call_stt_failed)
            }
        })
    }

    /**
     * A1-Modus-Wahl (EIN Aufenthaltsort: der Mikro-Knopf): Freihand nur mit
     * on-device-Provider UND Mikrofon-Erlaubnis — beides fehlt → ehrlicher
     * Hinweis, Modus bleibt Push-to-Talk (AKTIONEN-MIT-ERGEBNIS).
     */
    fun callToggleHandsFree(toHandsFree: Boolean) {
        val cs = callSession ?: return
        if (cs.phase != CallRules.Phase.ACTIVE) return
        // Ab hier ist es eine EXPLIZITE Nutzer-Wahl dieser
        // Anrufsitzung — sie verdrängt den Auto-Freihand-Start auch nach einem
        // Remount (Tab-Wechsel) nicht mehr.
        callHandsFreeChosen = true
        if (toHandsFree) {
            if (!callSttSupported) {
                // Auch hier Sprechtaste hervorheben (STT nie da).
                callSttFailed = true
                callInfoLine = context.getString(R.string.call_stt_unavailable)
                return
            }
            val micGranted = ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED
            if (!micGranted) {
                // Mikro verweigert = STT-Ausfall → Sprechtaste anheben.
                callSttFailed = true
                callInfoLine = context.getString(R.string.chat_media_permission_missing)
                return
            }
            callHandsFree = true
            // Freihand läuft wieder — Hervorhebung zurückräumen.
            callSttFailed = false
            callStt.start()
        } else {
            callHandsFree = false
            callStt.stop()
            // Bewusster Push-to-Talk-Wechsel — Hervorhebung zurück.
            callSttFailed = false
            callInfoLine = null
        }
    }

    // Dauer-Takt (Strip) + Turn-Cap + Räumung bei Phasenwechsel (P6-Verband).
    LaunchedEffect(callSession?.phase, callSession?.callId) {
        val phase = callSession?.phase
        if (phase != CallRules.Phase.ACTIVE) {
            callDurationTick = 0L
            // Anruf zu Ende — STT-Ausfall-Markierung auch räumen.
            callSttFailed = false
            callInfoLine = null
            screengrabConfirmOpen = false
            if (callTalkRecording) {
                runCatching { callRecorder.cancel() }
                callTalkRecording = false
            }
            // Lifecycle-Cancel bei Call-Ende — die Freihand-Erkennung
            // stirbt MIT dem Anruf (kein Mikro-Claim über den Call hinaus);
            // der Modus startet je NEUEM Anruf frisch (Default unten).
            callStt.stop()
            callSttListening = false
            callHandsFree = false
            // Route/MODE/SCO-Bein zurück (fail-soft, idempotent
            // — ohne je angesetzten Wechsel passiert nichts) + TTS-Media-Usage.
            CallAudioRoute.release(context)
            ChatSpeechSpeaker.restoreMediaUsage()
        } else {
            callDurationTick = System.currentTimeMillis()
            // Gesprächs-Route ansetzen (Telefonat-Verband
            // — Auto-Bluetooth/Kabel/USB vor Medien-Route; ohne externes
            // Gesprächsgerät bleibt ALLES wie heute, KEIN Ohrhörer-Wechsel).
            // Fail-soft: ein Routing-Fehler bricht den Anruf NIE ab.
            CallAudioRoute.apply(context)
            // Freihand startet AUTOMATISCH im angenommenen Anruf,
            // wenn on-device-STT verfügbar UND das Mikro erlaubt ist (§3.2-A-
            // Default des Plans); sonst bleibt es ehrlich bei Push-to-Talk —
            // der Nutzer lang-drückt den Mikro-Knopf, sieht den Grund-Hinweis.
            if (callSttSupported) {
                val micGranted = ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.RECORD_AUDIO,
                ) == PackageManager.PERMISSION_GRANTED
                if (micGranted && !callHandsFreeChosen) {
                    // Auto-Freihand NUR bis zum ersten Nutzer-
                    // Takt — hat der Nutzer für DIESEN Anruf bewusst Push-to-
                    // Talk gewählt, gewinnt die Wahl auch über Remounts.
                    callHandsFree = true
                    callStt.start()
                }
            }
            while (callSession?.phase == CallRules.Phase.ACTIVE) {
                kotlinx.coroutines.delay(1000L)
                callDurationTick = System.currentTimeMillis()
            }
        }
    }
    LaunchedEffect(callTalkRecording) {
        if (callTalkRecording) {
            kotlinx.coroutines.delay(CallRules.AUDIO_CHUNK_MAX_MS)
            if (callTalkRecording) callTalkStop()  // Turn-Cap (§3.1, kein Diktat)
        }
    }
    LaunchedEffect(screengrabConfirmOpen) {
        if (screengrabConfirmOpen) {
            kotlinx.coroutines.delay(CallRules.SCREENGRAB_CONFIRM_MS)
            screengrabConfirmOpen = false
        }
    }
    // Screen-Räumung — Chat-Route verlassen (Tab-Wechsel mitten im
    // Anruf) stoppt die Freihand-Erkennung (kein Mikro-Claim ohne sichtbaren
    // Call-Strip). Die Rückkehr startet frisch: der Phasen-Effect oben läuft
    // bei JEDEM neuen Mount (LaunchedEffect = Mount + Key-Wechsel).
    DisposableEffect(Unit) {
        onDispose {
            callStt.stop()
            callSttListening = false
            // Tab-Wechsel mitten im Anruf — Route/MODE/
            // SCO-Bein + TTS-Media-Usage zurück (fail-soft, idempotent).
            CallAudioRoute.release(context)
            ChatSpeechSpeaker.restoreMediaUsage()
        }
    }

    // ── Call-Verlauf — Anruf-Bubble/Verpasst-Zeile je Ende ──────────────────
    // Genau EIN Verlaufs-Eintrag je call_id: der RelayClient hält die ENDED-
    // Session 10 s („Anruf beendet“-Fenster) und Phasen-Effekte feuern je
    // Phasenwechsel — das Done-Set dedupliziert (kein Doppel-Eintrag, auch
    // nicht über App-Rückkehr/Mount-Ketten). Dauer liefert das PHONE lokal
    // (CallRules.callRecordFor aus activeSinceMs/endedAtMs).
    // Das Done-Set ist rememberSaveable — ein remember{Set} überlebt
    // Remounts (Tab-Wechsel/Rotation) NICHT; ein
    // Re-Mount im ENDED-Fenster persistierte dieselbe call_id ein zweites Mal
    // (Disk-vs-Disk-Duplikate, Store-seitig kein append-Dedupe).
    val callRecordedIds: MutableSet<String> = rememberSaveable(
        stateSaver = listSaver<MutableSet<String>, String>(
            save = { it.toList() },
            restore = { it.toHashSet() },
        ),
    ) { mutableStateOf(HashSet<String>()) }.value
    LaunchedEffect(callSession?.phase, callSession?.callId) {
        val cs = callSession ?: return@LaunchedEffect
        if (cs.phase != CallRules.Phase.ENDED) return@LaunchedEffect
        if (!callRecordedIds.add(cs.callId)) return@LaunchedEffect
        if (cs.agentId.isBlank()) return@LaunchedEffect
        // Settings-Toggle „Anruf-Verlauf aufzeichnen“ (default an): aus =
        // der Anruf hinterlässt KEINE Spur im Verlauf.
        val record = CallRules.callRecordFor(
            cs, CallHistoryPrefs.recordEnabled(context),
        ) ?: return@LaunchedEffect
        val endedAt = cs.endedAtMs ?: System.currentTimeMillis()
        // Live-Anzeige in der Conversation-Zeitlinie (Anzeige-Text baut das
        // Widget je Locale — text bleibt bewusst leer).
        val nextId = (messages.maxOfOrNull { it.id } ?: 0L) + 1L
        messages = messages + ChatMessage(
            id = nextId,
            agentId = cs.agentId.hashCode(),
            fromAgent = false,
            text = "",
            time = formatTimestamp(endedAt),
            date = ChatDateRules.dayKey(endedAt),
            call = ChatCallInfo(
                direction = record.direction,
                missed = record.missed,
                durationSec = record.durationSec,
            ),
        )
        liveMessagesPresent = true
        // Platte: Eintrags-Art kind=call im ChatHistoryStore — fließt durch
        // ALLE Verbände (FIFO-Cap, Byte-Deckel, clearAgent-Löschverband,
        // P24-Siegel über den ganzen Datei-Inhalt).
        ChatHistoryStore.appendAsync(
            ChatHistoryStore.root(context.applicationContext),
            ChatHistoryStore.Entry(
                seq = endedAt,
                agentId = cs.agentId,
                chatId = cs.chatId,
                fromAgent = false,
                text = "",
                time = formatTimestamp(endedAt),
                callInfo = ChatHistoryStore.CallInfo(
                    direction = record.direction,
                    missed = record.missed,
                    durationSec = record.durationSec,
                ),
            ),
        )
    }

    // ── Route-Wrapper — Status-Zeile (aktiv) schwebt ÜBER der Route ─────────
    // (WA-Muster unter dem Kopf, kein Verdeckens des Chat-Headers), die
    // Klingel-Karte liegt als Overlay über Liste UND Conversation. Das
    // bestehende if/else bleibt unangetastet (Flat-Indent bewusst).
    // Die TopBar-Geometrie zieht EINMAL an DIE Route-Wurzel: der
    // CallActiveStrip (erstes Kind) sitzt ab (0,0) HINTER der TopAppBar —
    // ohne TopBar-Nachlass ist der Auflegen-Knopf unerreichbar und die
    // Bodies zeigen eine Zusatz-Lücke in Strip-Höhe. Wie bei der Pane-Wurzel
    // konsumiert die Wurzel Teil selbst (Oben = TopBar-Geometrie), die Bodies
    // (AgentListBody/ConversationBody) behalten NUR den Boden (der Scaffold-
    // Nachlass unten = Bar-Slot bzw. 0 je Gate) — KEIN Doppel an JEDEM der
    // drei Konsum-Punkte. Das Design bleibt: der Strip hängt unter dem
    // Kopf, die Liste/Conversation folgt unmittelbar darunter.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = padding.calculateTopPadding()),
    ) {
        if (callSession?.phase == CallRules.Phase.ACTIVE && callSession != null &&
            callAlias != null
        ) {
            val cs = callSession!!
            CallActiveStrip(
                session = cs,
                alias = callAlias,
                durationSeconds = CallRules.activeSeconds(cs, callDurationTick),
                steerCapabilityOn = callSteerCapabilityOn,
                screengrabPendingConfirmation = screengrabConfirmOpen,
                talkRecording = callTalkRecording,
                handsFree = callHandsFree,
                sttListening = callSttListening,
                sttFailed = callSttFailed,
                infoLine = callInfoLine,
                onToggleSteer = { RelayClient.setCallAgentSteer(!cs.agentScreenSteer) },
                onScreengrabRequest = { callScreengrabTap() },
                onTalkStart = { callTalkStart() },
                onTalkEnd = { callTalkStop() },
                onToggleHandsFree = { toHandsFree -> callToggleHandsFree(toHandsFree) },
                onHangUp = { RelayClient.hangUpCall() },
            )
        }
        Box(modifier = Modifier.fillMaxSize()) {
    if (agent == null) {
        AgentListBody(
            // Die Wurzel trägt den TopBar-Nachlass —
            // hier bleibt NUR der Boden (Bar-Slot bzw. 0 je Gate), KEIN Doppel.
            padding = PaddingValues(bottom = padding.calculateBottomPadding()),
            agents = agents,
            messages = allMessages,
            onOpen = { id ->
                selectedAgentId = id
                // Eingabe beginnt je Conversation neu (Entwurf je Agent
                // bewusst nicht — ein Feld reicht, State bleibt minimal).
                // Ein wartender Share-Prompt überlebt die
                // Öffnung — der Wipe übernimmt ihn statt zu leeren.
                inputText = pendingSharePrompt ?: ""
                pendingSharePrompt = null
                // W4-B (Zitieren): Zitier-Modus ebenfalls je Conversation neu.
                replyQuote = null
            },
        )
    } else {
        // Die Route-2-Wurzel trägt BEIDE
        // Chat-Zustände — der Boden-Verband folgt JEDEM eigenständig und wird
        // bewusst NICHT hier doppelt verankert:
        //  - Liste (AgentListBody): Boden NUR je Zustand OHNE Leistenslot
        //    (Rail/TwoPane/Handy-Landschaft) — play-36 Rail-Boden = 48 dp +
        //    navigationBars via SSOT-Helfer [WindowFoldRules.
        //    bottomBarFloorPadding]; sitzt die Tab-Leiste (kompaktes Portrait,
        //    keine Conversation), trägt SIE den Boden (Scaffold-Padding =
        //    Bar-Geometrie), ein Extra läge doppelt, github-34 = 0-dp-Delta.
        //  - Conversation (ConversationBody): KEIN Boden-Padding hier — NUR
        //    die ChatInputBar trägt imePadding + navigationBarsPadding
        //    (W4-01-Contract §343, KDoc oben); ein Screen-Boden-Wrap würde
        //    die Gesture-Säule DOPPELT rechnen (Blind-Stack vermieden).
        //    Je TwoPane (expanded, kein Bar-Slot) läuft derselbe interne
        //    Verband unter PaddingValues(0) — der Conversation-Boden bleibt
        //    allein am Composer, die Liste bekommt den Helfer.
        ConversationBody(
            // Die Wurzel trägt den TopBar-Nachlass —
            // hier bleibt NUR der Boden (je gate = 0, die Conversation lebt
            // ohnehin ohne Bar-Slot); der ChatInputBar-Boden unverändert.
            padding = PaddingValues(bottom = padding.calculateBottomPadding()),
            agent = agent,
            conversation = allMessages.filter { it.agentId == agent.id },
            working = agentWorking[agent.agentId],
            // Nur der Fehler des AKTIVEN Agenten — Demo-
            // Einträge (blank agentId) haben nie einen Banner-Eintrag.
            errorBanner = agent.agentId.takeIf { it.isNotBlank() }?.let { sendErrors[it] },
            onDismissError = { sendErrors = sendErrors - agent.agentId },
            statusOfMessage = { message ->
                // Endgültig fehlgeschlagener Send →
                // 'failed'-Status (✕-Chip) statt des gelogenen '✓ Gesendet'.
                if (message.id in failedLocalIds) {
                    "failed"
                } else {
                    // HAKEN-FIX (2): MONOTONE CHIP-FUSION statt Fallback-Kette.
                    // Vorher: msgIdByLocalId → chatStatus[msg_id] ?: restored...
                    // — eine EVICTED Live-Zuordnung (>500 msg_ids, Medien-Chunks)
                    // drückt den Chip auf 1 Haken, obwohl delivered/read schon
                    // bekannt war; nach dem Neustart lag alles nur auf dem
                    // Sendezeit-Snapshot. Jetzt: Maximum über ALLE Quellen
                    // (ChatStatusRank.highestOf = Nie-unter-Höchststand):
                    // - Live-Map (Broker, evictbar) — nach Eviction beitragslos,
                    //   nie ein Downgrade-Anker;
                    // - restoredStatusById (Platte: Side-Car-Höchststand ⊔
                    //   Sendezeit-Snapshot, s. Restore-Verband);
                    // - persistenter High-Water je local_id (Rotation), gefüllt
                    //   vom Sammler-Effekt bei JEDEM Status-Frame.
                    // 'failed' bleibt Schranke,
                    // read heilt — dieselbe Monotonie wie shouldApply.
                    ChatStatusRank.highestOf(
                        listOf(
                            msgIdByLocalId[message.id]?.let { msgId -> chatStatus[msgId] },
                            restoredStatusById[message.id],
                            statusHighWaterByLocalId[message.id],
                        ),
                    )
                }
            },
            elapsedMsByMessageId = { messageId ->
                // PH-FIX-CHAT-A (F1): elapsed_ms ist bei der Übernahme an die
                // msg_id gebunden — der 200er-Cap von chatEvents kann keine
                // Zuordnung mehr verschieben (vorher: id − INCOMING_ID_BASE
                // als Index, verschob sich beim Cappen auf ALLE Events).
                elapsedMsByMsgId[messageId]
            },
            inputText = inputText,
            onInputChange = { inputText = it },
            onSend = {
                val text = inputText.trim()
                if (text.isNotEmpty()) {
                    inputText = ""
                    // W4-B (Zitieren): mit aktivem Antwort-Verweis geht die
                    // Antwort in den Zitier-Verband (Draht-Text + Live-Bubble
                    // mit Zitat-Block, s. submitQuoted).
                    // Die Auswahl am Komposer (Modell/
                    // Denken) reist mit JEDER Nachricht mit.
                    submitQuoted(
                        agent, text, replyQuote,
                        composerModel = ChatComposerPrefs.model(context, agent.agentId),
                        composerEffort = ChatComposerPrefs.effort(context, agent.agentId),
                    )
                    replyQuote = null
                }
            },
            // Der FP-Abgleich lebt als ⋮-Menü-Eintrag und versendet
            // 'FP-ABGLEICH:
            // <64 Hex des session_fp>' VERDECKT (RelayClient.sendFpCheck,
            // persist=false) — in der App erscheint er NICHT als Chat-Bubble.
            // Die Antwort kommt als chat.fp_check(-enc)-Kontrollframe bzw.
            // (Legacy-Agent) als 'Fingerprint-Abgleich'-Text; BEIDES verarbeitet
            // der RelayClient verdeckt (Banner/Ergebnis-Zeile, nie Chat-Zeile).
            // Fehler beim Senden = SendErrorBanner wie bei jeder anderen Zeile.
            onFpCheck = {
                val fp = RelayClient.sessionFingerprint(agent.agentId)
                if (fp == null) {
                    sendErrors = sendErrors + (
                        agent.agentId to
                            context.getString(R.string.chat_e2e_missing)
                        )
                } else {
                    RelayClient.sendFpCheck(agent.agentId) { ok, error, _ ->
                        if (!ok) {
                            sendErrors = sendErrors + (
                                agent.agentId to context.getString(
                                    R.string.chat_send_failed,
                                    error ?: context.getString(R.string.chat_send_failed_unknown),
                                )
                                )
                        }
                    }
                }
            },
            // MEDIA-T1: Anhang-Button (Picker/Datei/Voice) + Upload-Fortschritt
            // je media_id für die eigenen Medien-Bubbles.
            onAttach = { attachSheetOpen = true },
            voiceRecording = voiceRecording,
            onVoiceToggle = { toggleVoice() },
            // Hold-to-Record-Verband — die Geste rutscht
            // in den runden Mikro-Knopf, die Fahne hängt über der Composer-Zeile.
            onVoiceHoldStart = { startVoiceHold() },
            onVoiceHoldEnd = { outcome, holdMs -> endVoiceHold(outcome, holdMs) },
            onVoiceHoldCancelState = { cancelling -> voiceHoldCancelling = cancelling },
            voiceHoldCancelling = voiceHoldCancelling,
            onVoiceCancel = { cancelVoiceRecording() },
            uploadOfMedia = { mediaId ->
                mediaId.takeIf { it.isNotBlank() }?.let { mediaUploads[it] }
            },
            // Holen eingehender Medien. Die eigentliche
            // Download-Implementierung (Relay GET /media/{id}, E2E, Chunk-Frame)
            // bindet der KOORDINATOR an ChatMediaDownload.handler an — die Chat-UI
            // ruft hier nur den Hook und refüllt nach onDone(path) die Bubble
            // (media.localPath → normale Voice-Zeile mit Play/Pause/Fortschritt).
            // Ohne Hook / bei Fehlschlag: onDone(null) — die Voice-Zeile zeigt
            // ehrlich „Nicht abrufbar — erneut holen“ (kein Fake-Player).
            onDownloadMedia = { mediaId, onDone ->
                val handler = ChatMediaDownload.handler
                if (handler == null) {
                    onDone(null)
                } else {
                    handler(agent.agentId, mediaId) { path ->
                        if (!path.isNullOrBlank()) {
                            messages = messages.map { m ->
                                val media = m.media
                                if (media != null && media.mediaId == mediaId && media.localPath.isBlank()) {
                                    m.copy(media = media.copy(localPath = path))
                                } else {
                                    m
                                }
                            }
                        }
                        onDone(path)
                    }
                }
            },
            // „Chat löschen“ — Nachrichten-Liste SOFORT im
            // State räumen + Persist-Verlauf je Agent asynchron von der Platte
            // (ChatHistoryStore.clearAgent — gehashte Datei + Legacy-Zwilling).
            // KEIN Relay-/E2E-Eingriff: die verschlüsselten Session-Keys
            // (IdentityStore/relay-keys) bleiben unangetastet.
            onClearHistory = {
                messages = messages.filterNot { it.agentId == agent.id }
                // J3-FIX: Siegel-Breach-Banner gehört zum gelöschten Verlauf —
                // mit ihm weg, sonst bleibt das rote Banner nach dem Recovery
                // dauerhaft stehen und unterdrückt den Suchindex-Hinweis.
                historySealBreach = false
                if (agent.agentId.isNotBlank()) {
                    mediaScope.launch(Dispatchers.IO) {
                        ChatHistoryStore.clearAgent(
                            ChatHistoryStore.root(context.applicationContext),
                            agent.agentId,
                        )
                    }
                }
            },
            // P24 (MERGE-LANE 18.11.): Siegel-Verstoß-Fehlerzustand — die
            // Verlauf-löschen-Aktion nutzt den BESTEHENDEN Chat-löschen-Weg
            // (Bestätigungsdialog + onClearHistory räumt die Agent-Verlaufs-
            // datei inkl. Siegel; E2E-Keys unangetastet).
            historySealBreach = historySealBreach,
            // PH-6: dezenter Suchindex-Aufbau-Hinweis (kein Blockieren).
            searchIndexBuilding = searchIndexBuilding,
            // Globaler Such-Abschnitt + Sprung-Brücke —
            // Treffer-Anker (Hit → JumpAnchor) an den Resolver-Effekt oben;
            // Ziel-Id geht je Konsum wieder auf null (Screen-Effekt meldet die
            // Landung zurück).
            onGlobalJump = { pendingGlobalJump = GlobalSearchRules.jumpAnchor(it) },
            globalJumpTargetId = globalJumpTargetId,
            onConsumeGlobalJump = { globalJumpTargetId = null },
            // Rot-Banner bei Abweichung/Reset unter dem Kopf.
            e2eBanner = e2eBanner,
            onDismissE2eBanner = { RelayClient.clearE2eBanner() },
            // B6 (Multi-Gerät): dezente Backfill-Zeile + Blickpunkt-Halten.
            backfillSyncing = agent.agentId.isNotBlank() && agent.agentId in backfillSyncing,
            historyPrependCount = historyPrependCounts[agent.id] ?: 0,
            onConsumePrependCount = {
                RelayClient.clearHistoryPrependCount(agent.id)
            },
            // Das verdeckte FP-Ergebnis DIESES Agenten (Demo-Eintrag
            // ohne eigene agentId hat niemals eines) + Abmelden der Zeile.
            fpCheckResult = agent.agentId.takeIf { it.isNotBlank() }
                ?.let { id -> fpCheckResults[id] },
            onDismissFpCheck = { RelayClient.clearFpCheckResult(agent.agentId) },
            // W4-B (Zitieren): Antwort-Overlay (Strip über der Eingabe-Leiste)
            // + Zitat-Block über der gesendeten Bubble; onReply = Longpress.
            replyQuote = replyQuote,
            onSetReply = { replyQuote = it },
            onDismissReply = { replyQuote = null },
            onBack = {
                // Banner des Agenten beim Verlassen clearen.
                closeConversation()
            },
        )
    }

            // ── Klingel-Karte als OVERLAY über beiden Zuständen
            // (Annehmen/Ablehnen sind 48-dp-Pills in CallScreen, Vibration über
            // den Ring-Kanal des RelayClient).
            if (callSession?.phase == CallRules.Phase.RINGING && callSession != null &&
                callAlias != null
            ) {
                val cs = callSession!!
                CallRingingOverlay(
                    session = cs,
                    alias = callAlias,
                    onAccept = { RelayClient.acceptCall() },
                    onDecline = { RelayClient.declineCall() },
                    // W33-L23 A: Boden-Nachlass des Scaffold (Tab-Leiste) an
                    // das Overlay weitergeben — wie bei den Bodies (die
                    // laufen weiter unter der Leiste durch, NUR das
                    // Overlay hebt sich).
                    bodenFreiraum = padding.calculateBottomPadding(),
                )
            }
            // ── AUSGEHENDER Anruf — dieselbe Overlay-Ebene (reagiert in
            // Liste UND Conversation, z. B. Tap an der Agenten-Kachel): Vollbild
            // „Klingeln …“ + Abbrechen. Der Agent nimmt mit dem BESTAND
            // call_invite.enc derselben call_id ab → CallActiveStrip übernimmt.
            if (callSession?.phase == CallRules.Phase.OUTGOING_RINGING && callSession != null &&
                callAlias != null
            ) {
                val cs = callSession!!
                CallOutgoingOverlay(
                    session = cs,
                    alias = callAlias,
                    onCancel = { RelayClient.cancelOutgoingCall() },
                    // W33-L23 A: derselbe Boden-Nachlass wie beim Klingel-Overlay.
                    bodenFreiraum = padding.calculateBottomPadding(),
                )
            }
        }  // Box (Call-Overlay-Ebene)
    }  // Column (Call-Route-Wrapper)

    // MEDIA-T1: Anhang-Auswahl (Foto/Video, Datei, Sprachnachricht). Der
    // Sheet öffnet NUR innerhalb einer geöffneten Conversation (Picker-
    // Launcher brauchen den Agenten-Kontext); Voice startet direkt.
    // Trigger-Vertrag in AttachSheetRules gepinnt (JVM-testbar). Das
    // Sheet-Nicht-Öffnen im gepaarten Live-Chat war KEIN State-Reset-Race,
    // sondern das ID-VORZEICHEN (Live-ID = agentId.hashCode(), kann negativ
    // sein); „offen“ kommt daher vorzeichenfest aus der Agenten-Liste,
    // nicht aus `id >= 0`.
    if (AttachSheetRules.shouldRenderSheet(
            attachSheetOpen,
            AttachSheetRules.isConversationOpen(selectedAgentId, agents.map { it.id }),
        )
    ) {
        AttachSheet(
            onPickImage = {
                imagePicker.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo,
                    )
                )
            },
            onPickFile = { filePicker.launch(arrayOf("*/*")) },
            onVoiceToggle = { toggleVoice() },
            onDismiss = { attachSheetOpen = false },
        )
    }
}

// ── Agenten-Liste ────────────────────────────────────────────────────────────

/** Liste der gekoppelten Agenten mit Online-Punkt und Vorschau-Zeile. */
@Composable
private fun AgentListBody(
    padding: PaddingValues,
    agents: List<ChatAgent>,
    messages: List<ChatMessage>,
    onOpen: (Int) -> Unit,
) {
    // Der BODEN der Liste — NUR je
    // Zustand OHNE Leistenslot (Rail/TwoPane/Handy-Landschaft, je TwoPane
    // auch PaddingValues(0)) hebt das Scaffold den Boden NICHT und die
    // letzten Reihen endeten hart am Fensterboden IN der Gesture-Säule
    // (K4-Verstoß). Der Helfer ([WindowFoldRules.bottomBarFloorPadding],
    // EINE Formel je Verband) bringt 48 dp Haus-Touch-Raum + navigationBars;
    // mit Leistenslot (kompaktes Portrait) trägt die Leiste den Boden —
    // kein Extra, github-34 = 0-dp-Delta bleibt. null-fiber fail-soft
    // (Preview-/alt-Kontext) = Leiste angenommen.
    // Conversation-Auflage: der Boden der offenen Conversation bleibt allein
    // an der ChatInputBar (W4-01 §343 — kein Blind-Stack, KDoc Route-2-Wurzel).
    val fold = LocalWindowSizeClass.current?.let {
        WindowFoldRules.compose(it.widthSizeClass, it.heightSizeClass)
    }
    // Such-/Filter-Merker am Screen-Geltungsbereich (derselbe
    // Route-Saveable-Verband wie der Item-Platz vor) + EINE Ableitung mit Keys.
    var listQuery by rememberSaveable { mutableStateOf("") }
    var listFilter by rememberSaveable { mutableStateOf("alle") }
    // Ableitung (Query-Treffer im Namen ODER der Preview + Statusfilter) als
    // remember(agents, messages, listQuery, listFilter) statt je Body-Lauf —
    // jede Neukomposition (Send-Fehler, Chat-Events, Status-Chips) rechnete
    // die Filter-Faser vorher NEU; jetzt nur je Treffer/Filter-Änderung.
    // Rückgabe = Reihen MIT Lazy-Key: die agentId NUR je non-blank UND
    // einmalig (der Relay-Bestand trägt Alt-""-Zeilen; ein
    // Doppel-Key wirft die LazyColumn — AgentListRowKeys fängt die Seiten),
    // sonst Positions-Fallback "row:<idx>" (stabil je Ableitung).
    val filteredAgentRows = remember(agents, messages, listQuery, listFilter) {
        val q = listQuery.trim()
        val filtered = agents.filter { agent ->
            val matchesQuery =
                q.isBlank() ||
                    agent.name.contains(q, ignoreCase = true) ||
                    (messages.lastOrNull { it.agentId == agent.id }?.text ?: "")
                        .contains(q, ignoreCase = true)
            val matchesFilter = when (listFilter) {
                "online" -> agent.online
                "offline" -> !agent.online
                else -> true
            }
            matchesQuery && matchesFilter
        }
        val rowKeys = AgentListRowKeys.keysOf(filtered.map { it.agentId })
        filtered.mapIndexed { index, agent -> AgentListRow(agent, rowKeys[index]) }
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            // Boden NUR je Zustand OHNE Leistenslot — der
            // SSOT-Helfer je [WindowFoldRules.bottomBarFloorPadding]; mit
            // Leiste = Modifier (KEIN Extra, github-34 = 0-dp-Delta).
            .then(
                if (WindowFoldRules.bottomBarHost(fold)) {
                    Modifier
                } else {
                    Modifier.padding(
                        bottom = WindowFoldRules.bottomBarFloorPadding(fold),
                    )
                }
            ),
        // 'Agenten'-Kopfzeile + Untertitel KOMPLETT weg —
        // die Liste beginnt direkt mit der Such-Kapsel. Kein hängender
        // Titel-Restraum: SectionTitle trug paddingFromBaseline(top = 28.dp)
        // ein; der ist mit dem Item entfallen. Einzig der Rhythmus-Abstand
        // zur Top-Bar bleibt als contentPadding(top) — konsistent zur
        // 16-dp-Seiten-Rhythmik der Kapsel/Zeilen.
        contentPadding = PaddingValues(top = 12.dp, bottom = 16.dp),
    ) {
        // Ehrlicher Leerzustand ohne Kopplung — statt
        // erfundener „Agent 1-3“-Einträge der Klartext-Stand plus der Pfad
        // zu Einstellungen › Server (Demo-Daten sind entfernt).
        if (agents.isEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        stringResource(R.string.chat_empty_no_agents),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = FlipsiColors.TextPrimary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.chat_empty_no_agents_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                }
            }
        }
        // Such-Kapsel + Filter-Chips. Nur
        // ehrliche Filter: Alle / Online / Offline (Ungelesen-Leseschalter
        // existiert datenseitig nicht → der Chip LÜGT, also fehlt er).
        // Merker + Ableitung wohnen je Screen-Kopf (oben) — das
        // Item bindet nur; die Reihen laufen als EIGENE Lazy-Items mit Key.
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(FlipsiColors.PanelElev)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Magnifier als ic_search-Vector (Icons.Filled.Search) —
                    // das 🔍-Emoji war schrift-/Versionsabhängig und kein echter
                    // Ikonenschnitt, gleicher Stil wie
                    // ConversationSearchBar).
                    Icon(
                        Icons.Filled.Search,
                        contentDescription = null,
                        tint = FlipsiColors.TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    BasicTextField(
                        value = listQuery,
                        onValueChange = { listQuery = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(
                            color = FlipsiColors.TextPrimary,
                            fontSize = 15.sp,
                        ),
                        cursorBrush = SolidColor(FlipsiColors.Ember),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (listQuery.isEmpty()) {
                                Text(
                                    stringResource(R.string.chat_list_search_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = FlipsiColors.TextSecondary,
                                )
                            }
                            inner()
                        },
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChipFlipsi(
                        label = stringResource(R.string.chat_filter_all),
                        active = listFilter == "alle",
                        onClick = { listFilter = "alle" },
                    )
                    FilterChipFlipsi(
                        label = stringResource(R.string.chat_filter_online),
                        active = listFilter == "online",
                        onClick = { listFilter = "online" },
                    )
                    FilterChipFlipsi(
                        label = stringResource(R.string.chat_filter_offline),
                        active = listFilter == "offline",
                        onClick = { listFilter = "offline" },
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
            // Filterung: Query-Treffer im Namen ODER der Preview + Statusfilter.
            val q = listQuery.trim()
            val filteredAgents = agents.filter { agent ->
                val matchesQuery =
                    q.isBlank() ||
                        agent.name.contains(q, ignoreCase = true) ||
                        (messages.lastOrNull { it.agentId == agent.id }?.text ?: "")
                            .contains(q, ignoreCase = true)
                val matchesFilter = when (listFilter) {
                    "online" -> agent.online
                    "offline" -> !agent.online
                    else -> true
                }
                matchesQuery && matchesFilter
            }
            if (filteredAgentRows.isEmpty()) {
                Text(
                    stringResource(R.string.chat_list_empty_result),
                    style = MaterialTheme.typography.bodySmall,
                    color = FlipsiColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        // Je Reih EIGENES Lazy-Item mit stabilem Key — die
        // Vorschau-Zeile = letzte Nachricht dieses Agenten (oder Hinweis).
        items(filteredAgentRows, key = { it.key }) { row ->
            val agent = row.agent
            val preview = messages.lastOrNull { it.agentId == agent.id }?.text
                ?: stringResource(R.string.chat_list_no_messages)
            AgentRow(
                agent = agent,
                preview = preview,
                onClick = { onOpen(agent.id) },
                // Anruf-Knopf an der Agenten-Kachel — direkt rauf
                // (CallRules/RelayClient schließen Zweitrufe fail-closed).
                onCall = {
                    if (agent.agentId.isNotBlank()) {
                        RelayClient.startOutboundCall(agent.agentId)
                    }
                },
            )
        }
    }
}

// ── Conversation (Verlauf + Eingabe) ────────────────────────────────────────

/**
 * Eine Conversation: Kopf, scrollender Verlauf und Eingabe-Leiste unten.
 *
 * W4-01 (App-Lane A, W4-01a) Header-Fix-Verband + IME-Verband — Contract
 * EXECUTIONSTATE §343 (verbatim, mit Manifest `windowSoftInputMode=
 * "adjustResize"` als Schiene 1):
 *  - Header (Agent-Name/FP-Button), Divider und Fehler-/E2E-Banner fix OBEN —
 *    außerhalb jeder ime-gepolsterten Streckung (kein imePadding auf dieser
 *    Column!),
 *  - Nachrichten-Liste weight(1f) (wird unterm IME-Fenster geschweigt),
 *  - NUR die ChatInputBar trägt imePadding()+navigationBarsPadding()
 *    (IME-Polster direkt am Box-Wrap der InputBar, darunter im Code).
 * edge-to-edge ist hier inaktiv (enableEdgeToEdge = 0 Treffer im
 * App-Tree) → klassischer Decor-fits-Pfad; Insets-Schienen sind dort 0 dp
 * und werden mit späterer edge-to-edge-Aktivierung wirksam. Der UX-Beweis
 * läuft NUR über den Emulator (siehe Beweis-Marker am InputBar-Box-Wrap) —
 * Robolectric kennt die IME-Grenze nicht.
 */
@Composable
private fun ConversationBody(
    padding: PaddingValues,
    agent: ChatAgent,
    conversation: List<ChatMessage>,
    working: RelayClient.AgentActivity?,
    errorBanner: String?,
    onDismissError: () -> Unit,
    statusOfMessage: (ChatMessage) -> String?,
    elapsedMsByMessageId: (Long) -> Long?,
    inputText: String,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onFpCheck: () -> Unit,
    e2eBanner: String?,
    onDismissE2eBanner: () -> Unit,
    // Verdecktes FP-Abgleich-Ergebnis (Statuszeile statt Chat-Bubble,
    // FpCheckNotice) + Abmelden der dismissbaren Zeile.
    fpCheckResult: RelayClient.FpCheckResult?,
    onDismissFpCheck: () -> Unit,
    onBack: () -> Unit,
    // MEDIA-T1: Anhang/Voice + Upload-Fortschritt (Progress-Chips je media_id).
    onAttach: (() -> Unit)? = null,
    voiceRecording: Boolean = false,
    onVoiceToggle: (() -> Unit)? = null,
    // Hold-to-Record-Verband (voiceHoldToRecord) am runden
    // Mikro-Knopf + Aufnahme-Fahne über der Composer-Zeile + Abbruch (X).
    onVoiceHoldStart: (() -> Boolean)? = null,
    onVoiceHoldEnd: ((VoiceHoldOutcome, Long) -> Unit)? = null,
    onVoiceHoldCancelState: ((Boolean) -> Unit)? = null,
    voiceHoldCancelling: Boolean = false,
    onVoiceCancel: () -> Unit = {},
    uploadOfMedia: (String) -> RelayClient.MediaUploadState? = { null },
    // W4-B (Zitieren): aktiver Antwort-Verweis (null = kein Zitier-Modus) +
    // Abwahl-Binding für das Overlay-Strip.
    replyQuote: ChatQuote? = null,
    onSetReply: (ChatQuote?) -> Unit = {},
    onDismissReply: () -> Unit = {},
    // Holen-Callback für eingehende Medien ohne
    // lokale Datei — null = kein Download-Dienst (Voice-Zeile zeigt einen
    // ehrlichen Hinweis statt eines toten Buttons).
    onDownloadMedia: ((mediaId: String, onDone: (String?) -> Unit) -> Unit)? = null,
    // „Chat löschen“ — die Implementierung (messages-Liste
    // + ChatHistoryStore) lebt im ChatScreen-Verband; hier kommt der
    // Bestätigungsdialog davor und der Nachträgliche Callback dahinter.
    onClearHistory: () -> Unit = {},
    // B6 (Multi-Gerät): dezent — der Verlauf dieses Agenten wird vom Gateway
    // nachgeladen (chat.backfill_request offen/angekommen). KEIN Blockieren:
    // die Zeile sitzt unter dem Kopf, der Verlauf bleibt bedienbar.
    backfillSyncing: Boolean = false,
    // B6: frisch prepended Verlauf-Zeilen SEIT dem letzten Zähreff — der
    // Blickpunkt des scrollenden Verlaufs hält sich (Index-Kompensation),
    // statt vom auto-Scroll ans Ende gerissen zu werden („Scroll-Position
    // nicht springen lassen“).
    historyPrependCount: Int = 0,
    onConsumePrependCount: () -> Unit = {},
    // P24 (MERGE-LANE 18.11.): Siegel-Verstoß beim Verlauf-Restore — FEHLER-
    // zustand statt Crash: Zeile (Titel + Ergebnis-Begründung) + Verlauf-löschen-Aktion
    // über den BESTEHENDEN Bestätigungsdialog-Weg (confirmDeleteChat →
    // onClearHistory; der Chat-löschen-Verband räumt die Verlaufsdatei inkl.
    // Siegel, E2E-Keys unangetastet).
    historySealBreach: Boolean = false,
    // PH-6: dezenter Suchindex-Aufbau-Hinweis (nie blockierend).
    searchIndexBuilding: Boolean = false,
    // Globaler Such-Abschnitt + Sprung-Brücke —
    // onGlobalJump meldet den Treffer-Anker an den ChatScreen-Resolver
    // (Agent-Wechsel-Gate dort); der Resolver reicht die aufgelöste lokale Id
    // zurück (globalJumpTargetId) und der Screen-Effekt unten setzt
    // searchOpen=false + searchFocusTarget wie beim lokalen Sprung, dann
    // onConsume.
    onGlobalJump: (SearchIndex.Hit) -> Unit = {},
    globalJumpTargetId: Long? = null,
    onConsumeGlobalJump: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    // Fokus-Griff des Composers — die Verpasst-Anruf-Zeile setzt
    // ihn (sichtbares Ergebnis des Taps: Tastatur + Antwort-Entwurf).
    val missedCallFocus = remember { FocusRequester() }
    // Missed-Tap bei OFFENEM Suchmodus — der Composer ist dann aus der
    // Composition, ein sofortiges requestFocus würde still fehlen und der
    // Entwurf bliebe unsichtbar. Der Tap schließt die
    // Suche; der Fokus geht erst post-composition (Composer remountet im
    // nächsten Frame).
    var missedFocusPending by remember { mutableStateOf(false) }
    LaunchedEffect(missedFocusPending) {
        if (missedFocusPending) {
            missedFocusPending = false
            runCatching { missedCallFocus.requestFocus() }
        }
    }
    // W4-B (Swipe-to-Reply): Reduced-Pass-Faser — EIN Lesen der Anim-Scala
    // je Composition (ChatMotionRules); steuert Geste-Settle UND Sprung-
    // Scroll der Chat-Suche (je Anim-Stelle genau einmal entschieden).
    val compositionContext = LocalContext.current
    val reducedMotion = remember(agent.agentId) {
        ChatMotionRules.reduced(ChatMotionRules.animatorScale(compositionContext.contentResolver))
    }
    // ── Modell-/Denken-Auswahl am Komposer ──────────────────────────────────
    // Gateway-Stand dieses Agenten — Modell-Katalog + laufendes
    // Modell ('current') + Denk-Stufe ('effort'), ALLES aus agent.models-Frames
    // (keine App-Defaults, Generik-Regel).
    val agentModelsLive by RelayClient.agentModels.collectAsState()
    val gatewayModelCurrent by RelayClient.agentModelCurrent.collectAsState()
    val gatewayModelEffort by RelayClient.agentModelEffort.collectAsState()
    // Auswahl lebt PRO AGENT (SharedPreferences via ChatComposerPrefs); die
    // lokalen States spiegeln sie für die Chips. Das Sheet öffnet per Chip.
    // Initial überlebt NUR ein exakter Server-Listenwert (stale getippte
    // Namen aus Vorgängerversionen fallen auf Auto — Anzeige ehrlich, sendbar
    // via submitQuoted ebenfalls serverlisten-gebunden).
    var composerModel by remember(agent.agentId, agentModelsLive[agent.agentId]) {
        mutableStateOf(
            sendableModel(
                ChatComposerPrefs.model(compositionContext, agent.agentId),
                agentModelsLive[agent.agentId],
            )
        )
    }
    var composerEffort by remember(agent.agentId) {
        mutableStateOf(ChatComposerPrefs.effort(compositionContext, agent.agentId))
    }
    var composerPickerOpen by remember(agent.agentId) { mutableStateOf(false) }
    // „Unterstützen“-Sheet — der Herz-Tap im Header öffnet
    // DIREKT dieses Sheet (mit der play-Billing-SupporterCard) statt Umweg
    // Einstellungen. GitHub-Edition: Herz nicht gerendert (Header-Gate).
    var supporterSheetOpen by remember(agent.id) { mutableStateOf(false) }
    // Beim Sheet-Schluss Fokus EXPLIZIT räumen — nach Klicks im Auto-Modell-
    // Menü darf der Auswahl-/Dismiss-Klick den Fokus sonst im Sheet hängen
    // lassen und die Eingabeleiste ist danach tot.
    // Das Sheet trägt seit dem 0.16.9-Freitext-Weg KEIN Textfeld mehr (Beweis
    // im ComposerUi), der IME-Grund ist strukturell zu; die clearFocus-Schiene
    // bleibt als Backstop, damit der Speichern-Pfad (Auswahlklick) und der
    // Abbruch-Pfad (onDismissRequest) beide sauber räumen (onDismissRequest
    // feuert beim Programm-Schluss NICHT, siehe ComposerUi-Verband).
    val focusManager = LocalFocusManager.current
    // Vorlesen je Agent (Prefs vorlesen_<agentId>) — der Spiegel
    // füttert den Regler im ChatModelSheet; das Enqueue in ChatScreen liest
    // den Prefs-Stand zur Laufzeit, der Regler wirkt also sofort.
    var composerReadAloud by remember(agent.agentId) {
        mutableStateOf(ChatSpeechPrefs.enabled(compositionContext, agent.agentId))
    }
    // Speaking-Chips je Bubble — zustandsgesteuert vom TTS-Singleton
    // (IDs der gerade/nächst vorgelesenen Antworten; Tap auf den Chip stoppt).
    val speakingIds by ChatSpeechSpeaker.speakingIds.collectAsState()
    // Composer-Chip als KURZEL — "A" = Auto (Agenten-
    // Standard-Modell aus der Konfiguration), "M" = Manuel (ein anderes
    // Modell wurde für diesen Chat gewählt). Das lange 'Auto · <Modell>'
    // blähte die Pill sonst auf und die Nachrichten-Zeile schrumpfte.
    // Das Modell selbst zeigt das Modell & Denken-Sheet (Auswahl-Status);
    // TalkBack kriegt die volle Erklärung über die *_a11y-Strings unten.
    val modelChipLabel = if (composerModel != null)
        stringResource(R.string.composer_chip_manual)
    else
        stringResource(R.string.composer_chip_auto)
    // ── Chat-Menü-Verband — ⋮-Menü am Kopf (ChatScreen-Header), Mediathek
    // als Overlay über dem Chat (Tab-Zeile entfällt),
    // Agenten-/Chatdesign-Sheets + Lösch-Bestätigung. Zustand JE Agent
    // (Agent-Wechsel räumt auf; kein saveable — Rotation kehrt in den Chat).
    var showMediathek by remember(agent.id) { mutableStateOf(false) }
    var agentSheetOpen by remember(agent.id) { mutableStateOf(false) }
    var designSheetOpen by remember(agent.id) { mutableStateOf(false) }
    var confirmDeleteChat by remember(agent.id) { mutableStateOf(false) }
    var sheetPictureError by remember(agent.id) { mutableStateOf(false) }
    // Tick-Mirror — Wallpaper-Wechsel invalidiert die
    // Conversation-Composition. ChatWallpaperPrefs schreibt SharedPreferences
    // (KEIN Snapshot-State); ChatWallpaper liest den Stand je Composition neu
    // — der Tick ist der Recompose-Zündpunkt (sonst frisst der Pick still).
    var wallpaperTick by remember { mutableIntStateOf(0) }
    // Avatar-Regel des Sheets an die Store-Revision binden: Pick/Entfernen
    // rendert die „Profilbild entfernen“-Option frisch (Revision ist Snapshot-
    // State, ein Lesen im Scope abonniert sie).
    val avatarRevision = AgentAvatarStore.revision
    val hasAvatarPicture = remember(avatarRevision, agent.agentId) {
        AgentAvatarStore.hasAvatar(compositionContext, agent.agentId)
    }
    // Foto-Picker der Sheets — Agenten-Avatar (app-privat Kopie via
    // AgentAvatarStore) und Chat-Wallpaper (app-privat Kopie via
    // ChatWallpaperPrefs — dieselbe Basis wie der Avatar, Parität
    // AgentAvatarStore; der reine URI-Verweis ist entfallen).
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            sheetPictureError = !AgentAvatarStore.setAvatar(
                compositionContext,
                agent.agentId,
                uri,
            )
        }
    }
    val wallpaperPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            // Pick-Bytes app-privat kopieren (Parität
            // AgentAvatarStore.setAvatar) — die Kopie überlebt Galerie-
            // Revokes; bei Fail bleibt der Zustand ehrlich auf „Standard"
            // (kein Tick → keine gefälschte Statuszeile).
            if (ChatWallpaperPrefs.setWallpaperImage(compositionContext, uri)) {
                wallpaperTick++
            }
        }
    }
    // ── W4-B (Chat-Suche): Magnifier-Verband ─────────────────────────────────
    // Suchleiste + Treffer-Liste über dem VOLLSTÄNDIGEN Verlauf (Disk-Restore
    // via ChatHistoryStore + Live-Ankömmlinge — NIEMALS am chatEvents-200er-
    // Cap hängend, Filter-Verband in ChatSearchRules). Sprung-Anker: Tap in
    // der Trefferliste kehrt zur Timeline zurück und scrollt zur Bubble.
    var searchOpen by remember(agent.agentId) { mutableStateOf(false) }
    var searchQuery by remember(agent.agentId) { mutableStateOf("") }
    val searchFocus = remember { FocusRequester() }
    var searchFocusTarget by remember { mutableStateOf<Long?>(null) }
    var searchHighlightId by remember { mutableStateOf<Long?>(null) }
    val searchMatches = remember(searchQuery, conversation) {
        ChatSearchRules.matches(searchQuery, conversation)
    }
    val searchActive = searchOpen && ChatSearchRules.active(searchQuery)
    // Agenten-Snapshot (Katalog-Namen für Gruppen-
    // Label je Treffer) + Index-Zähler (ehrlicher Leerzustand des globalen
    // Abschnitts) — beides je Composition frisch aus dem Store/Flow gelesen,
    // kein eigenes State, kein Blockieren.
    val relayAgentsLive by RelayClient.agents.collectAsState()
    val relayAgentNames = relayAgentsLive.associate { it.agentId to it.displayName }
    val searchIndexEntryCount = ChatHistoryStore.searchIndexEntryCount()
    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            runCatching { searchFocus.requestFocus() }
        }
    }
    // W4-FIX-JAG3 (Suche-Sprung): searchFocusTarget ist ZUGLEICH der Key DIESES
    // Effekts — ein Write auf den State mitten im Lauf ist ein Key-Diff und
    // startet den Effekt neu; der vorige Job stirbt an der nächsten Suspension.
    // Alte Ordnung (Reset AM ANFANG) tötete den Job an der Scroll-Suspension
    // VOR jedem Write: Sprung + Ember starben beide (5× am Emulator bewiesen,
    // Dumps C:/Dev/qa/w4r_*). Deshalb nie vor dem Highlight-Set reseten.
    LaunchedEffect(searchFocusTarget) {
        val target = searchFocusTarget ?: return@LaunchedEffect
        val idx = conversation.indexOfFirst { it.id == target }
        if (idx < 0) {
            // Treffer kam/war nicht im Verlauf (Verlauf zwischendurch neu geladen):
            // Request konsumieren (Key zurück auf null), sonst schluckt der Alt-Wert
            // einen Wiedertap auf denselben Treffer stillschweigend (gleicher Wert =
            // kein Key-Diff = kein Neustart dieses Effekts). Kein Scroll/Ember hier.
            searchFocusTarget = null
            return@LaunchedEffect
        }
        // Anim-Stelle: Sprung-Scroll über die Reduced-Pass-Faser (ChatMotionRules).
        if (reducedMotion) listState.scrollToItem(idx) else listState.animateScrollToItem(idx)
        // Ember VOR dem Key-Reset setzen — nach diesem Write folgt in DIESEM Job
        // keine Suspension mehr: das Reset-Write landet, der Job endet; das an
        // den Key-Diff angesetzte Cancel trifft einen bereits beendeten Job
        // (no-op), der Ablauf bleibt unangetastet.
        searchHighlightId = target
        searchFocusTarget = null
    }
    // Ember-Expiry EIGENER Effekt am Highlight-State (W4-FIX-JAG3): delay + Clear
    // dürfen NICHT im Sprung-Effekt hinter dessen Key-Reset liegen — das Reset-
    // Write ist ein Key-Diff am eigenen Effekt, der schlafende Job stirbt an der
    // delay-Suspension und highlight=null lief NIE (Ember bliebe dauerhaft an).
    // Hier schläft der Timeout-Job unter unverändertem Key und löscht nach ~1,6 s
    // zuverlässig; Sprung auf Treffer 2 innerhalb des Fensters setzt den Wert
    // neu → Fenster startet neu (Ember wandert mit, kein Alt-Rest).
    LaunchedEffect(searchHighlightId) {
        if (searchHighlightId == null) return@LaunchedEffect
        delay(1_600L)
        searchHighlightId = null
    }
    // Aufgelöster GLOBALER Sprung → dieselbe Ordnung
    // wie der lokale onJump (searchOpen zu, Query bleibt, searchFocusTarget im
    // Such-Effekt oben scrollt) — Konsum erst nach dem Set (keine Suspension
    // dazwischen, JAG3-Ordnung); der offene Anker wartet oben weiter, falls
    // der Screen hier nie anwendet.
    LaunchedEffect(globalJumpTargetId) {
        val target = globalJumpTargetId ?: return@LaunchedEffect
        searchOpen = false
        searchFocusTarget = target
        onConsumeGlobalJump()
    }
    // PH-FIX-CHAT-A (F4): die offene Conversation beim RelayClient melden —
    // Antworten DIESES Agenten erzeugen keine Notification, solange die App
    // im Vordergrund ist (RelayClient prüft beides). Beim Verlassen
    // zurücksetzen; Demo-Eintrag (blank agentId) bleibt null.
    DisposableEffect(agent.agentId) {
        RelayClient.chatVisibleAgentId = agent.agentId.takeIf { it.isNotBlank() }
        onDispose { RelayClient.chatVisibleAgentId = null }
    }
    // Auf die neueste Nachricht scrollen (unten = neueste).
    // W4-FIX-JAG2 (C8): Ende-Gate während der Chat-Suche — der Effekt feuerte
    // je conversation.size-Änderung (auch JE neue Antwort mitten im Such-
    // Sprung) und riss den animateScrollToItem-Sprung zur Treffer-Bubble
    // zum Listen-Ende zurück (Konflikt zweier Scroll-Anims, Sprung verloren).
    // Bei offener Suchleiste folgt der Verlauf dem Nutzer (Suchleiste zu =
    // gewohntes Ende Folgen; ein Rest-Zustand wird beim Schließen nicht
    // nachgezogen — der Nutzer ist eh am Lesen).
    // B6 (Multi-Gerät): ein reines Backfill-PREPEND ist KEIN Folgen-Anlass —
    // statt ans Ende zu zerrn hält der Blickpunkt sich (Index-Kompensation
    // um die prependeten Zeilen, ohne Animation = kein sichtbarer Sprung);
    // beim ersten Zusammensetzen der Conversation greift der gewohnte End-
    // Sprung (der Prepend ist dann bereits Teil der Ausgangsliste).
    var lastConversationSize by remember { mutableStateOf(-1) }
    LaunchedEffect(conversation.size) {
        if (searchOpen) return@LaunchedEffect
        if (conversation.isNotEmpty()) {
            val firstComposition = lastConversationSize == -1
            val grew = !firstComposition && conversation.size > lastConversationSize
            val prepended = historyPrependCount
            when {
                firstComposition -> {
                    listState.animateScrollToItem(conversation.lastIndex)
                    onConsumePrependCount()
                }
                grew && prepended > 0 -> {
                    val anchor = (listState.firstVisibleItemIndex + prepended)
                        .coerceAtMost(conversation.lastIndex)
                    onConsumePrependCount()
                    // Instant-Sprung auf dieselbe Inhaltsposition — KEINE Anim
                    // über evtl. 200 Zeilen (die würde sich als Sprung zeigen).
                    listState.scrollToItem(anchor)
                }
                else -> listState.animateScrollToItem(conversation.lastIndex)
            }
        }
        lastConversationSize = conversation.size
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
    ) {
        // B6 (Multi-Gerät): dezente Sync-Zeile — der Verlauf dieses Agenten
        // wird vom Gateway nachgeladen. Bewusst KEIN Blockieren/Deckel: nur
        // eine Zeile unter dem Kopf, der Verlauf bleibt bedienbar (Roadmap
        // Kap. 4.1: Backfill als Zusatz-Verband, nicht als Sperre).
        if (backfillSyncing) {
            Text(
                stringResource(R.string.chat_backfill_progress),
                style = MaterialTheme.typography.labelSmall,
                color = FlipsiColors.TextSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        // PH-6 (MERGE-LANE 18.11.): dezenter Aufbau-Hinweis der Volltext-
        // suche (gleiche dezent-Zeilen-Familie wie der Backfill-Hinweis).
        if (searchIndexBuilding) {
            Text(
                stringResource(R.string.search_index_building),
                style = MaterialTheme.typography.labelSmall,
                color = FlipsiColors.TextSecondary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        // P24 (MERGE-LANE 18.11.): Siegel-Verstoß — FEHLERZUSTAND statt Crash.
        // Ehrlich laut: Titel + Begründung + Verlauf-löschen-Aktion über den
        // bestehenden Bestätigungsdialog (confirmDeleteChat → onClearHistory
        // räumt die Agent-Verlaufsdatei inkl. Siegel — ein frischer Load startet
        // einen neuen, gesiegelten Verlauf; E2E-Keys bleiben unangetastet).
        if (historySealBreach) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.history_seal_breach_title),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = FlipsiColors.SignalRedText,
                    )
                    Text(
                        stringResource(R.string.history_seal_breach_body),
                        style = MaterialTheme.typography.labelSmall,
                        color = FlipsiColors.TextSecondary,
                    )
                }
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = { confirmDeleteChat = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.history_seal_breach_action_clear))
                }
            }
        }
        // Herz-Knopf = Support: play öffnet DIREKT das „Unterstützen“-Sheet
        // im Chat; GitHub hat das Herz vollständig nicht (keine
        // Supporter-Route).
        // Header im WA-Format — dynamisches Profilbild (AgentAvatarStore) +
        // ⋮-Chat-Menü (Agent ansehen / Chatdesign / Modell & Denken /
        // Mediathek öffnen / Chat löschen). Im Suchmodus
        // bleibt der Header als Kontext-Zeile (Agent-Header im Suchmodus
        // minimal behalten"); der FP-Abgleich-Button blendet dort aus.
        ConversationHeader(
            agent = agent,
            working = working,
            onBack = onBack,
            onFpCheck = onFpCheck,
            // W4-B (Chat-Suche): Magnifier-Knopf toggelt die Suchleiste.
            searchOpen = searchOpen,
            onSearchToggle = {
                searchOpen = !searchOpen
                if (!searchOpen) searchQuery = ""
            },
            // Herz (play) → DIREKT das „Unterstützen“-Sheet mit der
            // Billing-Karte (GitHub: Herz entfällt im Header).
            onSupport = { supporterSheetOpen = true },
            // Mediathek-Modus = Verlaufssuche ausblenden
            // (kein Blind-Tap auf die Suchleiste, die im Overlay fehlt).
            showSearchButton = !showMediathek,
            onMenuAgent = { agentSheetOpen = true },
            onMenuDesign = { designSheetOpen = true },
            onMenuModel = { composerPickerOpen = true },
            onMenuMediathek = {
                searchOpen = false
                showMediathek = true
            },
            onMenuDelete = {
                searchOpen = false
                showMediathek = false
                confirmDeleteChat = true
            },
            // Anruf-Knopf am Chat-Header — Besitzer ruft DIREKT (WA-Muster,
            // kleiner Telefon-Knopf neben ⋮). Demo-/leere agent_id = kein Knopf.
            onCall = {
                if (agent.agentId.isNotBlank()) {
                    RelayClient.startOutboundCall(agent.agentId)
                }
            },
        )
        HorizontalDivider(color = FlipsiColors.LineStrong)
        // PH2-FIX (E2E P1): dismissbare Fehler-Zeile direkt unter dem Kopf —
        // der Send-Fehler ist auf der Chat-Route sichtbar, ohne die Route zu
        // verlassen (BridgeStatus rendert hier nicht).
        SendErrorBanner(message = errorBanner, onDismiss = onDismissError)
        // Rot-Banner bei Fingerprint-ABWEICHUNG / Session-Reset
        // (möglicher Man-in-the-Middle) — gleiche rot-Sprache wie der Send-Fehler.
        SendErrorBanner(message = e2eBanner, onDismiss = onDismissE2eBanner)
        // Verdecktes FP-Abgleich-Ergebnis — dismissbare Statuszeile
        // unter dem Kopf (grün = bestanden, rot = Abweichung). NIE eine Chat-
        // Bubble: das Ergebnis lebt im Kontrollframe-Verband (RelayClient).
        FpCheckNotice(result = fpCheckResult, onDismiss = onDismissFpCheck)
        // Keine Tab-Zeile [Chat | Mediathek] — das Chat-Fenster ist pur
        // (nur der Chat selbst). Die
        // Mediathek lebt als Overlay (Menü „Mediathek öffnen"), Zurück per ‹-
        // Zeile; die Ausblendungen bleiben konsistent (im Mediathek-
        // Modus gibt es Composer ohnehin nicht).
        if (showMediathek) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { showMediathek = false }) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.mediathek_back_a11y),
                        tint = FlipsiColors.TextPrimary,
                    )
                }
                Text(
                    stringResource(R.string.mediathek_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = FlipsiColors.TextPrimary,
                )
            }
            // ── Mediathek-Overlay — alle Medien DIESES Agenten (Store-Verbind +
            // LIVE-Bubbles, STALE = Platzhalter-Karte); ohne Composer, volle Fläche.
            MediathekTabBody(
                agent = agent,
                conversation = conversation,
                modifier = Modifier.weight(1f),
            )
        } else {
            // W4-B (Chat-Suche): Suchleiste unter dem Tab-Verband (offen =
            // Tastatur fokusiert; X leert erst die Query, schließt dann).
            if (searchOpen) {
                ConversationSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    focusRequester = searchFocus,
                    onClose = {
                        if (searchQuery.isNotBlank()) searchQuery = "" else searchOpen = false
                    },
                )
            }
            if (searchActive) {
                // Treffer-Liste ersetzt die Timeline (gleicher Slot); Sprung-
                // Anker: Tap schließt die Liste (Query bleibt) → Timeline +
                // Scroll + Ember-Highlight je Sprung-Effekt oben.
                // Der weight ist auf die Column
                // GEWANDERT — die lokale Trefferliste teilt den Slot mit dem
                // globalen Abschnitt („Weitere Treffer in Verläufen“), dessen
                // onJump den Anker an den ChatScreen-Resolver meldet
                // (Agent-Wechsel-Gate dort, KEIN stiller Konsum).
                // Der Boden-Träger des Suchzustands — der Composer
                // (ChatInputBar mit navigationBars-Padding) ist WEG („die
                // Fläche gehört der Suche“), er war der EINE navigationBars-
                // Träger der Conversation:
                // die Treffer-Fläche übernimmt — 48 dp Haus-Touch-Raum + navBars
                // je SSOT-Helfer [WindowFoldRules.searchFloorPadding] (fold-FERN,
                // der Leistenslot ist hier CONVERSATION-GATED). github-34:
                // navBars ≡ 0 → 48 dp (0-dp-Delta am Inset-Anteil).
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(bottom = WindowFoldRules.searchFloorPadding()),
                ) {
                    ConversationSearchResults(
                        matches = searchMatches,
                        agentName = agent.name.takeIf { agent.agentId.isNotBlank() },
                        onJump = { matchId ->
                            searchOpen = false
                            searchFocusTarget = matchId
                        },
                    )
                    GlobalSearchResultsSection(
                        query = searchQuery,
                        agentNames = relayAgentNames,
                        indexEntryCount = searchIndexEntryCount,
                        indexBuilding = searchIndexBuilding,
                        onJump = onGlobalJump,
                    )
                }
            } else {
                // Chat-Hintergrund: Wallpaper UNTER dem Verlauf —
                // Standard = dunkles Eigenmuster (Void-Navy), Nutzer-Foto mit
                // 55-%-Scrim wenn in den Einstellungen gewählt (ChatWallpaperPrefs).
                // Datum-Chip: Heute/Gestern-Schlüssel je Composition
                // (Composable-Scope, NICHT im LazyListScope — remember wäre dort
                // unzulässig); Tageswechsel-Regeln rein JVM-getestet (ChatDateRules).
                var todayKey by remember { mutableStateOf(ChatDateRules.dayKey(System.currentTimeMillis())) }
                // Tageswechsel zur Laufzeit (Chip zeigt ab Mitternacht wieder Heute)
                LaunchedEffect(Unit) {
                    while (true) {
                        kotlinx.coroutines.delay(60_000L)
                        todayKey = ChatDateRules.dayKey(System.currentTimeMillis())
                    }
                }
                val yesterdayKey = remember {
                    ChatDateRules.dayKey(java.time.LocalDate.now().minusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli())
                }
                // Derselbe Boden-Träger NUR im Suchzustand — die Suchleiste
                // steht (Composer weg), die Verlaufs-Timeline lebt darunter
                // und endete sonst hart in der Gesture-Säule. Ohne Suchzustand
                // trägt die ChatInputBar die Säule — NO-DOPPEL je Zustand.
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .then(
                            if (searchOpen) {
                                Modifier.padding(
                                    bottom = WindowFoldRules.searchFloorPadding(),
                                )
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    // key(wallpaperTick) — ein Wallpaper-Wechsel baut die
                    // Unterlage frisch (Prefs sind kein Snapshot-State).
                    key(wallpaperTick) {
                        ChatWallpaper(modifier = Modifier.fillMaxSize())
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        // PH-FIX-CHAT-A (F2): horizontaler Außenabstand auf die LISTE
                        // gelegt — 12 dp hier + 8 dp Zeilen-Padding der MessageBubble
                        // (ChatWidgets) = 20 dp Text↔Bildschirmrand (vorher 16 dp mit
                        // zugleich enger Zeilenbreite: „randnah + gequetscht“).
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                    ) {
                        if (conversation.isEmpty()) {
                            item {
                                Text(
                                    // Leerzustand als
                                    // Ressource (DE/EN) statt deutschem
                                    // Literal — aufgelöst agentenweise.
                                    stringResource(
                                        R.string.chat_empty_first_message,
                                        agent.name,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = FlipsiColors.TextSecondary,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                        // Je Nachricht EIN Item — der Datum-Chip
                        // (Tageswechsel) rendert ÜBER der Bubble desselben
                        // Items (kein separater lazy-Schlüssel, kein Doppelslot).
                        itemsIndexed(conversation, key = { _, m -> m.id }) { index, message ->
                            val prevDate = if (index > 0) conversation[index - 1].date else null
                            if (ChatDateRules.chipVisible(prevDate, message.date)) {
                                // Datum-Chip folgt der App-/System-
                                // sprache („Heute/Today/Oggi“, Datum je Sprache).
                                ChatDateRules.dayLabel(
                                    message.date,
                                    todayKey,
                                    yesterdayKey,
                                    locale = java.util.Locale.getDefault(),
                                )?.let { label ->
                                    ChatDateChip(label = label)
                                }
                            }
                            // Anruf-Einträge rendern STATT der
                            // Text-Bubble — beendete Anrufe als „Anruf (2:41)“-
                            // Ereignis-Pill, verpasste als tappbare Systemzeile
                            // (Antwort-Fokus, s. CallMissedRow-KDoc).
                            val callInfo = message.call
                            if (callInfo != null && !callInfo.missed) {
                                CallHistoryBubble(info = callInfo, time = message.time)
                            } else if (callInfo != null &&
                                callInfo.direction == CallRules.CALL_DIRECTION_OUTGOING
                            ) {
                                // Ausgehend + nicht angenommen — ehrliche
                                // Pill (KEIN „Zum Antworten tippen“: der Anruf
                                // ging VON hier aus, die Zeile verspricht keinen
                                // Chat-Rückweg). Richtung lebt im Eintrag
                                // (ChatCallInfo.direction = 'outgoing').
                                CallHistoryBubble(info = callInfo, time = message.time)
                            } else if (callInfo != null) {
                                // Entwurf je Locale (Ressource statt
                                // Literal — stringResource im Item-Scope, der Click-
                                // Lambda reicht nur den gelesenen Wert weiter).
                                val callbackDraft = stringResource(R.string.call_missed_callback_draft)
                                CallMissedRow(
                                    time = message.time,
                                    onCallBack = {
                                        // Sichtbares Ergebnis (AKTIONEN-MIT-
                                        // ERGEBNIS): Composer-Fokus + Antwort-
                                        // Entwurf, NICHTS geht ohne Nutzer raus.
                                        // (Ein echter Rückruf läuft später über
                                        // eine eigene Outgoing-Route.) Der
                                        // offene Suchmodus ist
                                        // ZUERST zu schließen — sonst ist der
                                        // Composer aus der Composition und der
                                        // Entwurf bliebe unsichtbar; der Fokus
                                        // folgt post-composition via
                                        // missedFocusPending.
                                        if (searchOpen) searchOpen = false
                                        missedFocusPending = true
                                        if (inputText.isBlank()) {
                                            onInputChange(callbackDraft)
                                        }
                                    },
                                )
                            } else {
                            MessageBubble(
                            message = message,
                            // Label-Spalte (Agenten-Name +
                            // KI-Badge) neben der Bubble entfällt — die Kenn-
                            // zeichnung lebt in der Meta-Fußzeile (ChatWidgets).
                            // PH2-T10: Zustell-/Lese-Chips je EIGENER Nachricht.
                            status = if (!message.fromAgent) statusOfMessage(message) else null,
                            // Demo-Eintrag (blank agentId) → KEIN
                            // Chip — '✓ Gesendet' wäre gelogen, es geht nichts raus.
                            showStatusChip = agent.agentId.isNotBlank(),
                            // PH2-T11: 'Antwort nach X s' je Agenten-Antwort.
                            replyAfterMs = if (message.fromAgent) elapsedMsByMessageId(message.id) else null,
                            // MEDIA-T1: Upload-Fortschritt eigener Medien-Bubbles
                            // (x/y Chunks, ✓ beim Agenten-Ack aller Chunks).
                            mediaUpload = message.media?.let { uploadOfMedia(it.mediaId) },
                            // W4-B (Zitieren): Longpress → Antwort-Verweis als Werte-
                            // Snapshot (ChatQuote). senderName nur beim echten Agenten
                            // (Demo-Eintrag blank agentId → Label „KI“ im Strip).
                            onReply = {
                                onSetReply(
                                    ChatQuote(
                                        fromAgent = message.fromAgent,
                                        senderName = if (message.fromAgent && agent.agentId.isNotBlank()) agent.name else "",
                                        text = message.text,
                                    )
                                )
                            },
                            // W4-B (Swipe-to-Reply): Reduced-Pass-Faser der
                            // Geste-Rücklauf-Stelle (Settle je Anim-Scala).
                            chatReducedMotion = reducedMotion,
                            // W4-B (Chat-Suche): Sprung-Highlight (Ember-Rand ~1,6 s).
                            searchHighlight = searchHighlightId == message.id,
                            // Speaking-Chip — diese Agenten-Bubble
                            // wird gerade vorgelesen; Tap = Stopp (ganze Queue).
                            speaking = message.id in speakingIds,
                            onStopSpeaking = { ChatSpeechSpeaker.stopAll() },
                            // Holen-Verband eingehender Medien.
                            onDownloadMedia = onDownloadMedia,
                            // Avatar der Agenten-TTS-Bubble aus
                            // dem AgentAvatarStore (deterministisch ohne Foto).
                            agentAvatar = if (message.fromAgent) {
                                { AgentAvatar(agentId = agent.agentId, name = agent.name, diameter = 26.dp) }
                            } else {
                                null
                            },
                            )
                            }  // Ende Anruf-/Text-Bubble-Zweig
                        }
                    }
                }
            }
            // Antwort-Strip + Composer + Trenner
            // gehören zur Chat-Szene — IM Suchmodus WEG (die Fläche gehört der
            // Suche), beim Schließen (✕/Back/Treffer-Sprung) SOFORT UND VOLL
            // zurück. Der getippte Draft lebt in `inputText` (ChatScreen-State,
            // rememberSaveable) und überlebt die Modus-Wechsel unberührt.
            // (Zitat-Verband: der Strip hängt an replyQuote und gehört in den
            // Chat-Zweig — das Mediathek-Overlay zeigt ihn nicht.)
            if (!searchOpen) {
            replyQuote?.let { quote ->
                ReplyQuoteStrip(quote = quote, onCancel = onDismissReply)
            }
            HorizontalDivider(color = FlipsiColors.LineStrong)
            // ── Aufnahme-Fahne ÜBER der Composer-Zeile (WA-Muster) ────────────
            // roter Laufzeit-Punkt + mm:ss + „‹ Wischen zum Abbrechen"; beim
            // Wisch-Abbruch rot, der X-Knopf bricht hart ab (onVoiceCancel).
            // Steht für BEIDE Aufnahme-Spuren: Hold-Geste (P30b) und die
            // Tap-Fallback-Sessionen (B1) — recording = voiceRecording.
            VoiceRecordingFahne(
                recording = voiceRecording,
                cancelling = voiceHoldCancelling,
                onCancel = onVoiceCancel,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            // W4-01 (App-Lane A, W4-01a): IME-Verband — NUR die InputBar trägt
            // imePadding()+navigationBarsPadding(); der Header (Agent-Name/
            // FP-Button) und die Divider/Banner leben oberhalb und werden von
            // der Tastatur NIEMALS verdrängt (Contract §343 (2), verbatim:
            // „Header/Fingerprint-Zeile fix OBEN (AUSSERHALB jeder ime-
            // gepolsterten Column), Nachrichten-Liste weight(1f), nur InputBar
            // bekommt imePadding()+navigationBarsPadding()"). Die Liste selbst
            // bekommt KEIN imePadding (Content-Ende bleibt beim Scrollen
            // sichtbar, weight(1f) schweigt sie unterm adjustResize-Fenster).
            // Grundstand edge-to-edge = 0 Treffer (Manifest-Kommentar) → beide
            // Insets liefern heute 0 dp und werden mit späterem edge-to-edge
            // wirksam (keine Doppelpolster-Risiken in beiden Modi).
            // Emulator-Prüfung: Tastatur auf → Header sichtbar, InputBar über
            // Tastatur, XML-Dump des offen-Tastatur-Stands.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding(),
            ) {
                ChatInputBar(
                    value = inputText,
                    onValueChange = onInputChange,
                    onSend = onSend,
                    onAttach = onAttach,
                    voiceRecording = voiceRecording,
                    onVoiceToggle = onVoiceToggle,
                    // Hold-to-Record-Verband am runden Knopf + Fahne.
                    onVoiceHoldStart = onVoiceHoldStart,
                    onVoiceHoldEnd = onVoiceHoldEnd,
                    onVoiceHoldCancelState = onVoiceHoldCancelState,
                    // Modell-Chip (LIVE-Anzeige) — Tap öffnet
                    // dasselbe Modell & Denken-Sheet wie der ⋮-Punkt.
                    modelChipLabel = modelChipLabel,
                    onModelChip = { composerPickerOpen = true },
                    // Fokus-Griff (Verpasst-Anruf-Zeile → Composer).
                    inputFocusRequester = missedCallFocus,
                )
            }
            } // Ende „!searchOpen" (Composer-Verband des Suchmodus)
            // Der Modell-/Denken-Picker lebt im ⋮-Menü („Modell & Denken")
            // — das Sheet bleibt
            // VERBANDS-gleich (Pro-Agent-Prefs, Vorlesen-Regler), nur der
            // Offen-Sprung kam vom Chip → zum Menüpunkt.
        }
        if (composerPickerOpen) {
            ChatModelSheet(
                agentId = agent.agentId,
                currentModel = composerModel,
                currentEffort = composerEffort,
                onPickModel = { picked ->
                    // Speichern-Pfad — Fokus VOR dem Schließen räumen
                    // (der Klick schließt das Sheet selbst, onDismissRequest
                    // feuert in diesem Weg nicht).
                    focusManager.clearFocus()
                    composerModel = picked
                    composerPickerOpen = false
                },
                onPickEffort = { level ->
                    composerEffort = level
                },
                // Abbruch-Pfad — Fokus ebenfalls explizit räumen.
                onDismiss = {
                    focusManager.clearFocus()
                    composerPickerOpen = false
                },
                // Vorlesen-Regler — Persistenz passiert im Sheet
                // (ChatSpeechPrefs), der Spiegel hält die Antwort des Chats.
                currentReadAloud = composerReadAloud,
                onToggleReadAloud = { enabled -> composerReadAloud = enabled },
                // Wählbare Modell-Liste — NUR der vom
                // Gateway/Adapter gelieferte Katalog dieses Agenten.
                gatewayModels = agentModelsLive[agent.agentId],
                // Gateway-Stand ANZEIGEN (Aktiv-Zeile) + als
                // Slider-Suggestion, solange der Nutzer keine App-Auswahl hat
                // (die App-Auswahl gewinnt weiterhin).
                gatewayCurrent = gatewayModelCurrent[agent.agentId],
                gatewayEffort = gatewayModelEffort[agent.agentId],
            )
        }
        // „Unterstützen“-Sheet am Herz-Tap (direkt im Chat, play-only —
        // GitHub ohne Billing-Route hat weder Herz noch Sheet).
        if (supporterSheetOpen && BuildConfig.EDITION_PLAY) {
            ChatSupporterSheet(
                activity = com.hermesandroid.bridge.i18n.AppLanguage.LocalAppActivity.current,
                onDismiss = { supporterSheetOpen = false },
            )
        }
        // ── Sheets + Lösch-Bestätigung des ⋮-Chat-Menüs ────────────────────────
        if (agentSheetOpen) {
            ModalBottomSheet(
                onDismissRequest = {
                    agentSheetOpen = false
                    sheetPictureError = false
                },
                containerColor = FlipsiColors.Panel,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        stringResource(R.string.chat_menu_view_agent),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = FlipsiColors.TextPrimary,
                    )
                    Spacer(Modifier.height(16.dp))
                    AgentAvatar(
                        agentId = agent.agentId,
                        name = agent.name,
                        diameter = 96.dp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "${stringResource(R.string.agent_sheet_name_label)}: ${agent.name}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = FlipsiColors.TextPrimary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (agent.online) "Online" else "Offline",
                        style = MaterialTheme.typography.bodySmall,
                        color = FlipsiColors.TextSecondary,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.agent_sheet_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = FlipsiColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (agent.agentId.isNotBlank()) {
                            // Profilbild ändern → Galerie-Pick
                            // → AgentAvatarStore (app-privat JPEG-Kopie).
                            TextButton(onClick = {
                                sheetPictureError = false
                                avatarPicker.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        androidx.activity.result.contract.ActivityResultContracts
                                            .PickVisualMedia.ImageOnly,
                                    ),
                                )
                            }) {
                                Text(
                                    stringResource(R.string.agent_avatar_change),
                                    color = FlipsiColors.Ember,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (hasAvatarPicture) {
                            TextButton(onClick = {
                                AgentAvatarStore.clearAvatar(compositionContext, agent.agentId)
                                sheetPictureError = false
                            }) { Text(stringResource(R.string.agent_avatar_remove), color = FlipsiColors.TextPrimary) }
                        }
                    }
                    if (sheetPictureError) {
                        Text(
                            stringResource(R.string.agent_avatar_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = FlipsiColors.SignalRedText,
                        )
                    }
                }
            }
        }
        if (designSheetOpen) {
            ModalBottomSheet(
                onDismissRequest = { designSheetOpen = false },
                containerColor = FlipsiColors.Panel,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                    Text(
                        stringResource(R.string.design_sheet_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = FlipsiColors.TextPrimary,
                    )
                    Spacer(Modifier.height(8.dp))
                    // Zustands-Zeile liest den Prefs-Stand je Composition — die
                    // Wahl wirkt beim nächsten Rendern (ChatWallpaper liest selbst).
                    // Der Tick liest im Scope mit und abonniert damit die Wahl.
                    val wallpaperSet = remember(wallpaperTick) {
                        ChatWallpaperPrefs.wallpaperPath(compositionContext).isNotBlank()
                    }
                    Text(
                        if (wallpaperSet) stringResource(R.string.design_sheet_state_photo)
                        else stringResource(R.string.design_sheet_state_default),
                        style = MaterialTheme.typography.bodySmall,
                        color = FlipsiColors.TextSecondary,
                    )
                    Spacer(Modifier.height(12.dp))
                    FilterChipFlipsi(
                        label = stringResource(R.string.design_wallpaper_standard),
                        active = !wallpaperSet,
                        onClick = {
                            // Kopie + Prefs-Eintrag räumen — ein einmal gesetzter
                            // URI-Alt-Stand wird ohnehin nie mehr wiederverwendet.
                            ChatWallpaperPrefs.clearWallpaper(compositionContext)
                            wallpaperTick++
                        },
                    )
                    Spacer(Modifier.height(6.dp))
                    FilterChipFlipsi(
                        label = stringResource(R.string.design_wallpaper_photo),
                        active = wallpaperSet,
                        onClick = {
                            wallpaperPicker.launch(
                                androidx.activity.result.PickVisualMediaRequest(
                                    androidx.activity.result.contract.ActivityResultContracts
                                        .PickVisualMedia.ImageOnly,
                                ),
                            )
                        },
                    )
                }
            }
        }
        if (confirmDeleteChat) {
            AlertDialog(
                onDismissRequest = { confirmDeleteChat = false },
                title = { Text(stringResource(R.string.chat_delete_title)) },
                text = { Text(stringResource(R.string.chat_delete_text)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDeleteChat = false
                        onClearHistory()
                    }) {
                        Text(
                            stringResource(R.string.chat_delete_confirm),
                            color = FlipsiColors.SignalRedText,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDeleteChat = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                },
                containerColor = FlipsiColors.PanelElev,
            )
        }
    }
}

/**
 * Kopf der Conversation (WA-Format): dynamisches Profilbild je Agent
 * (AgentAvatarStore — Tap = „Agent ansehen“) + Agent-Name + ⋮-Chat-Menü
 * (Agent ansehen/Chatdesign/Modell
 * & Denken/Mediathek öffnen/Chat löschen). Menü dynamisch je Agent, KEINE
 * hartcodierten Namen.
 * Kein Online-Text im Kopf — der Status hängt als Dot
 * am Avatar-Fuß (AgentStatusDot; dasselbe Composable wie Dashboard/
 * Agenten-Liste).
 * PH2-T10 (F2-S3): arbeitet der Agent gerade (chat.activity working=true),
 * zeigt der Kopf einen kleinen Spinner + 'arbeitet … (mm:ss)' — die Zeit
 * läuft sekündlich ab started_at (Empfang beim Agenten) hoch.
 * W4-B (Chat-Suche): Magnifier-Knopf am Chat-Kopf → Suchleiste + Treffer-
 * Liste + Sprung-Anker (ChatSearchRules/ConversationBody); der Knopf toggelt
 * (Suchleiste offen = Schließen-Semantik, A11y je Zustand). Der FP-Abgleich
 * lebt als Eintrag im ⋮-Menü (KEIN DOPPEL); der Header bleibt als
 * Kontext-Zeile (wer der Chat ist).
 * Im Mediathek-Modus ruht die Verlaufssuche (Suchleiste lebt nur im
 * Chat-Zweig) → der Magnifier entfällt dort.
 */
@Composable
private fun ConversationHeader(
    agent: ChatAgent,
    working: RelayClient.AgentActivity?,
    onBack: () -> Unit,
    onFpCheck: () -> Unit,
    // W4-B (Chat-Suche): Magnifier-Toggle (offen/geschlossen wird oben im
    // ConversationBody gehalten — der Kopf reicht nur den Knopf durch).
    searchOpen: Boolean = false,
    onSearchToggle: () -> Unit = {},
    // Herz-Knopf = Support/IAP-Dialog (2,99-Perk, kein Zwang).
    onSupport: () -> Unit = {},
    // Verlaufssuche nur im Chat-Zweig anbieten (Mediathek-
    // Overlay = kein Blind-Tap auf die versteckte Leiste).
    showSearchButton: Boolean = true,
    // ⋮-Menü-Aktionen — dynamisch je Agent.
    onMenuAgent: () -> Unit = {},
    onMenuDesign: () -> Unit = {},
    onMenuModel: () -> Unit = {},
    onMenuMediathek: () -> Unit = {},
    onMenuDelete: () -> Unit = {},
    // Anruf-Knopf (WA-Muster, rechts neben ⋮) — der Bindungs-Layer
    // prüft agentId; Demo-Zeilen rendern bewusst OHNE Knopf (s. Raster unten).
    onCall: () -> Unit = {},
) {
    // Je Agent eigener Menü-Zustand (Agent-Wechsel schließt das Menü; kein
    // saveable — Rotation kehrt zu, Menü zu = natürlicher Grundstand).
    var menuOpen by remember(agent.id) { mutableStateOf(false) }
    // mm:ss seit started_at — je Sekunde neu gerechnet (nur bei working).
    // PH-FIX-CHAT-A (F5): 10-Minuten-Deckel statt while(true)-Ewigzähler —
    // working=false kommt in drei Live-Situationen nie an (PIPELINE-BUGS
    // BUG 3: E2E-Verwurfs-Pfad, Agent-Tod ohne Close-Erkennung, App-WS-Tod
    // mittendrin), der Spinner blieb endlos stehen. Der Ticker bricht bei
    // Timeout ab; die Räumung des Flow-Zustands bei Disconnect übernimmt
    // RelayClient (working-States + Agents offline).
    var elapsedSec by remember(working) { mutableStateOf(0L) }
    var timedOut by remember(working) { mutableStateOf(false) }
    LaunchedEffect(working) {
        if (working != null && working.working) {
            while (true) {
                val now = System.currentTimeMillis()
                if (WorkingStatusRules.timedOut(working.startedAt, now)) {
                    timedOut = true
                    break
                }
                elapsedSec = ((now - working.startedAt) / 1000L)
                    .coerceAtLeast(0L)
                delay(1_000L)
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.chat_list_back_a11y),
                tint = FlipsiColors.TextPrimary,
            )
        }
        // Dynamisches Profilbild — eigenes Foto oder deterministische
        // Farbe + Initial (AgentAvatarStore, derselbe Store wie
        // Bubble/Agenten-Tab). Tap öffnet „Agent ansehen“ (Header-Tap ↔
        // Sheet, WA-Muster); A11y-Beschilderung über contentDescription.
        // Tap-Ziel 48 dp — 38-dp-Avatar sitzt zentriert in einer
        // 48-dp-Wrapper-Box (der Tap erfasst den Ring, nicht nur das Bild).
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(50))
                .clickable(onClick = onMenuAgent),
            contentAlignment = Alignment.Center,
        ) {
            AgentAvatar(
                agentId = agent.agentId,
                name = agent.name,
                diameter = 38.dp,
                description = stringResource(R.string.agent_avatar_a11y),
            )
            // Der Online-Status lebt als Dot am Avatar-Fuß —
            // derselbe AgentStatusDot wie Agenten-Liste/Dashboard, der 2dp-
            // Void-Ring begrenzt sauber (kein randloser Einstich ins Bild).
            // 4dp-Rand: der 10dp-Dot bleibt komplett innerhalb des 48dp-
            // Rund-Clips (kein Crescent-Cut); nur der unsichtbare Void-Ring-
            // Tipp liegt an der Clip-Grenze (Void auf Void — kein sichtbarer
            // Schnitt).
            AgentStatusDot(
                online = agent.online,
                ringColor = FlipsiColors.Void,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 4.dp, bottom = 4.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        // Der Titel-Text ist bewusst gewichtet — der ungewichtete Titel
        // fraß die Zeilenbreite, das ⋮ (letztes Row-Kind) bekam bei
        // schmalen Flächen ~0 px = unsichtbar (Such-/Mediathek-Modus:
        // FP ruht → ⋮ OK).
        // Fix: Titel+Status in einer WEIGHT-Zeile (fill = true) mit Ellipsis —
        // sie schrumpfen und die Aktionen (Suche/Herz/FP/⋮) bleiben sichtbar.
        // Keine Online-TEXT-Zeile — der Status lebt allein als Dot am
        // Avatar-Fuß. Der
        // Name steht allein in der Gewicht-Zeile (P32-Fix bleibt: kein Loch,
        // Aktionen rechts bleiben sichtbar).
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                agent.name,
                style = MaterialTheme.typography.titleMedium,
                color = FlipsiColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // PH2-T10 (F2-S3): Arbeitsstatus live im Kopf (Spinner + mm:ss).
        // PH-FIX-CHAT-A (F5): nach dem 10-Minuten-Deckel kein Spinner mehr.
        if (working != null && working.working && !timedOut) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = FlipsiColors.Ember,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "arbeitet … (${formatElapsed(elapsedSec)})",
                style = MaterialTheme.typography.labelSmall,
                color = FlipsiColors.Ember,
            )
        }
        // Der FP-Abgleich-Button lebt NICHT in der
        // Kopf-Zeile — er ist Eintrag im ⋮-Menü (derselbe onFpCheck-Callback,
        // sendet 'FP-ABGLEICH: <hex>' als verschlüsselte Nachricht; Agent
        // antwortet automatisch ✓ gleich / ✗ ABWEICHUNG als rot-Banner).
        // KEIN-DOPPEL: der alte Kopf-Button ist ENTFERNT (nicht nur versteckt);
        // damit stirbt auch die P32-Clip-Quelle (FP-Feld am schmalen Kopf)
        // samt der headerNarrow-Kompakt-Variante.
        // Magnifier nur im Chat-Zweig anbieten —
        // im Mediathek-Overlay lebt die Suchleiste nicht (kein Blind-Tap);
        // A11y-Label je Zustand (nie nur Farbe).
        if (showSearchButton) {
            IconButton(onClick = onSearchToggle) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = stringResource(
                        if (searchOpen) R.string.chat_search_close_a11y else R.string.chat_search_open_a11y,
                    ),
                    tint = FlipsiColors.TextPrimary,
                )
            }
        }
        // Herz = Unterstützer-Knopf (IAP, unaufdringlich), play-only — die
        // GitHub-Edition kennt KEINE Supporter-Route (Play-Billing), das
        // Herz entfällt dort vollständig; play öffnet DIREKT das
        // Unterstützen-Sheet statt Umweg Einstellungen.
        if (BuildConfig.EDITION_PLAY) {
            IconButton(onClick = onSupport) {
                Icon(
                    Icons.Filled.Favorite,
                    contentDescription = stringResource(R.string.support_a11y),
                    tint = FlipsiColors.TextPrimary,
                )
            }
        }

        // Anruf-Knopf im WA-Raster (kleiner Telefon-Button rechts oben,
        // neben ⋮) — SIR ruft den Agenten DIREKT aus der App an
        // (RelayClient.startOutboundCall → call_request.enc). Demo-Zeilen
        // (leere agent_id) bekommen bewusst keinen Knopf — nichts, woran man
        // klingeln kann.
        if (agent.agentId.isNotBlank()) {
            IconButton(onClick = onCall) {
                Icon(
                    painterResource(R.drawable.ic_call),
                    contentDescription = stringResource(
                        R.string.call_button_a11y, agent.name,
                    ),
                    tint = FlipsiColors.TextPrimary,
                )
            }
        }
        // ⋮-Chat-Menü im Header (WA-Muster) — die 4 Punkte (Agent ansehen,
        // Chatdesign, Mediathek öffnen, Chat löschen) plus „Modell & Denken“
        // (der Picker wohnt hier statt an den Composer-Chips, kein
        // Feature-Verlust). Dropdown dynamisch je Agent, KEINE hartcodierten
        // Namen.
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(
                    Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.chat_menu_a11y),
                    tint = FlipsiColors.TextPrimary,
                )
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_menu_view_agent)) },
                    onClick = {
                        menuOpen = false
                        onMenuAgent()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_menu_design)) },
                    onClick = {
                        menuOpen = false
                        onMenuDesign()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_menu_model)) },
                    onClick = {
                        menuOpen = false
                        onMenuModel()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_menu_mediathek)) },
                    onClick = {
                        menuOpen = false
                        onMenuMediathek()
                    },
                )
                // „FP-Abgleich“ im ⋮-Menü, letzter Eintrag vor der
                // destruktiven Aktion (sicheres Ende).
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_menu_fp)) },
                    onClick = {
                        menuOpen = false
                        onFpCheck()
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(R.string.chat_menu_delete),
                            color = FlipsiColors.SignalRedText,
                        )
                    },
                    onClick = {
                        menuOpen = false
                        onMenuDelete()
                    },
                )
            }
        }
    }
}

/** Sekunden als 'mm:ss' (z. B. 83 → '01:23'); >1 h bleibt stundenfrei ehrlich lang. */
private fun formatElapsed(totalSeconds: Long): String {
    val minutes = (totalSeconds / 60).toInt()
    val seconds = (totalSeconds % 60).toInt()
    return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
}

/**
 * PH2-FIX (E2E P1): dismissbare Fehler-Banner-Zeile unter dem Conversation-
 * Kopf. Send-Fehler (429/Netz) aus dem RelayClient-Result waren vorher nur
 * im BridgeStatus-Status — auf der Chat-Route rendert den kein Composable,
 * der Fehler blieb unsichtbar (E2E-Fund e2e-d). Gleiche Farben-Sprache wie
 * der Rest der App: rotes Signal-Paar aus BridgeTheme (Hintergrund abge-
 * dunkelt, Text in der lesestarken Variante — A11y: nie nur Farbe, der
 * Fehlertext selbst bleibt lesbar). null = kein Banner.
 */
@Composable
private fun SendErrorBanner(message: String?, onDismiss: () -> Unit) {
    if (message == null) {
        return
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(color = FlipsiColors.SignalRed.copy(alpha = 0.16f))
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = FlipsiColors.SignalRedText,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.chat_error_close_a11y),
                tint = FlipsiColors.SignalRedText,
            )
        }
    }
}

/**
 * Statuszeile des VERDECKTEN FP-Abgleichs unter dem Chat-Kopf —
 * bestanden (grün) oder Abweichung (rot, zusätzlich zum e2eBanner). Das
 * Abgleich-Ergebnis lebt im Kontrollframe-Verband (chat.fp_check(.enc)) und
 * erscheint bewusst NIEMALS als Chat-Bubble (keine Persist, kein Verlauf, keine
 * Notification — RelayClient.handleChatFpCheckResult). null = keine Zeile.
 */
@Composable
private fun FpCheckNotice(result: RelayClient.FpCheckResult?, onDismiss: () -> Unit) {
    if (result == null) {
        return
    }
    val tint = if (result.ok) FlipsiColors.SignalGreen else FlipsiColors.SignalRed
    val text = stringResource(
        if (result.ok) R.string.chat_fp_check_ok else R.string.chat_fp_check_failed,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(color = tint.copy(alpha = 0.16f))
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (result.ok) FlipsiColors.TextPrimary else FlipsiColors.SignalRedText,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.chat_error_close_a11y),
                tint = if (result.ok) tint else FlipsiColors.SignalRedText,
            )
        }
    }
}

// ── Medienart → String-Ressource ─────────────────────────────────────────────
// Kein sampleAgents()/sampleMessages() — keine erfundenen Chats mehr;
// eine leere Liste zeigt den ehrlichen Leerzustand.

/**
 * Media-Art → String-Ressource (DE/EN) für Bubble-Platzhalter
 * („[Datei] name (Größe)“). UI-Spiegel von MediaProtocol.kindLabel — jenes
 * bleibt als stabile Protokoll-/Test-Kennung bestehen.
 */
internal fun mediaKindRes(kind: String): Int = when (kind) {
    "image" -> R.string.media_kind_image
    "video" -> R.string.media_kind_video
    "voice" -> R.string.media_voice_title
    else -> R.string.media_kind_file
}

/** Aktuelle Uhrzeit als Anzeige-Zeitstempel „HH:mm“. */
private fun nowTime(): String = SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date())

/**
 * SIRS-02: Id-Basis restaurierter (persistierter) Nachrichten — liegt ÜBER dem
 * lokalen Zähler, damit (a) LazyColumn-Keys nie mit Live-Nachrichten kollidieren
 * und (b) restaurierte Einträge keine 'Antwort nach X s'-Zeilen erfinden
 * (elapsed_ms wird nur beim Live-Empfang an die msg_id gebunden,
 * PH-FIX-CHAT-A (F1); restaurierte IDs liegen außerhalb dieser Map → null).
 */
private const val RESTORED_ID_BASE = 2_000_000_000L

/** PH2-MERGE: Relay-Zeitstempel (Unix-Millisekunden) als „HH:mm“. */
private fun formatTimestamp(ts: Long): String =
    SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date(ts))

/**
 * Dedupe-Text von Verlaufs-Einträgen — Call-Einträge tragen
 * KEINEN Anzeige-Text (leer), der Restore-/Merge-Schlüssel baut sich statt-
 * dessen aus den Call-Feldern (Richtung/Verpasst/Dauer): zwei Anrufe der-
 * selben Minute (z. B. verpasst + sofortiger zweiter Versuch) wären sonst
 * Schlüssel-Zwillinge und der Restore-Merge fände einen Weg. Beide Overloads
 * spiegeln Platte ([ChatHistoryStore.CallInfo]) und UI ([ChatCallInfo]) —
 * die Schlüssel-Teile sind identisch formatiert.
 */
private fun callDedupeText(text: String, call: ChatHistoryStore.CallInfo?): String =
    call?.let { "call\u0000${it.direction}\u0000${it.missed}\u0000${it.durationSec}" } ?: text

/** UI-Spiegel von [callDedupeText] (Live-Bubbles im Restore-Merge). */
private fun callDedupeText(text: String, call: ChatCallInfo?): String =
    call?.let { "call\u0000${it.direction}\u0000${it.missed}\u0000${it.durationSec}" } ?: text

/**
 * Saver für die local_id → msg_id-Zuordnung — flache Pair-Liste
 * [localId, msgId, …], damit die Zustell-Chips die Rotation überleben
 * und nicht auf '✓ Gesendet' herabgestuft werden.
 */
val MsgIdByLocalIdSaver = listSaver<Map<Long, String>, Any>(
    save = { map -> map.entries.sortedBy { it.key }.flatMap { listOf(it.key, it.value) } },
    restore = { flat ->
        flat.chunked(2).associate { (localId, msgId) -> (localId as Long) to (msgId as String) }
    },
)

/**
 * Saver für die fehlgeschlagenen local_ids — derselbe Rotations-Schutz
 * wie bei MsgIdByLocalIdSaver (sonst zeigt der Chip nach dem Drehen
 * wieder '✓ Gesendet', obwohl der Send scheiterte).
 */
val FailedLocalIdsSaver = listSaver<Set<Long>, Any>(
    save = { ids -> ids.sorted() },
    restore = { flat -> flat.map { it as Long }.toSet() },
)

/**
 * PH-FIX-CHAT-A (F1/J1): Saver für die konsumierten Event-Schlüssel —
 * flache String-Liste, damit die Übernahme-Markierung eine Rotation
 * überlebt (chatEvents dreht sich im StateFlow weiter).
 */
val ConsumedEventKeysSaver = listSaver<List<String>, Any>(
    save = { keys -> keys.toList() },
    restore = { flat -> flat.map { it as String } },
)

/**
 * PH-FIX-CHAT-A (F1): Obergrenze der konsumierten Event-Schlüssel —
 * deckungsgleich mit dem Empfangs-Puffer des RelayClient (200): ältere
 * Events sind aus chatEvents ohnehin evicted und können nicht mehr
 * eintreffen; die Schlüsselliste wächst dadurch nicht ungebunden.
 */
private const val MAX_CONSUMED_EVENT_KEYS = 200

/**
 * PH-FIX-CHAT-A (F1): Saver für die msg_id → elapsed_ms-Zuordnung — flache
 * Pair-Liste wie bei MsgIdByLocalIdSaver, damit die 'Antwort nach X s'-Zeilen
 * der Agenten-Antworten eine Rotation überleben.
 */
val ElapsedMsByMsgIdSaver = listSaver<Map<Long, Long>, Any>(
    save = { map -> map.entries.sortedBy { it.key }.flatMap { listOf(it.key, it.value) } },
    restore = { flat ->
        flat.chunked(2).associate { (id, ms) -> (id as Long) to (ms as Long) }
    },
)

/**
 * W4-FIX-JAG2 (C1): Saver für den Chip-Snapshot der restaurierten
 * Disk-Einträge (restored_id → status) — flache Pair-Liste wie bei
 * MsgIdByLocalIdSaver, damit die restaurierten Chips eine Rotation
 * überleben (vorher: `remember` → Map leer beim Drehen, Chip downgraded).
 */
val RestoredStatusSaver = listSaver<Map<Long, String>, Any>(
    save = { map -> map.entries.sortedBy { it.key }.flatMap { listOf(it.key, it.value) } },
    restore = { flat ->
        flat.chunked(2).associate { (id, status) -> (id as Long) to (status as String) }
    },
)

/**
 * Saver der Send-Fehler-Map (agentId → Meldung) —
 * derselbe Rotations-Schutz wie die Nachbarschaft (MsgIdByLocalIdSaver/
 * RestoredStatusSaver): der ✕-Chip (failedLocalIds) überlebte das Drehen,
 * der Fehlertext im Banner nicht. Flache Pair-Liste [agentId, text, …].
 */
val SendErrorsSaver = listSaver<Map<String, String>, Any>(
    save = { map -> map.entries.sortedBy { it.key }.flatMap { listOf<Any>(it.key, it.value) } },
    restore = { flat ->
        flat.chunked(2).associate { pair ->
            // getOrNull: ein beschädigtes/abgeschnittenes Bundle fällt ehrlich
            // leer (kein Index-Wurf am unvollständigen Schlusen-Paar).
            (pair.getOrNull(0) as? String).orEmpty() to
                (pair.getOrNull(1) as? String).orEmpty()
        }
    },
)

/**
 * Saver des Antwort-Verweises — flache Feld-Liste
 * [fromAgent, senderName, text]; leer = kein Zitier-Modus. Die Wahl folgt der
 * saveable Conversation (Rotation erhält den Modus; Wechsel/Löschen räumen
 * hart, wie bisher).
 */
val ChatQuoteSaver = listSaver<ChatQuote?, Any>(
    save = { quote ->
        quote?.let { listOf<Any>(it.fromAgent, it.senderName, it.text) } ?: emptyList()
    },
    restore = { flat ->
        if (flat.isEmpty()) null
        else ChatQuote(
            fromAgent = flat[0] == true,
            senderName = (flat.getOrNull(1) as? String).orEmpty(),
            text = (flat.getOrNull(2) as? String).orEmpty(),
        )
    },
)

/**
 * Saver des globalen Sprung-Ankers — flach [agentId, localId,
 * msgId] (msgId null → ""-Slot: eine echte Broker-msg_id ist nie leer).
 * Der offene Anker überlebt die Rotation; unauflösbare Reste konsumiert der
 * Resolver-Effekt weiterhin erst nach der Landung.
 */
val JumpAnchorSaver = listSaver<GlobalSearchRules.JumpAnchor?, Any>(
    save = { anchor ->
        anchor?.let { listOf<Any>(it.agentId, it.localId, it.msgId ?: "") } ?: emptyList()
    },
    restore = { flat ->
        if (flat.size < 3) null
        else GlobalSearchRules.JumpAnchor(
            agentId = (flat[0] as? String).orEmpty(),
            localId = (flat[1] as? Long) ?: 0L,
            msgId = (flat[2] as? String)?.takeIf(String::isNotBlank),
        )
    },
)

/** Eine Reihen-Zelle der Agenten-Liste: Agent + ihr Lazy-Key. */
private data class AgentListRow(val agent: ChatAgent, val key: String)

/**
 * Rotations-Überlebens-Pfad der Voice-Recorder — der KEEPER hält die
 * drei Chat-Recorder-Spuren (Tap-Fallback, Hold-Geste, Call-Turn)
 * PROZESS-eben statt im Composition-Stand: der Alt-Stand
 * (remember{VoiceMemoRecorder} am ChatScreen) starb je Rotation mitten in der
 * Aufnahme — MediaRecorder + Datei weg, Mikro-Claim still gefallen, die Fahne
 * zeigte nichts mehr. Der Keeper liefert JE Composition dieselbe Instanz (die
 * Aufnahme läuft unangetastet weiter); die Anzeige-Flags sind saveable und
 * werden je Mount an den Recorder-Wahrstand gelegt.
 *
 * Der GNADEN-Verband trennt Rotation vom echten Verlassen:
 * - onScreenMounted() = Claim (Epoche hoch, wartender Cancel unwirksam),
 * - onScreenDisposed() = befristeter Hard-Cancel (GRACE_MS): folgt binnen der
 *   Frist ein neuer Mount (Rotation, Falt-Rundlauf), verwirft sich der Cancel
 *   selbst (Epoche geändert); ohne Re-Claim (Tab-/Route-Weg, Lock-Gate) feuert
 *   er — kein Zombie-Recorder, kein Mikro-Claim über den Screen weg.
 * Der Process-Neustart ist die HONESTE Grenze: Recorder + Flag sterben
 * gemeinsam (Flag-Sync fängt den restaurierten Alt-Flag ab).
 */
internal object ChatVoiceRecorderKeeper {

    /** Gnadenfrist je Dispose → der Rotation-Re-Claim gewinnt, echtes Verlassen feuert. */
    internal const val GRACE_MS = 800L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mountEpoch = 0
    private var graceRunnable: Runnable? = null

    private var fallback: VoiceMemoRecorder? = null
    private var hold: VoiceHoldRecorder? = null
    private var call: VoiceMemoRecorder? = null

    /** Tap-Fallback-Spur (B1) — dieselbe Instanz je Prozess. */
    fun fallback(context: Context): VoiceMemoRecorder =
        fallback ?: VoiceMemoRecorder(context.applicationContext).also { fallback = it }

    /** Hold-Geste-Spur (P30b) — dieselbe Instanz je Prozess. */
    fun hold(context: Context): VoiceHoldRecorder =
        hold ?: VoiceHoldRecorder(context.applicationContext).also { hold = it }

    /** Call-Turn-Spur (P5) — dieselbe Instanz je Prozess. */
    fun call(context: Context): VoiceMemoRecorder =
        call ?: VoiceMemoRecorder(context.applicationContext).also { call = it }

    private fun cancelPendingGrace() {
        graceRunnable?.let(mainHandler::removeCallbacks)
        graceRunnable = null
    }

    /** Mount = Claim: wartender Verlassen-Cancel verwirft sich je neuer Epoche. */
    fun onScreenMounted() {
        mountEpoch++
        cancelPendingGrace()
    }

    /**
     * Dispose = befristeter Hard-Cancel ALLER Spuren (Keeper kennt seine
     * Recorder selbst — der ChatScreen schreibt nur die Mount-Marken). Die
     * Flags der toten Composition bleiben unberührt (Punkt-Objekte weg); der
     * nächste Mount gleicht sie an den (nun leeren) Wahrstand an — oder der
     * Rotation-Re-Claim verlängert die laufende Aufnahme.
     */
    fun onScreenDisposed() {
        val epochAtDispose = mountEpoch
        cancelPendingGrace()
        graceRunnable = Runnable {
            graceRunnable = null
            if (mountEpoch != epochAtDispose) return@Runnable
            fallback?.takeIf { it.isRecording }?.cancel()
            hold?.takeIf { it.isRecording }?.cancelNow()
            call?.takeIf { it.isRecording }?.cancel()
            // Auch die Bubble-Wiedergabe stirbt mit dem
            // echten Verlassen — kein unsichtbarer Player über den Screen weg.
            ChatVoicePlayback.stop()
        }.also { mainHandler.postDelayed(it, GRACE_MS) }
    }
}

// Keine Tab-Verband-Konstanten TAB_CHAT/TAB_MEDIATHEK und keine
// ChatTabsRow-Komposable — die Mediathek lebt als Overlay im ⋮-Menü
// („Mediathek öffnen“), das Chat-Fenster ist pur.

// ── W4-B (Chat-Suche): Suchleiste + Trefferliste ─────────────────────────────

/**
 * W4-B (Chat-Suche): Suchleiste unter dem Tab-Verband — Suchtext-Feld mit
 * Fokus-Anker (Tastatur öffnet je Magnifier-Toggle) und X-Knopf (X = leert
 * erst die Query; leere Query = Leiste zu).
 *
 * ## Drill-Acker (Emulator)
 * - Magnifier → Leiste erscheint, Tastatur fokusiert (FocusRequester); Query
 *   tippt → Trefferliste ersetzt die Timeline im selben Slot.
 * - X mit Query → Query leer, Leiste bleibt; X mit leerer Query → Leiste zu,
 *   Timeline unverändert an der Stelle (kein Scroll-Sprung).
 * - Leiste lebt IM Chat-Tab-Zweig (Mediathek-Tab zeigt sie nicht) — Agent-
 *   Wechsel setzt den Suchzustand je Agent zurück (remember(agent.agentId)).
 */
@Composable
private fun ConversationSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Derselbe Kapsel-Schnitt wie die Such-Kapsel
        // der Agenten-Liste (PanelElev, 24-dp-Radius, 16/10-Padding,
        // ic_search-Vector) statt OutlinedTextField-Mischstil.
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(24.dp))
                .background(FlipsiColors.PanelElev)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = null,
                tint = FlipsiColors.TextSecondary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = FlipsiColors.TextPrimary,
                    fontSize = 15.sp,
                ),
                cursorBrush = SolidColor(FlipsiColors.Ember),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                decorationBox = { inner ->
                    if (query.isEmpty()) {
                        Text(
                            stringResource(R.string.chat_search_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = FlipsiColors.TextSecondary,
                        )
                    }
                    inner()
                },
            )
        }
        IconButton(onClick = onClose) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(R.string.chat_search_clear_a11y),
                tint = FlipsiColors.TextPrimary,
            )
        }
    }
}

/**
 * W4-B (Chat-Suche): Trefferliste im Timeline-Slot — Zähl-Zeile (deutsch je
 * Singular/Plural) + chronologische Trefferzeilen (Zeit · Absender-Label ·
 * Fenster-Ausschnitt). Tap = Sprung-Anker ([onJump] mit Bubble-id; der Sprung-
 * Effekt in ConversationBody schließt die Liste, scrollt zur Bubble und
 * markiert sie ~1,6 s — Reduced-Pass-Faser: sofortiger Sprung-Scroll).
 *
 * ## Drill-Acker (Emulator)
 * - >200-Eintrag-Verlauf: Suchbegriff im ÄLTESTEN Eintrag trifft (Filter-
 *   Verband über den Disk-Restore, nie am 200er-chatEvents-Cap hängend).
 * - Treffer im ZITAT einer Antwort-Bubble springt zur Bubble (mitgesucht).
 * - Kein Treffer → „Keine Treffer“-Zeile; Cap 50 Treffer je Anzeige (Scan
 *   läuft im Vollbestand).
 * - TalkBack: Zeit + Label + Fenster-Ausschnitt je Zeile; Ember-Highlight ist
 *   Rand + Text-Verband (nie nur Farbe).
 */
@Composable
private fun ConversationSearchResults(
    matches: List<ChatSearchRules.SearchMatch>,
    agentName: String?,
    onJump: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Text(
            ChatSearchRules.countLabel(matches.size),
            style = MaterialTheme.typography.labelSmall,
            color = FlipsiColors.TextSecondary,
            modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp),
        )
        if (matches.isEmpty()) {
            Text(
                stringResource(R.string.chat_search_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = FlipsiColors.TextSecondary,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            LazyColumn {
                items(matches, key = { it.messageId }) { match ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onJump(match.messageId) }
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            match.time,
                            style = MaterialTheme.typography.labelSmall,
                            color = FlipsiColors.TextSecondary,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            ChatQuoteRules.quoteLabel(match.fromAgent, agentName),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            // Treffer-Label als TEXT
                            // braucht 4,5:1 — TextSecondary (6,63:1 auf Panel);
                            // LineStrong (3,09:1) allein für Grafik-Kanten.
                            color = FlipsiColors.TextSecondary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            match.previewText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = FlipsiColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}