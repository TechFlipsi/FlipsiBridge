package com.hermesandroid.bridge.wear

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.hermesandroid.bridge.BuildConfig
import com.hermesandroid.bridge.wearcontract.TcpFrameCodec
import com.hermesandroid.bridge.wearcontract.WearTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * W30 M1 (Lane P) — DRILL-Transport Handy-Seite (Design-SSOT §1/§3/§4,
 * Debug-only): ein ServerSocket auf 127.0.0.1:[TcpFrameCodec]-Welt-Port
 * [WearSyncRules.TCP_DRILL_PORT] (8792), Frames + Dateien über EINEN Socket
 * mit dem [TcpFrameCodec] (Längen-präfixierte Binärframes, ~64 KB
 * Socket-Stücke — reine Schreib-Fragmentierung, der Empfänger reassembliert
 * via [TcpFrameCodec.FrameAssembler]).
 *
 * Drill-Zweck (Spec §1): die Uhr-App läuft im Wear-Emulator — ihr Socket-Ziel
 * „10.0.2.2:8792“ ist aus Emulator-Sicht der HOST-Loopback; die
 * adb-forward-Kette („adb -s emulator-5556 forward tcp:8792 tcp:8792“ →
 * Handy-Verband des Drill-Laufs) leitet genau diesen Host-Port auf den
 * handys-seitigen ServerSocket 127.0.0.1:8792 (dieser Transport) — SYNC-
 * LOGIK bleibt transport-unabhängig, nur die Bytes reisen per TCP.
 *
 * Konvention für EINEN Socket, ZWEI Kanäle (Quer-Pflicht an die Uhr-Seite —
 * Lane W, Drill-Kill-Verband Karte §9.10):
 * - JSON-Frames (Contract §2): fileId = [FRAME_TAG_JSON] („frame“), Payload =
 *   UTF-8-JSON eines Frames.
 * - Dateien (Contract §3): fileId = clientMsgId (Uhr→Handy) bzw. serverMsgId
 *   (Handy→Uhr), Payload = rohe Datei-Bytes.
 *   fileId != [FRAME_TAG_JSON] → onFile; sonst → onFrame.
 *
 * Aktivierung ([useTcpDrill]-Verband, Muster fb_debug_trust_drill der Karte
 * §6.8): BuildConfig.DEBUG UND Settings.Global „wear_drill_tcp“ == 1 —
 * DOPPELT verriegelt, OFF by default; im RELEASE-Zweig fällt der Riegel auf
 * false → start() ist ein NO-OP (kein Socket-Bind, kein Listener — nie im
 * Release aktiv). Der Riegel deckt NUR diesen Drill-Socket, NIEMALS den
 * NSC-Verband und NIEMALS den Relay-Pin-Verband.
 */
class TcpServerTransport(private val context: Context) : WearTransport, WearConnectAware {

