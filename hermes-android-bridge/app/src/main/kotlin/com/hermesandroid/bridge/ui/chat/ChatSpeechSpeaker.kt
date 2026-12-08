package com.hermesandroid.bridge.ui.chat

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.hermesandroid.bridge.R
import com.hermesandroid.bridge.core.SpeechBausteinEintrag
import com.hermesandroid.bridge.core.SpeechBausteinWarteschlange
import com.hermesandroid.bridge.core.SPEECH_WARTE_TIMEOUT_MS
import com.hermesandroid.bridge.i18n.VoiceSystemLocale
import java.io.File
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * WELLE-13 P9 (Besitzer-Wunsch: das HANDY spricht): Vorlesen von Agenten-Antworten
 * über die Android-System-TextToSpeech — bewusst GERÄTE-seitig (kein Server-
 * Zwang, funktioniert offline, Sprachqualität = Systemstimme des Geräts;
 * Entscheidung im Fixplan Welle 13).
 *
 * [ChatSpeechPrefs] = je-Agent-Schalter („vorlesen_<agentId>“, SharedPreferences)
 * — angeschaltet (ChatModelSheet-Regler) liest das Gerät jede NEUE Agenten-
 * Antwort dieser Conversation vor.
 *
 * [ChatSpeechSpeaker] = App-weites SINGLETON um EINE TextToSpeech-Instanz:
 * - Queue statt Überlappung: [enqueue] mit QUEUE_ADD — die nächste Antwort
 *   wartet, bis die laufende fertig ist (kein Durcheinander-Sprechen).
 * - Stopp: [stopAll] bricht ALLES ab (Speaking-Chip-Tap je Bubble); der
 *   Chip verschwindet, weil die Utterance-Callbacks die IDs räumen.
 * - [speakingIds] = StateFlow der gerade/nächst vorgelesenen Bubble-IDs →
 *   die Bubbles zeigen den Speaking-Chip zustandsgesteuert.
 * - Ehrlicher Engine-Fail-Hinweis: Init- oder Sprachdaten-Fehler landen in
 *   [state] (ChatSpeechState.Failed) — das ChatModelSheet zeigt den Text,
 *   statt still nichts vorzulesen (Checkliste K: kein stiller Fehler).
 *
 * Keine privaten Daten: gesprochen wird nur der bereits empfangene Antwort-
 * Text des Agenten; es fließt nichts an Dritte.
 */
object ChatSpeechPrefs {
    private const val FILE = "chat_speech"

    /**
     * Vorlesen-Schalter je Agent (vorlesen_<agentId>). Demo-Einträge (blank
     * agentId) bleiben grundsätzlich aus — nie ein Fake-Zustand ohne Backend.
     */
    fun enabled(context: Context, agentId: String): Boolean {
        if (agentId.isBlank()) return false
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean("vorlesen_$agentId", false)
    }

    /** Schalter persistieren (pro Agent); [enabled] = false räumt den Schlüssel. */
    fun setEnabled(context: Context, agentId: String, enabled: Boolean) {
        if (agentId.isBlank()) return
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().apply {
            if (enabled) putBoolean("vorlesen_$agentId", true)
            else remove("vorlesen_$agentId")
        }.apply()
    }
}

/** Zustand der TTS-Engine (ehrlich statt still: Failed trägt den Grund). */
sealed interface ChatSpeechState {
    /** Noch nie angefordert — Engine bewusst nicht gestartet (kein unnötiger Dienst). */
    data object Idle : ChatSpeechState

    /** Engine-Initialisierung läuft (erster Vorlesen-Wunsch oder Regler-An). */
    data object Initializing : ChatSpeechState

    /** Engine bereit — enqueue() spricht. */
    data object Ready : ChatSpeechState

    /** Engine fehlgeschlagen: [reason] wird der UI-Text (Checkliste K). */
    data class Failed(val reason: String) : ChatSpeechState
}

