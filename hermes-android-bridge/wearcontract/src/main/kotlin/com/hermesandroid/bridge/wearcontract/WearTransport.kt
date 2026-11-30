package com.hermesandroid.bridge.wearcontract

/**
 * Transport-Interface (Design-SSOT §4) — callback-basiert, kein Coroutinen-
 * Zwang: JSON-Frames (§2) und Dateien (§3) über EINE Abstraktion. Je Seite
 * EINE Implementierung (Handy: DataLayerTransportPhone + TcpServerTransport;
 * Uhr: DataLayerTransportWatch + TcpClientTransport). Die Drill-Auswahl über
 * BuildConfig.DEBUG + Systemprop `wear_drill_tcp` ist App-Sache (Welle 2)
 * und gehört NICHT in diesen Vertrag.
 */
interface WearTransport {

    /** true, solange der Transport sende-/empfangsfähig ist. */
    val isConnected: Boolean

    /** Startet den Transport (Verbindung bzw. Listener + Empfang). */
    fun start()

    /** Stoppt den Transport — nach der Rückkehr kommen keine Callbacks mehr. */
    fun stop()

    /** JSON-Frame empfangen (Gson-Payload je Frame-Spec §2). */
    var onFrame: ((String) -> Unit)?

    /** Komplette Datei empfangen (§3; fileId = clientMsgId bzw. serverMsgId). */
    var onFile: ((String, ByteArray) -> Unit)?

    /**
     * JSON-Frame senden (§2). Fire-and-forget: Fehler zeigen über [isConnected]
     * und ausbleibende Zustell-Ketten — kein Rückgabewert, kein Callback.
     */
    fun sendFrame(json: String)

    /**
     * Datei senden (§3): fileId = clientMsgId (Uhr→Handy) bzw. serverMsgId
     * (Handy→Uhr). done(true) = vollständig angekommen; done(false) =
     * Übertragung fehlgeschlagen (auch beim Abbruch zwischen start/stop).
     */
    fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit)
}