    companion object {
        private const val TAG = "WearTcpDrill"

        /**
         * Drill-Bind-Adresse FEST-IPv4 (W30 W10 Lane Q, Soll-Stelle): das
         * LITERAL statt [InetAddress.getLoopbackAddress]-Runtime-Auflösung —
         * am Drill-Emulator löste die Runtime-Auflösung zu einem ::1-only
         * Listener auf (procnet tcp6 LISTEN ::1:8792, 0 tcp4-Zeilen:
         * w9 lg9_5556_procnet_a_vor.txt; drill3 Logcat „Uhr-Socket /::1
         * verbunden“), den der adb-forward-Zug (adbd device-seitig: IPv4
         * ZUERST, IPv6 nur als Fallback — adb sysdeps/posix/network.cpp
         * [network_loopback_client]) nur per Fallback-Tour erreichte. Der
         * IPv4-Literal bindet deterministisch AF_INET; Loopback-ONLY bleibt.
         */
        const val IPV4_LOOPBACK = "127.0.0.1"

        /** fileId-TAG der JSON-Frames im Drill-Socket (siehe Klassen-KDoc). */
        const val FRAME_TAG_JSON = "frame"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override var onFrame: ((String) -> Unit)? = null
    override var onFile: ((String, ByteArray) -> Unit)? = null
    override var onConnectionChanged: ((Boolean) -> Unit)? = null

    private val server = AtomicReference<ServerSocket?>(null)
    private val client = AtomicReference<Socket?>(null)
    private val connectionActive = AtomicBoolean(false)

    override val isConnected: Boolean
        get() = connectionActive.get()

    // ── Lebenszyklus ────────────────────────────────────────────────────────

    override fun start() {
        if (!runCatching { WearSyncRules.useTcpDrill(BuildConfig.DEBUG, readDrillFlag()) }.getOrDefault(false)) {
            Log.i(TAG, "Drill aus (DEBUG=${BuildConfig.DEBUG}, Flag=${runCatching { readDrillFlag() }.getOrDefault(-1)}) — Transport no-op")
            return
        }
        if (server.get() != null) return
        scope.launch {
            try {
                ServerSocket().use { serverSocket ->
                    serverSocket.reuseAddress = true
                    // W30 W10 (Lane Q): FEST-IPv4-Loopback statt Runtime-Auflösung
                    // ([IPV4_LOOPBACK]-KDoc: getLoopbackAddress endete am Emu auf
                    // ::1-only, 0 tcp4-Zeilen). Literal „127.0.0.1“ parst ohne DNS
                    // zu einem Inet4Address; der require dokumentiert die
                    // IPv4-Garantie bind-Zeit-fest und schlägt laut (fail-loud im
                    // Drill-Kontext) statt still auf einem anderen Adressfamilien-
                    // Listener zu landen. NICHT 0.0.0.0 — Loopback-ONLY bleibt.
                    val bindAddress = InetAddress.getByName(IPV4_LOOPBACK)
                    require(bindAddress is Inet4Address) {
                        "Drill-Bind-Verband: „$IPV4_LOOPBACK“ löste nicht zu Inet4Address auf (${bindAddress.javaClass.simpleName})"
                    }
                    serverSocket.bind(InetSocketAddress(bindAddress, WearSyncRules.TCP_DRILL_PORT))
                    server.set(serverSocket)
                    Log.i(
                        TAG,
                        "Drill-ServerSocket ${serverSocket.inetAddress?.hostAddress}:${WearSyncRules.TCP_DRILL_PORT} " +
                            "offen (${serverSocket.inetAddress?.javaClass?.simpleName}) — warte auf Uhr (10.0.2.2-Kette)",
                    )
                    while (coroutineContext.isActive) {
                        val socket = serverSocket.accept()
                        serve(socket)
                    }
                }
            } catch (e: Exception) {
                if (scope.isActive) {
                    Log.i(TAG, "Drill-Socket-Ende: ${e.message?.take(64)}")
                }
            }
        }
    }

    override fun stop() {
        connectionActive.set(false)
        onConnectionChanged?.invoke(false)
        runCatching { client.get()?.close() }
        runCatching { server.get()?.close() }
        server.set(null)
        scope.cancel()
        Log.i(TAG, "Drill-ServerSocket gestoppt")
    }

    // ── Socket-Durchgang (EIN Client — Drill-Verband) ───────────────────────

    private suspend fun serve(socket: Socket) {
        client.set(socket)
        connectionActive.set(true)
        onConnectionChanged?.invoke(true)
        Log.i(TAG, "Uhr-Socket ${socket.inetAddress} verbunden (Drill-Kette aktiv)")
        try {
            socket.getInputStream().use { input ->
                val assembler = TcpFrameCodec.FrameAssembler()
                val buffer = ByteArray(16 * 1024)
                while (connectionActive.get()) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    if (read == 0) continue
                    val frames = assembler.feed(buffer.copyOf(read))
                    for (frame in frames) deliver(frame)
                }
            }
        } catch (e: TcpFrameCodec.WearFrameFormatException) {
            Log.w(TAG, "Drill-Frame-Bruch: ${e.message} — Socket-Bestand verworfen")
        } catch (e: Exception) {
            if (connectionActive.get()) Log.w(TAG, "Drill-Socket-Ende: ${e.message?.take(80)}")
        } finally {
            connectionActive.set(false)
            onConnectionChanged?.invoke(false)
            client.compareAndSet(socket, null)
            runCatching { socket.close() }
            Log.i(TAG, "Uhr-Socket geschlossen")
        }
    }

    /** fileId-Konvention (siehe Klassen-KDoc): „frame“ → JSON, sonst Datei. */
    private fun deliver(frame: TcpFrameCodec.DecodedVoiceFrame) {
        if (frame.fileId == FRAME_TAG_JSON) {
            val json = String(frame.payload, Charsets.UTF_8)
            if (json.isNotBlank()) onFrame?.invoke(json)
        } else {
            onFile?.invoke(frame.fileId, frame.payload)
        }
    }

    // ── Senden ──────────────────────────────────────────────────────────────

    override fun sendFrame(json: String) {
        send(FRAME_TAG_JSON, json.toByteArray(Charsets.UTF_8))
    }

    override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
        send(fileId, bytes, done)
    }

    /** Ein Frame-Bit (JSON/Datei) an den aktuellen Socket; done = Zustell-Ende. */
    private fun send(fileId: String, payload: ByteArray, done: (Boolean) -> Unit = {}) {
        scope.launch {
            var delivered = false
            try {
                val socket = client.get()
                val output = socket?.getOutputStream()
                if (socket != null && output != null && socket.isConnected) {
                    TcpFrameCodec.encode(fileId, payload).let { frame ->
                        for (piece in TcpFrameCodec.chunkForSocketWrite(frame)) {
                            output.write(piece)
                        }
                        output.flush()
                    }
                    delivered = true
                }
            } catch (e: Exception) {
                Log.i(TAG, "Drill-Sendeverlust „$fileId“: ${e.message?.take(64)}")
            } finally {
                done(delivered)
            }
        }
    }

    /** Settings.Global „wear_drill_tcp“ (fail-soft; Emulator/Grenzfälle = 0). */
    private fun readDrillFlag(): Int =
        runCatching {
            Settings.Global.getInt(context.contentResolver, WearSyncRules.WEAR_DRILL_TCP_FLAG, 0)
        }.getOrDefault(0)
}
