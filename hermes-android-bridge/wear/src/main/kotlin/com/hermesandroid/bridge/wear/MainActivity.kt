package com.hermesandroid.bridge.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.hermesandroid.bridge.wearcontract.AgentStatusInfo
import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

/**
 * W30 M1 (Lane W): EIN Screen — der Uhren-Chat (Brief Punkt 5, Roadmap §5):
 * Status-Kopfzeile oben (working → „<label> …“, sonst online/leise), Chat-
 * Liste (neueste UNTEN + Auto-Scroll; Nutzer/Agent über Ausrichtung unter-
 * scheidbar; Voice-Bubbles mit Play/Stop-Zeichen), unten Composer (Text-Feld
 * + Send-Knopf + Mikro-Button; Aufnahme-Zustand sichtbar; Senden ruft
 * [WearChatViewModel.sendText] — Lane G, A11y-Label wear_send) — KEINE
 * Menüs, KEINE Unterseiten, KEIN Uhren-Settings (Roadmap). Offline-Zustände per
 * [WearUiRules] + P2WOfflineHint (Spec §5 wörtliche Zeilen); Drill-Hinweis-
 * Zeile nur im Debug-TCP-Modus. PIN-Gate sperrt den GANZEN Screen, wenn
 * active (beim Öffnen; Verify LOAKAL wie Handy-AppLock, [WearPinGate]).
 *
 * Listenwahl (Brief „dokumentieren“): LazyColumn (Compose-Foundation via
 * BOM) statt wear-compose-ScalingLazyColumn — RUND-RAND-Korrektheit
 * (wear-34: KEINE edge-to-edge-Erzwingung, Listen-Padding) und
 * deterministisches Auto-Scroll (ScalingLazyColumn skaliert Rand-Bubbles
 * unlesbar; wear-compose 1.4.1 bietet beides, Entscheidung hier fixiert).
 *
 * Composer ohne-IME denkbar: bei aktivem Drill versteckt der Composer die
 * Software-Tastatur beim Fokus (Drills tippen via „adb shell input text“ —
 * adb-Eingaben landen im fokussierten Feld OHNE IME).
 */
class MainActivity : ComponentActivity() {

    companion object {
        /** Micro-Buzz (Pflicht: 1x kurz, KEIN Ton — Brief-„Hart“-Liste). */
        private const val VIBRATE_MS = 90L

        /** PIN-Eingabe-Deckel (Handy-Regel 4–6; Pflege nur am Handy — Roadmap). */
        private const val PIN_MAX_DIGITS = 6
    }

    private lateinit var vm: WearChatViewModel
    private lateinit var recorder: WearVoiceRecorder
    /** Play-Auslieferung (VM → Screen → hier): W31-R4 @Volatile — der Bein-Faden
    *  (Auto-Play aus [WearChatViewModel.onPlayBytes]) schreibt hier, der Main-
    *  Faden räumt im Dispose/Destroy. Der Player-Verbund selbst ist im
    *  [WearVoicePlayer]-Monitor gesichert (W31-R4). */
    @Volatile
    private var player: WearVoicePlayer? = null
    private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
    private var recorderStartedAtMs: Long = 0

