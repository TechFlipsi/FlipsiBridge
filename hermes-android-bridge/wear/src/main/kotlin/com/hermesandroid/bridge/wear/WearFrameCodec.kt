package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.AgentStatusInfo
import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.P2WChatDelta
import com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WOfflineHint
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.P2WPinConfig
import com.hermesandroid.bridge.wearcontract.P2WVoiceReady
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.W2PKeyPresent
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend

/**
 * W30 M1 (Lane W): Frame-Spiegel je App-Seite (Design-SSOT §2 — Gson wäre der
 * Spec-Weg, siehe [WireJson]-KDoc für die FARBVERBOT-Begründung; dieser Spiegel
 * legt exakt denselben Draht: `type`-Diskriminator + verbindliche Feldnamen).
 *
 * Richtung Uhr→Handy (W2P): [encodeTextSend]/[encodeVoiceSend]/
 * [encodePlaybackRequest]/[encodeReadUp].
 * Richtung Handy→Uhr (P2W): [decode] — null bei unbekanntem/kaputtem Frame
 * (fail-soft, nie Crash); [decodeW2P] ist der Gegenläufer für die JVM-Tests
 * und den Drill-Harness (Echo-Server prüft damit die gesendeten Frames).
 */
object WearFrameCodec {

    // ── W2P (Uhr → Handy) ───────────────────────────────────────────────────

