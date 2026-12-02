package com.hermesandroid.bridge.wear

import android.util.Log
import com.hermesandroid.bridge.wearcontract.TcpFrameCodec
import com.hermesandroid.bridge.wearcontract.WearTransport
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * W30 M1 (Lane W): TCP-DRILL-Transport der Uhr (Debug-only, Brief Punkt 1).
 *
 * Protokoll: EIN Socket (Drill-Port-SSOT 8792 über adb-forward), Frames UND
 * Dateien als Längen-präfixierte Binärframes ([TcpFrameCodec]) im selben
 * Strom:
 * - JSON-Frame  → fileId = [FILE_ID_JSON_FRAME] (RESERVIERTE Kennung),
 *   Payload = UTF-8-Frame-JSON.
 * - Voice-Datei → fileId = clientMsgId/serverMsgId, Payload = AAC/M4A-Bytes.
 * Reservierte Kennung + echte msgIds: der Handy-Drill-Transport
 * (TcpServerTransport, Lane P) reserviert „frame“ (FRAME_TAG_JSON) — hier
 * GESPIEGELT (Quer-Konvention). Die Uhr-Ids tragen das Prefix „w“+Zeitstempel-
 * Nummer (newClientMsgId), die synthetischen Handy-Ids „local-“ — beides
 * kann nie mit „frame“ kollidieren.
 *
 * Aktivierung ([drillOn]): BuildConfig.DEBUG && Settings.Global
 * „wear_drill_tcp“ == 1 — die Werkzeug-Fabrik ([WearTransportFactory]) setzt
 * das zusammen; der Transport prüft [drillOn] defensiv NOCHMALS bei `start()`
 * (Release NO-OP, kein Socket, kein Thread). Ziel: 10.0.2.2 = Host-Loopback
 * aus Uhremulator-Sicht → `adb -s emulator-5556 forward tcp:8792 tcp:8792`
 * → TcpServerTransport (127.0.0.1:8792) am Handy. Raw-Socket: KEINE NSC-
 * Berührung (binärer Frame-Strom; Cleartext-Konfig bleibt unberührt).
 *
 * W30 M1 Lane J — AUTO-RECONNECT (Bug 2, Drill-3-Beweis: nach Handy-Neustart
 * verband NUR ein Uhr-Relaunch; 90-s-Fenster + 6,5-min-Hintergrund ohne
 * EST): [runLoop] läuft als Runden-Loop — Verbindungsabbruch oder fehlender
 * Server starten die nächste Runde mit [backoffMs]-Pause (300 → 600 →
 * 1200 → 2400, Deckel 5 s). Jede ESTABLISHED-Session resettet den Backoff.
 * Zustands-Übergänge bleiben ÜBERGANGS-weise: true nur beim Connect-Erfolg,
 * false nur nach einer lebenden Session — ein Round-Start ohne Session löst
 * KEINEN false-Callback aus (keine Doppel-Zeilen in der UI). stop() bricht
 * Loop und Warteschleife; danach keine Aufrufe mehr. Senden ist single-writer
 * ([sendLock]) — Frames und File-Frames dürfen sich nicht im Strom
 * verheddern.
 */