    /** Aktivitäts-gehaltene UI-Zustände (Callback-Herd: Perm-Launcher/Player). */
    private val recordingState = mutableStateOf(false)
    private val recordingElapsed = mutableStateOf("")
    private val playingIdState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Drill-Auswahl (Brief Punkt 1): BuildConfig.DEBUG && wear_drill_tcp == 1.
        val picked = WearTransportFactory.pick(this, BuildConfig.DEBUG)
        vm = WearChatViewModel(
            transport = picked.transport,
            clock = { System.currentTimeMillis() },
            onIncomingVibrate = ::buzzShort,
            drillActive = picked.drill,
            // [W30 M2-L]: Vault-Spiegel-Norm [L9] — Konfig/Code/Identity im
            // getDir("vault"); KEIN Pairing-Frame ohne lebenden Vault.
            pairingVault = WearPairingFileVault(this),
        )
        vm.start() // Callbacks binden + Transport starten (Snapshot kommt vom Handy)
        recorder = WearVoiceRecorder(this)
        micPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) startRecordingLocked() // Rechte erteilt → Aufnahme sofort
        }

        setContent {
            MaterialTheme {
                WearChatScreen()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { if (recorder.isRecording) recorder.cancel() }
        player?.stop()
        vm.stop() // Transport stoppen + Callbacks lösen (Activity kann neu entstehen)
    }

    /** Mikro-Tap: laufende Aufnahme stoppen+senden, sonst Rechte-Check → Start. */
    private fun onMicTap() {
        if (recordingState.value) {
            stopRecordingAndSend()
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startRecordingLocked()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Kurzer Buzz — VibratorManager (API 31+)/Vibrator (API 30), 1x kurz. */
    private fun buzzShort() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                    .defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(
                VibrationEffect.createOneShot(VIBRATE_MS, VibrationEffect.DEFAULT_AMPLITUDE),
            )
        }
    }

    /** Rechte vorhanden → Recorder starten (Startmarke für die UI-Uhr). */
    private fun startRecordingLocked() {
        runCatching {
            recorder.start()
            recorderStartedAtMs = System.currentTimeMillis()
            recordingState.value = true
        }
    }

    /**
     * Aufnahme stoppen → Datei → W2PVoiceSend+Datei-Kanal
     * ([WearChatViewModel.sendVoice]). Recorder-Aktionen bleiben auf dem
     * Main-Thread (kurz), IO/Senden läuft im Worker-Faden. Datei wird nach
     * Upload gelöscht (Brief-Pflicht „Datei nach Upload löschen“).
     */
    private fun stopRecordingAndSend() {
        recordingState.value = false
        recordingElapsed.value = ""
        val file = recorder.stop() ?: return // < Mindestlänge: verworfen (Parität Handy)
        Thread {
            val bytes = file.readBytes()
            vm.sendVoice(bytes) { file.delete() } // Upload-Ausgang → Datei löschen (cacheDir)
        }.start()
    }

    // ── UI ──────────────────────────────────────────────────────────────────

    /** Der EIN Screen: PIN-Gate ODER Chat (Kopfzeile + Liste + Composer). */
    @Composable
    private fun WearChatScreen() {
        val pinGate by vm.pinGate.collectAsState()
        DisposableEffect(Unit) {
            // Play-Auslieferung (VM → Player): State + Start hier, Stop im Dispose.
            vm.onPlayBytes = { id, bytes ->
                playingIdState.value = id
                val target = player ?: WearVoicePlayer(this@MainActivity).also { player = it }
                runCatching { target.play(bytes) }
            }
            onDispose {
                vm.onPlayBytes = null
                runCatching { player?.stop() }
                player = null
            }
        }
        if (pinGate.locked) {
            PinPane()
        } else {
            ChatPane()
        }
    }

    /** Chat: Status-Kopfzeile, UX-Zeilen, Liste, Composer (alles gewichte-abwärts). */
    @Composable
    private fun ChatPane() {
        val msgs by vm.msgs.collectAsState()
        val agent by vm.agent.collectAsState()
        val connection by vm.connection.collectAsState()
        val snapshotSeen by vm.snapshotSeen.collectAsState()
        val offlineHint by vm.offlineHint.collectAsState()
        val ownStatus by vm.ownStatus.collectAsState()
        val voiceWaiting by vm.voiceWaiting.collectAsState()
        val voiceReady by vm.voiceReady.collectAsState()
        val keyboard = LocalSoftwareKeyboardController.current

        // everConnected-Verband für [WearUiRules]: erster verbundener Übergang.
        var everConnected by remember { mutableStateOf(false) }
        if (connection && !everConnected) everConnected = true
        val hint = WearUiRules.hint(connection, everConnected, snapshotSeen)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ChatHeader(agent = agent)
            ChatHintRows(hint = hint, offlineHint = offlineHint, ownStatus = ownStatus)
            ChatList(
                msgs = msgs,
                voiceWaiting = voiceWaiting,
                voiceReady = voiceReady,
                playingId = playingIdState.value,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
            ComposerRow(onFocusHideKeyboard = { keyboard?.hide() })
        }
    }

    /** Status-Kopfzeile: working → „<label> …“, sonst online/leise (Brief). */
    @Composable
    private fun ChatHeader(agent: AgentStatusInfo?) {
        Text(stringResource(R.string.app_name), fontSize = 13.sp)
        val label = agent?.label
        val line: String? = when {
            agent != null && agent.working && !label.isNullOrBlank() ->
                stringResource(R.string.wear_agent_working, label)
            else -> null // leise (online-Zeile entlastet — der Chat ist die Anzeige)
        }
        line?.let {
            Spacer(Modifier.height(2.dp))
            Text(it, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
    }

    /** UX-Zeilen (Spec §5 wörtlich) + Drill-Hinweis (debug-only) + eigene Phase. */
    @Composable
    private fun ChatHintRows(
        hint: WearUiRules.Hint,
        offlineHint: Boolean,
        ownStatus: com.hermesandroid.bridge.client.WearRelayPhase?,
    ) {
        if (ownStatus != null) {
            // Eigen-Modus (roadmap §5): die Handy-Link-Welt ruht — die Zeile
            // ehrlich aus dem Bein-Phase ([L7]-Welt LINKED = eigenständig aktiv;
            // sonst D10-Offline-Zeile, KEINE Phantom-Zeile).
            if (ownStatus == com.hermesandroid.bridge.client.WearRelayPhase.LINKED) {
                HintText(stringResource(R.string.wear_own_status_active))
            } else {
                HintText(stringResource(R.string.wear_own_status_offline))
            }
            if (vm.drillActive && BuildConfig.DEBUG) {
                HintText(stringResource(R.string.wear_drill_hint))
            }
            return
        }
        if (offlineHint || hint == WearUiRules.Hint.PHONE_AWAY) {
            HintText(stringResource(R.string.wear_phone_not_connected))
        } else if (hint == WearUiRules.Hint.NO_SESSION) {
            HintText(stringResource(R.string.wear_status_waiting))
        }
        if (vm.drillActive && BuildConfig.DEBUG) {
            HintText(stringResource(R.string.wear_drill_hint))
        }
    }

    /** Sekundär-Zeile (klein, zentriert — Rund-Rand-bewusst). */
    @Composable
    private fun HintText(value: String) {
        Text(
            text = value,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colors.onBackground.copy(alpha = 0.7f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        )
    }

    /**
     * Liste: neueste UNTEN + Auto-Scroll (LaunchedEffect auf Nachrichten-
     * Anzahl; störfrei, wenn der Nutzer gerade scrolt). Rund-Rand-Padding
     * (wear-34-Inspiration: kein edge-to-edge-Zwang).
     */
    @Composable
    private fun ChatList(
        msgs: List<ChatMsgInfo>,
        voiceWaiting: Set<String>,
        voiceReady: Set<String>,
        playingId: String?,
        modifier: Modifier,
    ) {
        val listState = rememberLazyListState()
        LaunchedEffect(msgs.size) {
            if (msgs.isNotEmpty() && !listState.isScrollInProgress) {
                listState.animateScrollToItem(msgs.size - 1)
            }
        }
        LazyColumn(
            state = listState,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = modifier,
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            items(msgs, key = { it.serverMsgId }) { msg ->
                Bubble(
                    msg = msg,
                    playingThis = playingId == msg.serverMsgId,
                    voiceWaiting = msg.serverMsgId in voiceWaiting,
                    voiceReady = msg.serverMsgId in voiceReady,
                    onVoiceTap = { onVoiceTap(msg) },
                )
            }
        }
    }

    /** Voice-Tap: laufende Wiedergabe → Stop (2. Tap), sonst Play/Anfrage (1. Tap). */
    private fun onVoiceTap(msg: ChatMsgInfo) {
        val id = msg.serverMsgId
        if (playingIdState.value == id) {
            playingIdState.value = null
            runCatching { player?.stop() }
            return
        }
        vm.requestPlayback(id)
    }

    /** Eine Bubble: Nutzer rechts / Agent links; Voice mit Play/Stop-Zeichen. */
    @Composable
    private fun Bubble(
        msg: ChatMsgInfo,
        playingThis: Boolean,
        voiceWaiting: Boolean,
        voiceReady: Boolean,
        onVoiceTap: () -> Unit,
    ) {
        val user = msg.fromUser
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            horizontalArrangement = if (user) Arrangement.End else Arrangement.Start,
        ) {
            Box(
                modifier = Modifier
                    .background(
                        MaterialTheme.colors.onBackground.copy(alpha = if (user) 0.22f else 0.10f),
                        RoundedCornerShape(14.dp),
                    )
                    .then(
                        if (msg.voice != null) {
                            Modifier.clickable { onVoiceTap() }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    msg.voice?.let {
                        // Play/Stop-Zeichen: ▶ bereit · ⏹ läuft · … wartet auf Bytes.
                        val glyph = when {
                            playingThis -> "⏹"
                            voiceReady -> "▶"
                            else -> "…"
                        }
                        Text(
                            glyph,
                            fontSize = 15.sp,
                            color = MaterialTheme.colors.onBackground.copy(alpha = 0.9f),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(voiceDuration(it), fontSize = 11.sp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = msg.text ?: "",
                        fontSize = 13.sp,
                        color = MaterialTheme.colors.onBackground,
                    )
                    if (user) {
                        // Status-Zeichen je CHIP-Kurzel (queued/delivered/read/failed).
                        Text(stateGlyph(msg.state), fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp))
                    }
                }
            }
        }
    }

    /** Voice-Größe → „0:42“ (Bytes / 12 KB/s — AAC 96 kbps, grob ehrlich). */
    private fun voiceDuration(voice: VoiceInfo): String {
        val seconds = (voice.sizeBytes / 12_000L).coerceAtLeast(1L)
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    /** Status-Zeichen je state-Kurzel (ChatStatusRank-Welt, Spec §2). */
    private fun stateGlyph(state: String): String = when (state) {
        WearChatStoreRules.STATE_QUEUED -> "○"
        WearChatStoreRules.STATE_DELIVERED -> "●"
        WearChatStoreRules.STATE_READ -> "✓"
        WearChatStoreRules.STATE_FAILED -> "✕"
        else -> "○"
    }

    /**
     * Composer unten: Text-Feld (BasicTextField) + Send-Knopf + Mikro-Button
     * (Tap startet/stoppt).
     *
     * Sende-Auslöser (W30 M1 Lane G — Drill-Fund „sendText ohne UI-Aufrufer",
     * Vorbild WA-Messlatte/Handy-InputBar): kompakter Send-Knopf neben Mikro.
     * Die IME-Send-Action allein wäre im Drill unauslösbar (adb tippt OHNE
     * IME); der Knopf ist tapbar UND a11y-beschriftet ([R.string.wear_send])
     * und bleibt innerhalb des Composer — keine neue Fläche/Menü (EIN-Screen-
     * Regel). Nach dem Senden: Feld leeren und Fokus am Text-Feld halten
     * ([FocusRequester]; auf der Uhr wacht die IME wieder, im Drill gilt die
     * versteckt-IME-Regel weiter).
     */
    @Composable
    private fun ComposerRow(onFocusHideKeyboard: () -> Unit) {
        var composer by remember { mutableStateOf("") }
        val composerFocus = remember { FocusRequester() }
        val focusSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val focused by focusSource.collectIsFocusedAsState()
        LaunchedEffect(focused) {
            // Drill-Pflicht: Feld ohne IME fokussierbar (adb input text tippt hier).
            if (focused && vm.drillActive) onFocusHideKeyboard()
        }
        LaunchedEffect(recordingState.value) {
            // Aufnahme-Zustand sichtbar: Dauer-Uhr an/aus (kein Ton — Brief Hart).
            if (recordingState.value) {
                while (isActive) {
                    val elapsed = (System.currentTimeMillis() - recorderStartedAtMs) / 1000
                    recordingElapsed.value =
                        String.format(Locale.ROOT, "%d:%02d", elapsed / 60, elapsed % 60)
                    delay(500)
                }
            } else {
                recordingElapsed.value = ""
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .background(
                        MaterialTheme.colors.onBackground.copy(alpha = 0.10f),
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                if (composer.isEmpty() && !recordingState.value) {
                    Text(
                        text = stringResource(R.string.wear_composer_hint),
                        fontSize = 12.sp,
                        color = MaterialTheme.colors.onBackground.copy(alpha = 0.45f),
                    )
                }
                BasicTextField(
                    // Während der Aufnahme zeigt das Feld die Dauer ( readOnly —
                    // getippte Zeichen werden NICHT stillverschluckt).
                    value = if (recordingState.value) recordingElapsed.value else composer,
                    onValueChange = { composer = it },
                    readOnly = recordingState.value,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(composerFocus),
                    textStyle = TextStyle(
                        color = MaterialTheme.colors.onBackground,
                        fontSize = 12.sp,
                    ),
                    singleLine = true,
                    maxLines = 1,
                    interactionSource = focusSource,
                    cursorBrush = SolidColor(MaterialTheme.colors.onBackground),
                )
            }
            Spacer(Modifier.width(6.dp))
            // Send-Knopf (Lane G): Composer-Text → [WearChatViewModel.sendText],
            // danach Feld leeren + Fokus am Feld halten. Disabled während der
            // Aufnahme (das Feld zeigt dort nur die Dauer); Blank-Text wirft
            // die VM ohnehin weg (sendText-blank-Regel, getestet).
            val sendLabel = stringResource(R.string.wear_send)
            Button(
                onClick = {
                    val text = composer
                    composer = ""
                    vm.sendText(text)
                    composerFocus.requestFocus() // Fokus halten (nächste Eingabe)
                },
                enabled = !recordingState.value,
                modifier = Modifier
                    .size(36.dp)
                    .semantics { contentDescription = sendLabel },
            ) {
                Text("➤", fontSize = 13.sp)
            }
            Spacer(Modifier.width(6.dp))
            Button(onClick = ::onMicTap, modifier = Modifier.size(36.dp)) {
                Text(if (recordingState.value) "■" else "●", fontSize = 13.sp)
            }
        }
        if (recordingState.value) {
            Text(
                text = stringResource(R.string.wear_recording),
                fontSize = 11.sp,
                color = MaterialTheme.colors.onBackground.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }

    // ── PIN-Gate ────────────────────────────────────────────────────────────

    /**
     * PIN-Gate (beim Öffnen, wenn active): Ziffern-Keypad 1–9/0 + ⌫/✓, 4–6
     * Stellen (Handy-Regel), Verify LOAKAL ([WearChatViewModel.applyPin]).
     * KEIN Setup-Weg auf der Uhr (Pflege nur Handy — Roadmap).
     */
    @Composable
    private fun PinPane() {
        var pinInput by remember { mutableStateOf("") }
        var pinWrong by remember { mutableStateOf(false) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(stringResource(R.string.wear_pin_title), fontSize = 14.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                text = "•".repeat(pinInput.length),
                fontSize = 16.sp,
                letterSpacing = 2.sp,
            )
            if (pinWrong) {
                Text(
                    text = stringResource(R.string.wear_pin_wrong),
                    fontSize = 11.sp,
                    color = MaterialTheme.colors.error,
                )
            }
            Spacer(Modifier.height(8.dp))
            val onDigitTap: (String) -> Unit = { digit ->
                if (pinInput.length < PIN_MAX_DIGITS) {
                    pinInput += digit
                    pinWrong = false
                }
            }
            listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
            ).forEach { row ->
                Row {
                    row.forEach { digit -> PinKey(digit) { onDigitTap(digit) } }
                }
            }
            Row {
                PinKey("⌫") { if (pinInput.isNotEmpty()) pinInput = pinInput.dropLast(1) }
                PinKey("0") { onDigitTap("0") }
                PinKey("✓") {
                    if (pinInput.length >= 4) {
                        pinWrong = !vm.applyPin(pinInput)
                        pinInput = ""
                    }
                }
            }
        }
    }

    /**
     * Pin-Key (rund — wear Button; Glyphen aus dem Zeichenbestand ohne
     * Emoji-Abhängigkeit).
     */
    @Composable
    private fun PinKey(label: String, onTap: () -> Unit) {
        Button(onClick = onTap, modifier = Modifier.size(38.dp)) {
            Text(label, fontSize = 14.sp)
        }
    }
}