    /** Nutzer-Text (§2 W2PTextSend). */
    fun encodeTextSend(clientMsgId: String, text: String): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PTextSend.TYPE,
                "clientMsgId" to clientMsgId,
                "text" to text,
            ),
        )

    /** Voice-Handshake (§2 W2PVoiceSend) — Datei folgt über den Datei-Kanal. */
    fun encodeVoiceSend(clientMsgId: String, mime: String, sizeBytes: Long): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PVoiceSend.TYPE,
                "clientMsgId" to clientMsgId,
                "mime" to mime,
                "sizeBytes" to sizeBytes,
            ),
        )

    /** Uhr will Voice hören (§2 W2PPlaybackRequest). */
    fun encodePlaybackRequest(serverMsgId: String): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PPlaybackRequest.TYPE,
                "serverMsgId" to serverMsgId,
            ),
        )

    /** Auf Uhr gelesen (§2 W2PReadUp). */
    fun encodeReadUp(serverMsgId: String): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PReadUp.TYPE,
                "serverMsgId" to serverMsgId,
            ),
        )

    /** [W30 M2-L] Schlüssel-Vorlage (§4 W2PKeyPresent) — NUR pubs, Hex-Norm /key_publish. */
    fun encodeKeyPresent(deviceId: String, ikPubHex: String, spkPubHex: String): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PKeyPresent.TYPE,
                "deviceId" to deviceId,
                "ikPubHex" to ikPubHex,
                "spkPubHex" to spkPubHex,
            ),
        )

    /** [W30 M2-L] Guide-Station (§4 W2PPairEvent) — detail=null → Feld weggelassen. */
    fun encodePairEvent(step: String, ok: Boolean, detail: String? = null): String =
        WireJson.write(
            WireJson.obj(
                "type" to W2PPairEvent.TYPE,
                "step" to step,
                "ok" to ok,
                "detail" to detail,
            ),
        )

    /**
     * P2W-Frames dekodieren (Handy → Uhr): P2WChatSnapshot / P2WChatDelta /
     * P2WVoiceReady / P2WPinConfig / P2WOfflineHint — null = unbekannt oder
     * kaputt (Aufrufer verwirft still).
     */
    fun decode(json: String): Any? {
        val root = WireJson.parseObject(json) ?: return null
        return when (root["type"] as? String) {
            P2WChatSnapshot.TYPE -> P2WChatSnapshot(
                agent = readAgent(root[KEY_AGENT]),
                msgs = readMsgs(root["msgs"]),
            )
            P2WChatDelta.TYPE -> P2WChatDelta(
                agent = readAgent(root[KEY_AGENT]),
                add = readMsgs(root["add"]),
                upd = readMsgs(root["upd"]),
            )
            P2WVoiceReady.TYPE -> P2WVoiceReady(
                serverMsgId = asString(root["serverMsgId"]) ?: "",
                mime = asString(root["mime"]) ?: "",
                sizeBytes = asLong(root["sizeBytes"]),
            )
            P2WPinConfig.TYPE -> P2WPinConfig(
                active = asBool(root["active"]),
                hashBase64 = asString(root["hashBase64"]),
                saltBase64 = asString(root["saltBase64"]),
                iterations = asInt(root["iterations"]),
            )
            P2WOfflineHint.TYPE -> P2WOfflineHint(
                reason = asString(root["reason"]) ?: "",
            )
            P2WPairConfig.TYPE -> P2WPairConfig(
                relayUrl = asString(root["relayUrl"]) ?: "",
                pairingCodeB64 = asString(root["pairingCodeB64"]),
                agentId = asString(root["agentId"]) ?: "",
                alias = asString(root["alias"]) ?: "",
            )
            P2WMode.TYPE -> P2WMode(
                mode = asString(root["mode"]) ?: "",
            )
            else -> null
        }
    }

    /**
     * W2P-Frames dekodieren (Uhr → Handy; JVM-Tests + Drill-Echo-Harness):
     * W2PTextSend / W2PVoiceSend / W2PPlaybackRequest / W2PReadUp — wie
     * [decode]: null = unbekannt/kaputt.
     */
    fun decodeW2P(json: String): Any? {
        val root = WireJson.parseObject(json) ?: return null
        return when (root["type"] as? String) {
            W2PTextSend.TYPE -> W2PTextSend(
                clientMsgId = asString(root["clientMsgId"]) ?: "",
                text = asString(root["text"]) ?: "",
            )
            W2PVoiceSend.TYPE -> W2PVoiceSend(
                clientMsgId = asString(root["clientMsgId"]) ?: "",
                mime = asString(root["mime"]) ?: "",
                sizeBytes = asLong(root["sizeBytes"]),
            )
            W2PPlaybackRequest.TYPE -> W2PPlaybackRequest(
                serverMsgId = asString(root["serverMsgId"]) ?: "",
            )
            W2PReadUp.TYPE -> W2PReadUp(
                serverMsgId = asString(root["serverMsgId"]) ?: "",
            )
            W2PKeyPresent.TYPE -> W2PKeyPresent(
                deviceId = asString(root["deviceId"]) ?: "",
                ikPubHex = asString(root["ikPubHex"]) ?: "",
                spkPubHex = asString(root["spkPubHex"]) ?: "",
            )
            W2PPairEvent.TYPE -> W2PPairEvent(
                step = asString(root["step"]) ?: "",
                ok = asBool(root["ok"]),
                detail = asString(root["detail"]),
            )
            else -> null
        }
    }

    /**
     * Billiger Blick auf EINEN Frame: serverMsgId, wenn es ein P2WVoiceReady
     * ist (Datei-Handshake für den DataLayer-Kanal; sonst null). Der
     * Transport nutzt es, um die ankommende Kanal-Datei zuzuordnen.
     */
    fun peekFileHandshakeId(json: String): String? =
        (decode(json) as? P2WVoiceReady)?.serverMsgId

    // ── Eingebettete Strukturen lesen ───────────────────────────────────────

    private const val KEY_AGENT = "agent"

    private fun readAgent(value: Any?): AgentStatusInfo {
        val map = asObj(value)
        return AgentStatusInfo(
            working = asBool(map?.get("working")),
            label = asString(map?.get("label")),
        )
    }

    private fun readMsgs(value: Any?): List<ChatMsgInfo> =
        asList(value).mapNotNull { entry -> readMsg(entry) }

    private fun readMsg(value: Any?): ChatMsgInfo? {
        val map = asObj(value) ?: return null
        val voiceMap = asObj(map["voice"])
        val text = asString(map["text"])
        return if (text == null && voiceMap == null) {
            null // Weder Text noch Voice = nichts anzeigbares (defensiv überspringen)
        } else {
            ChatMsgInfo(
                serverMsgId = asString(map["serverMsgId"]) ?: "",
                fromUser = asBool(map["fromUser"]),
                ts = asLong(map["ts"]),
                text = text,
                state = asString(map["state"]) ?: "",
                voice = voiceMap?.let {
                    VoiceInfo(
                        mime = asString(it["mime"]) ?: "",
                        sizeBytes = asLong(it["sizeBytes"]),
                    )
                },
            )
        }
    }

    // ── Wert-Coercions (Gson-tolerant: fehlende = Default) ──────────────────

    private fun asString(value: Any?): String? = value as? String

    private fun asLong(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Double -> value.toLong()
        is Number -> value.toLong()
        else -> 0L
    }

    private fun asInt(value: Any?): Int = when (value) {
        is Int -> value
        is Long -> value.toInt()
        is Double -> value.toInt()
        is Number -> value.toInt()
        else -> 0
    }

    private fun asBool(value: Any?): Boolean = value as? Boolean ?: false

    private fun asList(value: Any?): List<*> = value as? List<*> ?: emptyList<Any?>()

    private fun asObj(value: Any?): Map<String, Any?>? =
        (value as? Map<*, *>)?.let { map ->
            LinkedHashMap<String, Any?>(map.size).apply {
                for ((k, v) in map) put(k.toString(), v)
            }
        }
}