class TcpClientTransport(
    private val host: String,
    private val port: Int,
    private val drillOn: Boolean = true,
    /**
     * W31-R1 Verbands-SEAM: der Send-Verband. null (Betrieb) baut einen sole
     * Send-Faden („wear-tcp-drill-send“). Beweis W31-R1: Der Write lief direkt
     * auf dem Aufrufer-Faden — je Composer-Send warf Android
     * NetworkOnMainThreadException (Uhr-Logcat „sendFrame-Verlust: …“ ×3,
     * Re-Drill ST2=0: der w2p_text-Frame erreichte die Phone-Maschine nie,
     * obwohl die Kette EST war). Der SEAM lässt JVM-Tests den Send-Verband
     * synchron nachbilden (Executor { it.run() }) und zeichnet den Faden.
     */
    sendExecutor: Executor? = null,
) : WearTransport, WearConnectionAware {

    companion object {
        private const val TAG = "WearTcpDrill"

        /**
         * Reservierte fileId für JSON-Frames im Mischstrom — IDENTISCH zum
         * Handy-Drill-Transport (TcpServerTransport.FRAME_TAG_JSON = „frame“,
         * Lane P-Quer-Konvention, gespiegelt).
         */
        const val FILE_ID_JSON_FRAME = "frame"

        /** Connect-Timeout der Drill-Kette (ms). */
        private const val CONNECT_TIMEOUT_MS = 5_000

        /** Lese-Puffer je Socket-Zug. */
        private const val READ_BUFFER_BYTES = 8 * 1024

        /**
         * Basis-Backoff des Auto-Reconnect-Loops (ms) — Dokumentations-Muster
         * der Handy-ReconnectPolicy (exponentiell shl, Deckel-Coercion):
         * 300 → 600 → 1200 → 2400 → Deckel.
         */
        const val BACKOFF_BASE_MS = 300L

        /** Backoff-Deckel (~5 s): Ruhe-Abstand der Loops nach dem ersten Fehlschlag. */
        const val BACKOFF_CAP_MS = 5_000L

        /** Backoff je Fehl-Runde (attempt 0-based): 300/600/1200/2400, Deckel
         *  [BACKOFF_CAP_MS] ab attempt >= 4 (keine Zwischenstufe 4800 unter dem
         *  Deckel — Deckelwert steht ab Stufe 4 vertragskonform an). */
        fun backoffMs(attempt: Int): Long {
            val a = attempt.coerceIn(0, 16)
            return if (a >= 4) BACKOFF_CAP_MS else BACKOFF_BASE_MS shl a
        }
    }

    override val isConnected: Boolean get() = connected

    override var onFrame: ((String) -> Unit)? = null

    override var onFile: ((String, ByteArray) -> Unit)? = null

    /** Transition-Callback (VM bindet — Verbindungsweg für die UX-Zeilen). */
    override var onConnectionChanged: ((Boolean) -> Unit)? = null

    private val sendLock = Any()

    /**
     * W31-R1 Send-Verband: sole Writer-Faden (Betrieb) oder injizierter
     * Executor (JVM-Test-SEAM). Der Write ist IO-Arbeit — Android verweigert
     * ihn auf dem Main-Faden (NetworkOnMainThreadException, Beweis W31-R1):
     * der Composer-Send (Main-Faden) gibt nur an, der Write läuft hier.
     * FADENSERIELL (ein Writer) — die single-writer-Konvention (KDoc oben)
     * bleibt, [sendLock] bleibt als Verbands-Sicherheit für writeChunks.
     */
    private val sendQueue: Executor =
        sendExecutor ?: Executors.newSingleThreadExecutor { r -> Thread(r, "wear-tcp-drill-send") }

    @Volatile
    private var connected = false

    @Volatile
    private var stopped = false

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var out: OutputStream? = null

    private var readerThread: Thread? = null

    override fun start() {
        if (!drillOn || stopped) {
            // Release NO-Op (oder doppeltes Starten): kein Socket, kein Thread.
            return
        }
        val thread = Thread({ runLoop() }, "wear-tcp-drill")
        readerThread = thread
        thread.start()
        Log.i(TAG, "Drill-Start → $host:$port (drillOn=$drillOn)")
    }

    override fun stop() {
        stopped = true
        connected = false
        closeSocket()
        readerThread?.takeIf { it !== Thread.currentThread() }?.join(500)
        readerThread = null
        // W31-R1: der Send-Verband gehört zum Lebensende — nach stop() kein
        // Aufruf mehr (Vertrags-KDoc). Nur der eigner ExecutorService (Betrieb)
        // wird runtergefahren; ein injizierter SEAM-Executor bleibt Eigentum
        // des Aufrufers.
        runCatching { (sendQueue as? ExecutorService)?.shutdownNow() }
    }

    override fun sendFrame(json: String) {
        val output = out ?: run {
            // Lane J (Bug 1/Beweis Drill-3): Sendeverluste dürfen NICHT still
            // verschluckt werden — der Verlustort (offline vs. Write-Fehler) ist
            // im Uhr-Logcat lesbar, statt nur als TX-Queue-Null-Rätsel.
            Log.w(TAG, "sendFrame verworfen (offline, out=null): ${json.take(40)}")
            return
        }
        try {
            val frame = TcpFrameCodec.encode(
                FILE_ID_JSON_FRAME,
                json.toByteArray(Charsets.UTF_8),
            )
            // W31-R1: Write auf dem Send-Verband, NICHT auf dem Aufrufer-Faden
            // (NetworkOnMainThreadException-Beweis). Der Verlust-Log kommt aus
            // [runOnSend] mit dem selben Text wie hergebracht.
            runOnSend("sendFrame") { writeChunks(output, frame) }
        } catch (e: Exception) {
            // Encode-Bruch (kein IO): ehrlich loggen, wie hergebracht.
            Log.w(TAG, "sendFrame-Verlust: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
        }
    }

    override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        val output = out ?: run {
            Log.w(TAG, "sendFile verworfen (offline, out=null): $fileId (${bytes.size} B)")
            done(false)
            return
        }
        try {
            val frame = TcpFrameCodec.encode(fileId, bytes)
            runOnSend("sendFile „$fileId“", onLoss = { done(false) }) {
                writeChunks(output, frame)
                done(true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendFile-Verlust „$fileId“: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            done(false)
        }
    }

    /**
     * W31-R1: Ein Send-Zug auf dem Send-Verband. Der catch-Einband loggt den
     * Verlust-Text im hergebrachten Format ([label]-Verlust: Ex: msg) und ruft
     * [onLoss] (sendFile: done(false) — „done = Zustell-Ende“, Vertrags-KDoc:
     * der Callback kommt JE Send, auch beim Verlust).
     */
    private fun runOnSend(label: String, onLoss: (Exception) -> Unit = {}, block: () -> Unit) {
        sendQueue.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "$label-Verlust: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
                onLoss(e)
            }
        }
    }

    // ── Intern ──────────────────────────────────────────────────────────────

    /**
     * Runden-Loop (Lane J — Bug 2): Verbindungs-Runde starten, Session bis
     * Bruch lesen, bei Fehl-Runde mit [backoffMs]-Pause die nächste Runde.
     * Der Backoff läuft in 50-ms-Scheiben, damit stop() die Warteschleife
     * spätestens nach 50 ms schneidet. Der Versuch-Zähler resetet nach einer
     * ESTABLISHED-Session (Verbindung stand lange genug für eine Runde).
     */
    private fun runLoop() {
        val assembler = TcpFrameCodec.FrameAssembler()
        var attempt = 0
        while (!stopped) {
            if (attempt > 0) sleepBackoff(attempt - 1)
            if (stopped) break
            val roundConnected = connectAndRead(assembler)
            if (stopped) break
            attempt = if (roundConnected) 0 else attempt + 1
        }
    }

    /** Backoff-Pause in 50-ms-Scheiben (stop() bricht jede Scheibe). */
    private fun sleepBackoff(attemptIndex: Int) {
        var remaining = backoffMs(attemptIndex)
        while (remaining > 0 && !stopped) {
            val slice = if (remaining > 50) 50 else remaining
            Thread.sleep(slice)
            remaining -= slice
        }
    }

    /**
     * EIN Verbindungs-Spiel (Connect → EST → Lesen bis Bruch). Rückgabe true,
     * wenn die Runde ESTABLISHED war (Session stand) — false bei reinem
     * Connect-Fehlschlag. Alle Übergangs-Callbacks bleiben ÜBERGANGS-weise
     * (true je Connect-Erfolg, false je Session-Ende einer lebenden Session).
     */
    private fun connectAndRead(assembler: TcpFrameCodec.FrameAssembler): Boolean {
        // Assembler-Reset JE Runde (Jäger3 F4): ein Strom-Bruch mid-frame darf
        // den Teil-Frame nicht in die NÄCHSTE Verbindung verkleben — die KDoc
        // des Assemblers verlangt nach einem Bruch erst [reset], die Maschine
        // leistet den Verband JE Verbindung (sonst heilt der Loop NIE).
        assembler.reset()
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            if (stopped) {
                // stop() trug sich während des Connects ein: sofort zurück, KEIN
                // connect-Callback mehr (Vertrags-KDoc: nach stop() nichts mehr).
                runCatching { s.close() }
                return false
            }
            socket = s
            out = s.getOutputStream()
            connected = true
            onConnectionChanged?.invoke(true)
            val buffer = ByteArray(READ_BUFFER_BYTES)
            val input = s.getInputStream()
            while (connected && !s.isClosed && !stopped) {
                val n = input.read(buffer)
                if (n <= 0) break
                for (frame in assembler.feed(buffer.copyOfRange(0, n))) {
                    dispatchFrame(frame)
                }
            }
            return true
        } catch (ignored: Exception) {
            // Kein Server / Verbindung weg / Abbruch: fail-soft — die Runde
            // war nie ESTABLISHED → Retry mit Backoff (siehe runLoop-KDoc).
            return false
        } finally {
            val wasConnected = connected
            connected = false
            closeSocket()
            if (wasConnected) {
                onConnectionChanged?.invoke(false)
            }
        }
    }

    private fun dispatchFrame(frame: TcpFrameCodec.DecodedVoiceFrame) {
        if (stopped) return
        if (frame.fileId == FILE_ID_JSON_FRAME) {
            try {
                onFrame?.invoke(String(frame.payload, Charsets.UTF_8))
            } catch (ignored: Exception) {
                Log.w(TAG, "onFrame-Callback fehlgeschlagen: ${ignored.message}")
            }
        } else {
            try {
                onFile?.invoke(frame.fileId, frame.payload)
            } catch (ignored: Exception) {
                Log.w(TAG, "onFile-Callback fehlgeschlagen: ${ignored.message}")
            }
        }
    }

    /** Ein Socket-Schreiben je Frame (in 64-KB-Stücken — [[TcpFrameCodec.chunkForSocketWrite]]). */
    private fun writeChunks(output: OutputStream, frame: ByteArray) {
        synchronized(sendLock) {
            for (piece in TcpFrameCodec.chunkForSocketWrite(frame)) {
                output.write(piece)
            }
            output.flush()
        }
    }

    @Synchronized
    private fun closeSocket() {
        try {
            socket?.close()
        } catch (ignored: Exception) {
            // Doppelt-Close/Unterbrechung: fail-soft.
        }
        socket = null
        out = null
    }
}

/**
 * Erweiterung der Uhren-Transporte um den Verbindungs-Callback (Vertrag §4
 * kennt nur isConnected — Callback-Ziel für ViewModel/UX). Name/Signatur
 * GESPIEGELT zur Handy-Seite (WearConnectAware.onConnectionChanged, Lane P)
 * für Quer-Lesbarkeit; bewusst EIGENES Interface im wear-Modul (kein App-
 * Abhängigkeits-Kauf).
 */
interface WearConnectionAware {
    /** true→false→true … je Verbindungs-Übergang; nach [stop] keine Aufrufe mehr. */
    var onConnectionChanged: ((Boolean) -> Unit)?
}
