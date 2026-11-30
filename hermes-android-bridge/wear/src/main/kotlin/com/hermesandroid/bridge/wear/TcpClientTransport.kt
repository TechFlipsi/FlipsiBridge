package com.hermesandroid.bridge.wear

import android.util.Log
import com.hermesandroid.bridge.wearcontract.TcpFrameCodec
import com.hermesandroid.bridge.wearcontract.WearTransport
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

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
 * Kein Auto-Reconnect (Drill-Harness startet die App neu); Abbruch →
 * [onConnectionChanged](false) + sauberes Aufräumen. Senden ist single-writer
 * ([sendLock]) — Frames und File-Frames dürfen sich nicht im Strom verheddern.
 */
class TcpClientTransport(
    private val host: String,
    private val port: Int,
    private val drillOn: Boolean = true,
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
    }

    override val isConnected: Boolean get() = connected

    override var onFrame: ((String) -> Unit)? = null

    override var onFile: ((String, ByteArray) -> Unit)? = null

    /** Transition-Callback (VM bindet — Verbindungsweg für die UX-Zeilen). */
    override var onConnectionChanged: ((Boolean) -> Unit)? = null

    private val sendLock = Any()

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
    }

    override fun sendFrame(json: String) {
        val output = out ?: return
        try {
            val frame = TcpFrameCodec.encode(
                FILE_ID_JSON_FRAME,
                json.toByteArray(Charsets.UTF_8),
            )
            writeChunks(output, frame)
        } catch (ignored: Exception) {
            // Fire-and-forget (Vertrags-KDoc): Ausfall zeigt sich über isConnected.
        }
    }

    override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        val output = out ?: run {
            done(false)
            return
        }
        try {
            writeChunks(output, TcpFrameCodec.encode(fileId, bytes))
            done(true)
        } catch (ignored: Exception) {
            done(false)
        }
    }

    // ── Intern ──────────────────────────────────────────────────────────────

    private fun runLoop() {
        val assembler = TcpFrameCodec.FrameAssembler()
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            if (stopped) {
                // stop() trug sich während des Connects ein: sofort zurück, KEIN
                // connect-Callback mehr (Vertrags-KDoc: nach stop() nichts mehr).
                runCatching { s.close() }
                return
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
        } catch (ignored: Exception) {
            // Kein Server / Verbindung weg / Abbruch: fail-soft (log-only).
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