/**
 * WELLE-13 P9: TTS-Singleton — genau EINE TextToSpeech-Instanz für die
 * ganze App (App-Context, kein Activity-Leak), Queue-Verwaltung und
 * Utterance-Callbacks. Thread-sicher: die Engine-Callbacks kommen vom
 * Binder-Thread, [enqueue]/[stopAll] vom Main-Thread.
 */
object ChatSpeechSpeaker {

    /** W33-L17: Protokoll-Tag für misslingende Sprach-Wechsel (nur Warn). */
    private const val TAG = "ChatSpeechSpeaker"

    @Volatile
    private var tts: TextToSpeech? = null

    private val lock = Any()
    private val synthLock = Any()

    /** Utterance-Präfix der Datei-Synthese (nie mit den Chip-IDs verwechseln). */
    private const val SYNTH_PREFIX = "ttsfile-"
    /** App-privater Cache je msgId (W16 B2: Agenten-Antwort als Audio-Datei). */
    private const val SYNTH_DIR = "voice_tts"

    /**
     * W25 ANRUF-TONROUTE: spiegelt das zuletzt an der Engine angesetzte
     * Audio-Usage (true = USAGE_VOICE_COMMUNICATION im ge-routeten Anruf,
     * false = USAGE_MEDIA) — kein Read am Engine-Zustand nötig.
     */
    @Volatile
    private var engineInCallUsage = false

    /** Callbacks der laufenden/erwarteten Synthesen je msgId + Ziel-Dateien. */
    private val synthCallbacks = HashMap<Long, MutableList<(String?) -> Unit>>()
    private val synthTargets = HashMap<Long, File>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Zustand der Engine — Idle bis zur ersten Anforderung (sparsam). */
    private val stateFlow = MutableStateFlow<ChatSpeechState>(ChatSpeechState.Idle)
    val state: StateFlow<ChatSpeechState> get() = stateFlow

    /**
     * W33 L20 (Kind 1, Befund: erster Sprachbaustein nach dem App-Start geht
     * verloren): Bausteine, die während „Initializing" eingeliefert werden,
     * werden hier GEHALTEN statt an die ungebundene Engine geschickt
     * (engine.speak vor der Bindung → „not bound to TTS engine", ERROR
     * ungeprüft, Text verloren). Gesprochen wird bei „Ready" (nachgesprochen
     * über [warteBausteineSprechen]); bei „Failed", nach ~8 s
     * ([SPEECH_WARTE_TIMEOUT_MS]-Timer) oder bei Vollheit (Cap [SpeechBausteinWarteschlange])
     * verworfen.
     */
    private val warte = SpeechBausteinWarteschlange()

    /** W33 L20: true, solange der 8-s-Verwerf-Timer der Warteschlange läuft. */
    @Volatile
    private var warteTimerGeplant = false

    /** Bubble-IDs, die gerade/nächst vorgelesen werden (Speaking-Chips). */
    private val speakingFlow = MutableStateFlow<Set<Long>>(emptySet())
    val speakingIds: StateFlow<Set<Long>> get() = speakingFlow

    /**
     * W33 P7 a (Issue 9, Punkt 1): Fehlertext „fehlende Sprachdaten“ in der
     * APP-Sprache (Ressourcen auflösen über den Kontext) — der genannte
     * Sprachname folgt der Sprech-Sprache (de/en/it eigener Text, unbekannte
     * Sprache → ehrlich der Sprach-Code).
     */
    private fun fehltextSprachdaten(context: Context, ziel: Locale): String {
        val nameKey = when (ziel.language?.lowercase()) {
            "de" -> R.string.chat_tts_lang_german
            "en" -> R.string.chat_tts_lang_english
            "it" -> R.string.chat_tts_lang_italian
            else -> null // unbekannte Sprache → Code als Platzhalter
        }
        val name = nameKey?.let { context.getString(it) } ?: (ziel.language ?: ziel.toString())
        return context.getString(R.string.chat_tts_missing_data, name)
    }

