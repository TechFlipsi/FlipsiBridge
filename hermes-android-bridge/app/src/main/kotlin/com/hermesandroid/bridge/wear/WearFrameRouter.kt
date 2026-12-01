package com.hermesandroid.bridge.wear

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.W2PKeyPresent
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend

/**
 * W30 M1 (Lane P) — Gson-Frame-Router der Handy-Seite (Karte §10: „kleiner
 * Frame-Router (Pattern when(frametype) analog RelayClient)“; Design-SSOT §2).
 *
 * :wearcontract bleibt serialisierungs-frei (Karte §5): JE App ein Gson —
 * hier genau EIN [Gson]-Default; Gson serialisiert/deserialisiert über die
 * Feldnamen der data classes = die VERBINDLICHEN Contract-Feldnamen
 * (clientMsgId/serverMsgId/hashBase64/…) reisen EXAKT so im JSON.
 *
 * Diskriminator ist das Feld `type` (je Frame TYPE-Konstante des Contractes);
 * ankommende Typen sind NUR die W2P-Frames (Uhr→Handy) — P2W-Frames und
 * Fremd-Typen der Handy-Seite verworfen (null), kein Doppel-Verband.
 */
object WearFrameRouter {

    private const val FIELD_TYPE = "type"

    private val gson = Gson()

    /** Serialisiert einen P2W-Frame (Phone→Watch) in den Contract-JSON. */
    fun toJson(frame: Any): String = gson.toJson(frame)

    /**
     * Dekodiert einen ankommenden JSON-Frame (Watch→Phone): die geparste
     * W2P-Data-Class; null = unbekannter/kaputter Frame (Aufrufer loggt
     * ehrlich und verwirft — KEINE Exception-Kette am Empfangs-Pfad).
     */
    fun fromJson(json: String): Any? {
        val obj = parseObject(json) ?: return null
        val type = runCatching { obj.get(FIELD_TYPE)?.takeIf { it.isJsonPrimitive }?.asString }
            .getOrNull() ?: return null
        return when (type) {
            W2PTextSend.TYPE -> gsonParse(obj, W2PTextSend::class.java)
            W2PVoiceSend.TYPE -> gsonParse(obj, W2PVoiceSend::class.java)
            W2PPlaybackRequest.TYPE -> gsonParse(obj, W2PPlaybackRequest::class.java)
            W2PReadUp.TYPE -> gsonParse(obj, W2PReadUp::class.java)
            // W30 M2-L [L6] Zustell-Pflicht: JE neuer Vertrags-Typ hat EINEN
            // Branch — ALLOWLIST ≠ ZUSTELLUNG. Die zwei W2P-Typen sind die
            // physisch zustellbaren (Uhr→Handy); die zwei P2W-Typen sind die
            // richtungs-Abwehr (P2W kehrt nicht zurück — Race-Verband Design
            // §6 verwirft still; hier nur explizit MAPPBAR, nie else-verworfen).
            W2PKeyPresent.TYPE -> gsonParse(obj, W2PKeyPresent::class.java)
            W2PPairEvent.TYPE -> gsonParse(obj, W2PPairEvent::class.java)
            P2WPairConfig.TYPE -> gsonParse(obj, P2WPairConfig::class.java)
            P2WMode.TYPE -> gsonParse(obj, P2WMode::class.java)
            else -> null
        }
    }

    /**
     * [L4]-Redaktion: der TYPE-Strand eines Frames OHNE Body-Inhalt
     * (Logcat-Pflicht: pairingCodeB64 & Co. landen NIE in einer Log-Zeile).
     * null/„?“-Form beim Aufrufer = unlesbarer Frame (Länge statt Inhalt).
     */
    fun peekType(json: String): String? {
        val obj = parseObject(json) ?: return null
        return runCatching { obj.get(FIELD_TYPE)?.takeIf { it.isJsonPrimitive }?.asString }
            .getOrNull()
    }

    private fun parseObject(json: String): JsonObject? =
        runCatching { JsonParser.parseString(json) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject

    /** Gson-Nachbau je Frame-Typ; null = verworfen (Feld-Fehler/Typ-Bruch). */
    private fun <T> gsonParse(obj: JsonObject, clazz: Class<T>): T? =
        runCatching { gson.fromJson(obj, clazz) }.getOrNull()

    /**
     * Allowlist der ROUTEbaren Typen (Drill-Diagnose-Verband, Welle 12):
     * [fromJson] = null kann „fremder Typ" ODER „bekannter Typ mit kaputtem
     * Feld" bedeuten — die SyncEngine trennt die Ursachen am Log (Jäger2
     * NIEDRIG: „kein W2P-Typ"-Fehletikette beim Feld-Bruch).
     */
    private val knownTypes =
        setOf(
            W2PTextSend.TYPE,
            W2PVoiceSend.TYPE,
            W2PPlaybackRequest.TYPE,
            W2PReadUp.TYPE,
            W2PKeyPresent.TYPE,
            W2PPairEvent.TYPE,
            P2WPairConfig.TYPE,
            P2WMode.TYPE,
        )

    /** true = der Typ-Strand ist ein BEKANNTER (route-barer) Frametyp. */
    fun isKnownType(json: String): Boolean {
        val type = peekType(json) ?: return false
        return type in knownTypes
    }
}