    /**
     * Engine lazyl anlegen (einmal je Prozess). Der App-Context verhindert
     * Activity-Leaks; ein zweiter Aufruf ist ein No-op.
     */
    fun ensure(context: Context) {
        if (tts != null) return
        synchronized(lock) {
            if (tts != null) return
            stateFlow.value = ChatSpeechState.Initializing
            // W16-Fix (Compile 05:15): der Init-Listener darf sein eigenes Val
            // nicht direkt schließen (Kotlin: Unresolved) — Holder-Ref, gesetzt
            // nach dem Konstruktor; im Callback NUR über das Handle.
            val engineRef = java.util.concurrent.atomic.AtomicReference<TextToSpeech?>(
                null,
            )
            val engine = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    // W34 (Issue 9, Teil A): die Zielsprache folgt der SYSTEM-
                    // sprache (API 33+: systemLocales; darunter die beim
                    // Prozess-Start gemerkte Voreinstellung) — NICHT mehr der
                    // App-Oberflächen-Sprache (AppLanguageGate richtet Locale.getDefault
                    // per App-Wahl). Fehlende Sprachdaten = ehrlicher Fail mit
                    // ÜBERSETZTEM Text.
                    val ziel = VoiceSystemLocale.ziel(context)
                    val handle = engineRef.get()
                    val result = if (handle != null) runCatching {
                        handle.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                        // Handle statt tts?: der Init-Callback kann NACH dem Assign
                        // an tts= laufen — das lokale Engine-Handle ist immer da.
                        handle.setLanguage(ziel)
                    }.getOrNull() else null
                    stateFlow.value = when (result) {
                        TextToSpeech.LANG_MISSING_DATA, TextToSpeech.LANG_NOT_SUPPORTED ->
                            ChatSpeechState.Failed(fehltextSprachdaten(context, ziel))
                        else -> ChatSpeechState.Ready
                    }
                    // W33 L20 (Kind 1): bei „Ready" die während der Initiali-
                    // sierung gehaltenen Bausteine NACHSPRECHEN (Anruf-Route →
                    // Sprache → speak, Reihenfolge wie enqueue) — der erste
                    // Baustein nach dem App-Start geht so nicht mehr verloren.
                    // Warte-Timer verfällt (Zustand ist nicht mehr Initializing).
                    if (stateFlow.value is ChatSpeechState.Ready) {
                        val nachMotor = handle ?: tts
                        if (nachMotor != null) warteBausteineSprechen(nachMotor)
                    } else {
                        // „Failed" (Sprachdaten fehlen / Engine fehl): halten
                        // wäre falsch — alle wartenden Bausteine ehrlich verwerfen.
                        warte.leeren()
                    }
                } else {
                    stateFlow.value =
                        ChatSpeechState.Failed(context.getString(R.string.chat_tts_no_engine))
                }
            }
            engineRef.set(engine)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    // Datei-Synthese hat keine Chip-Wirkung — nur Vorlese-IDs.
                    if (utteranceId?.startsWith(SYNTH_PREFIX) == true) return
                    // Speaking-Chip zeigen, sobald die Engine wirklich spricht
                    // (nicht schon beim Einreihen — kein Phantom-Chip).
                    utteranceId?.toLongOrNull()?.let { id ->
                        speakingFlow.value = speakingFlow.value + id
                    }
                }

                override fun onDone(utteranceId: String?) {
                    // W16 B2: Datei-Synthese → Callbacks mit dem Dateipfad füttern.
                    if (utteranceId?.startsWith(SYNTH_PREFIX) == true) {
                        val messageId = utteranceId.removePrefix(SYNTH_PREFIX).toLongOrNull()
                        if (messageId != null) {
                            val file = synchronized(synthLock) { synthTargets[messageId] }
                            val produced = file
                                ?.takeIf { it.exists() && it.length() > 0 }
                                ?.absolutePath
                            deliverSynthResult(messageId, produced)
                        }
                        return
                    }
                    utteranceId?.toLongOrNull()?.let { id ->
                        speakingFlow.value = speakingFlow.value - id
                    }
                }

                @Deprecated("Deprecated in Android-API — neuer Pfad onError(id, errorCode)")
                override fun onError(utteranceId: String?) {
                    // Auch Fehler räumen den Chip — nie ein hängender Chip.
                    if (utteranceId?.startsWith(SYNTH_PREFIX) == true) {
                        utteranceId.removePrefix(SYNTH_PREFIX).toLongOrNull()?.let { messageId ->
                            deliverSynthResult(messageId, null)
                        }
                        return
                    }
                    utteranceId?.toLongOrNull()?.let { id ->
                        speakingFlow.value = speakingFlow.value - id
                    }
                }
            })
            tts = engine
        }
    }

    /**
     * Eine Agenten-Antwort einreihen: QUEUE_ADD = sie wartet hinter einer
     * laufenden Vorlese-Ausgabe (Queue statt Überlappung). Blank-Text und
     * Failed-Engine werden ehrlich STILL verworfen — der Grund steht im
     * ChatModelSheet (state-Flow), nicht als Toast-Geplapper.
     * [messageId] = Bubble-ID → Speaking-Chip-Bindung über [speakingIds].
     *
     * W25 ANRUF-TONROUTE: [speakInCall] = true (NUR im ge-routeten Anruf,
     * CallAudioRoute.isRouted) spielt den Chunk mit USAGE_VOICE_COMMUNICATION
     * + CONTENT_TYPE_SPEECH ab (Gesprächsgerät, Auto-Bluetooth); Default =
     * bisheriges Verhalten (USAGE_MEDIA, kein Attribute-Wechsel).
     */
    fun enqueue(
        context: Context,
        messageId: Long,
        text: String,
        speakInCall: Boolean = false,
    ) {
        if (text.isBlank()) return
        ensure(context)
        val engine = tts ?: return
        if (stateFlow.value is ChatSpeechState.Failed) {
            // W33 L20: Engine endgültig fehl → Warteschlange leer (sicherheitshalber).
            warte.leeren()
            return
        }
        // W16 B2 (Fixliste 31): EIN Audio-Pfad je App — Bubble-Wiedergabe
        // räumen, bevor das Vorlesen ansetzt (keine zwei parallelen Spuren).
        ChatVoicePlayback.stop()
        // W33 L20 (Kind 1, Befund: erster Sprachbaustein nach dem App-Start
        // geht verloren): ein enqueue während „Initializing" WARTET, statt
        // engine.speak vor der Bindung zu rufen („not bound to TTS engine",
        // ERROR ungeprüft, Text verloren). Der Zustand meldet sich über das
        // Init-Ruf → nachgesprochen (warteBausteineSprechen); veraltet >
        // 8 s oder Cap-Überlauf verwirft die [warte]-Schlange selbst.
        if (stateFlow.value is ChatSpeechState.Initializing) {
            warte.anbieten(
                SpeechBausteinEintrag(
                    messageId = messageId,
                    text = text,
                    speakInCall = speakInCall,
                    eingeliefertMs = System.currentTimeMillis(),
                ),
            )
            warteVerwerfTimerPlanen()
            return
        }
        if (speakInCall) applyInCallUsage(engine)  // W25: fail-soft
        // W33-L17 (Vorlesen sprach am Emulator Englisch statt Italienisch):
        // die Sprache wird JEDES Mal unmittelbar vor dem Sprechen gesetzt —
        // der Init-Listener in [ensure] darf (dokumentiertes Android-Ver-
        // halten: onInit feuert mitunter noch IM Konstruktor) laufen, bevor
        // sein Holder-Feld gefüllt ist, und überspringt dann sein setLanguage;
        // der Zustand stand trotzdem auf „bereit“, gesprochen wurde in der
        // Voreinstellung des Sprachmoduls. Fail-soft: misslingt das Setzen,
        // wird es protokolliert und das Sprechen läuft weiter.
        vorleseSpracheSetzen(engine)
        runCatching {
            engine.speak(text, TextToSpeech.QUEUE_ADD, null, messageId.toString())
        }
    }

    /**
     * W33-L17 (Grund) / W34 (Issue 9, Teil A, Quelle): die Zielsprache (aus
     * der SYSTEMsprache, nicht mehr aus der per App-Wahl verbogenen
     * Prozess-Voreinstellung) wird unmittelbar vor dem Sprechen an die Engine
     * an — unabhängig davon, ob und wann der Init-Listener sein eigenes
     * Setzen übersprungen hat.
     */
    private fun vorleseSpracheSetzen(engine: TextToSpeech) {
        // App-Kontext (BridgeApplication.instance ist lateinit → fail-soft
        // über runCatching; ohne Kontext fällt ziel() auf die Prozess-
        // Voreinstellung zurück).
        val appKontext = runCatching {
            com.hermesandroid.bridge.BridgeApplication.instance
        }.getOrNull()?.applicationContext
        runCatching {
            engine.setLanguage(VoiceSystemLocale.ziel(appKontext))
        }.onFailure {
            Log.w(
                TAG,
                "TTS setLanguage fehlgeschlagen — spreche mit Voreinstellung weiter",
                it,
            )
        }
    }

    /**
     * W33 L20 (Kind 1): die während „Initializing" gehaltenen Bausteine
     * nachsprechen („Ready" ist da) — Reihenfolge je Baustein wie [enqueue]:
     * Anruf-Route ([speakInCall], fail-soft) → Sprache ([vorleseSpracheSetzen])
     * → speak mit QUEUE_ADD und der Bubble-ID als Utterance-ID. Aeltere als
     * ~8 s ([SPEECH_WARTE_TIMEOUT_MS]) verwirft [SpeechBausteinWarteschlange.abholen]
     * ehrlich (Befund: nach ~8 s verwerfen).
     */
    private fun warteBausteineSprechen(engine: TextToSpeech) {
        warte.abholen(System.currentTimeMillis()).forEach { baustein ->
            if (baustein.speakInCall) applyInCallUsage(engine)
            vorleseSpracheSetzen(engine)
            runCatching {
                engine.speak(
                    baustein.text,
                    TextToSpeech.QUEUE_ADD,
                    null,
                    baustein.messageId.toString(),
                )
            }
        }
    }

    /**
     * W33 L20 (Kind 1): 8-s-Verwerf-Timer der Warteschlange — kommt „Ready"
     * binnen ~8 s nicht, werden alle gehaltenen Bausteine verworfen (kein
     * ewig wartender Kandidat). Einmal geplant reicht: der Zustand
     * entscheidet beim Feuern (Initializing → leeren, sonst verfällt).
     */
    private fun warteVerwerfTimerPlanen() {
        if (warteTimerGeplant) return
        warteTimerGeplant = true
        mainHandler.postDelayed(
            {
                warteTimerGeplant = false
                if (stateFlow.value is ChatSpeechState.Initializing) warte.leeren()
            },
            SPEECH_WARTE_TIMEOUT_MS,
        )
    }

    /**
     * W25: die laufende/nächste Ausgabe über die Gesprächs-Route spielen
     * (USAGE_VOICE_COMMUNICATION + CONTENT_TYPE_SPEECH) — NUR nach einem
     * ANGESETZTEN Route-Wechsel (CallAudioRoute.isRouted). Fail-soft:
     * misslingt der Attribute-Wechsel, spricht die Engine eben in der
     * bisherigen Route weiter (die Anruf-Behandlung stirbt nie daran).
     */
    private fun applyInCallUsage(engine: TextToSpeech) {
        if (engineInCallUsage) return
        val applied = runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }.isSuccess
        if (applied) engineInCallUsage = true
    }

    /** W25: Engine-Usage auf die Medien-Route zurück (Anruf-Ende, fail-soft). */
    fun restoreMediaUsage() {
        if (!engineInCallUsage) return
        val engine = tts
        val applied = engine != null && runCatching {
            engine
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
        }.isSuccess
        if (applied) engineInCallUsage = false
    }

    /**
     * W16 B2 (Fixliste 31, Agenten-Richtung): die Agenten-Antwort als
     * AUDIO-DATEI erzeugen (TextToSpeech.synthesizeToFile) — die WA-Voice-
     * Bubble ([VoiceBubbleAgentTts] in VoiceBubbleWidget.kt) spielt sie danach
     * wie eine echte Sprachnachricht (Wellenform + Dauer aus dem Audio, keine
     * Deko-Fakes). Ergebnis je msgId app-privat gecachet (cache/voice_tts/,
     * Galerie-Verbot unberührt) — erneutes Play ist sofort bereit.
     *
     * [onReady] = Main-Thread-Callback; null = Engine fehl/Datei nicht
     * erzeugt (die Bubble zeigt den ehrlichen Nicht-verfügbar-Text).
     * Mehrere Anfragen je msgId sind erlaubt: alle Callbacks feuern einmal.
     */
    fun synthesizeMessageFile(
        context: Context,
        messageId: Long,
        text: String,
        onReady: (String?) -> Unit,
    ) {
        if (text.isBlank()) {
            onReady(null)
            return
        }
        val dir = File(context.cacheDir, SYNTH_DIR)
        val target = File(dir, "tts-$messageId.wav")
        if (target.exists() && target.length() > 0) {
            onReady(target.absolutePath)
            return
        }
        ensure(context)
        if (stateFlow.value is ChatSpeechState.Failed) {
            onReady(null)
            return
        }
        val engine = tts
        if (engine == null) {
            onReady(null)
            return
        }
        synchronized(synthLock) {
            synthTargets[messageId] = target
            synthCallbacks.getOrPut(messageId) { mutableListOf() }.add(onReady)
        }
        val started = runCatching {
            dir.mkdirs()
            // Alte Teildatei löschen (Neu-Erzeugung gewinnt, kein gemischter Stand).
            target.delete()
            engine.synthesizeToFile(
                text,
                Bundle(),
                target,
                "$SYNTH_PREFIX$messageId",
            )
        }.getOrDefault(TextToSpeech.ERROR)
        // Sofortiger Start-Fail (z. B. Synthese abgewiesen): Callbacks ehrlich
        // beenden statt sie an der Registrierung zu binden.
        if (started != TextToSpeech.SUCCESS) {
            deliverSynthResult(messageId, null)
        }
    }

    /** Synthese-Ergebnis je msgId ausliefern (Callbacks räumen, Main-Thread). */
    private fun deliverSynthResult(messageId: Long, path: String?) {
        val callbacks: List<(String?) -> Unit> = synchronized(synthLock) {
            synthTargets.remove(messageId)
            synthCallbacks.remove(messageId).orEmpty()
        }
        if (callbacks.isEmpty()) return
        mainHandler.post {
            callbacks.forEach { callback ->
                runCatching { callback(path) }
            }
        }
    }

    /**
     * Alles stoppen (Speaking-Chip-Tap): laufende Ausgabe bricht ab, die
     * Queue wird geleert, alle Chips verschwinden über die Callbacks.
     */
    fun stopAll() {
        runCatching { tts?.stop() }
        // W33 L20: haltende Bausteine („Initializing") werden NICHT später
        // nachgesprochen, wenn der Inhalt je Bubble ohnehin gestoppt wurde.
        warte.leeren()
        speakingFlow.value = emptySet()
    }

    /** Aufräumen (App-Ende/Tests) — danach startet ensure() neu. */
    fun shutdown() {
        synchronized(lock) {
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            stateFlow.value = ChatSpeechState.Idle
            speakingFlow.value = emptySet()
            // W33 L20: haltende Bausteine + Verwerf-Timer-Zustand räumen.
            warte.leeren()
            warteTimerGeplant = false
            engineInCallUsage = false  // W25: Neustart = frische Medien-Route
        }
        // W16 B2: wartende Synthese-Callbacks ehrlich beenden (kein Hängen).
        val pending: List<Pair<Long, List<(String?) -> Unit>>> = synchronized(synthLock) {
            val drained = synthCallbacks.map { it.key to it.value.toList() }
            synthCallbacks.clear()
            synthTargets.clear()
            drained
        }
        pending.forEach { (messageId, callbacks) ->
            mainHandler.post {
                callbacks.forEach { callback ->
                    runCatching { callback(null) }
                }
            }
        }
    }
}
