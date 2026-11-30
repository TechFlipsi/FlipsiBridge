package com.hermesandroid.bridge.wearcontract

/**
 * Wear-Sync-Frames (Design-SSOT docs/w30-wear-sync-contract.md §2) — reine
 * data classes, Feldnamen VERBINDLICH (Gson-Spiegel je App; dieses Modul
 * selbst bleibt serialisierungs-frei — kein Gson im Haupt-Quellbereich).
 *
 * Diskriminator ist das Feld `type` je Frame (Konstante TYPE im Companion);
 * die drei eingebetteten Strukturen (ChatMsgInfo/VoiceInfo/AgentStatusInfo)
 * tragen KEIN `type`.
 */

// ── Eingebettete Strukturen ─────────────────────────────────────────────────

/**
 * Eine Chat-Nachricht aus Uhrensicht (§2). `state` ist das bestehende Chip-
 * Rang-Kurzel des Handy-Chats (ChatStatusRank-Welt: queued/delivered/read,
 * dazu `failed` aus dem Session-Sweep — Semantik-Spiegel in
 * [WearChatStoreRules]). `voice` ist nur die "hat Voice"-Markierung; die
 * Bytes fließen erst auf W2PPlaybackRequest über den Datei-Kanal (§3).
 * `text` ist null, wenn die Bubble reine Voice ist.
 */
data class ChatMsgInfo(
    val serverMsgId: String,
    val fromUser: Boolean,
    val ts: Long,
    val text: String?,
    val state: String,
    val voice: VoiceInfo?,
)

/** Voice-Markierung einer Bubble (§2): MIME + Größe; Bytes on demand. */
data class VoiceInfo(
    val mime: String,
    val sizeBytes: Long,
)

/** Status-Kopfzeile (§2) — gleiche Quelle wie der Handy-Chat-Kopf. */
data class AgentStatusInfo(
    val working: Boolean,
    val label: String?,
)

// ── Watch → Phone (W2P) ─────────────────────────────────────────────────────

/** Nutzer sendet Text von der Uhr (§2). */
data class W2PTextSend(
    val type: String = TYPE,
    val clientMsgId: String,
    val text: String,
) {
    companion object {
        const val TYPE = "w2p_text"
    }
}

/**
 * Diktat fertig (§2); die Datei folgt über den Datei-Kanal (Key =
 * clientMsgId, MIME analog Handy-Media-Recorder-Config, AAC/M4A).
 */
data class W2PVoiceSend(
    val type: String = TYPE,
    val clientMsgId: String,
    val mime: String,
    val sizeBytes: Long,
) {
    companion object {
        const val TYPE = "w2p_voice_send"
    }
}

/** Uhr will empfangene Voice hören (§2) → Datei kommt über den Datei-Kanal. */
data class W2PPlaybackRequest(
    val type: String = TYPE,
    val serverMsgId: String,
) {
    companion object {
        const val TYPE = "w2p_playback_req"
    }
}

/**
 * Auf Uhr gelesen (§2) — Handy meldet das chat.read-Äquivalent intern
 * weiter wie beim eigenen UI-Lesen.
 */
data class W2PReadUp(
    val type: String = TYPE,
    val serverMsgId: String,
) {
    companion object {
        const val TYPE = "w2p_read_up"
    }
}

// ── Phone → Watch (P2W) ─────────────────────────────────────────────────────

/**
 * Bei (Re)Connect (§2): Agent-Kopf + voller Chat-Spiegel. Produzent-Slice
 * auf [WearChatStoreRules.SNAPSHOT_MAX_MSGS] letzte; Empfänger-Cap über
 * [WearChatStoreRules.applyCap].
 */
data class P2WChatSnapshot(
    val type: String = TYPE,
    val agent: AgentStatusInfo,
    val msgs: List<ChatMsgInfo>,
) {
    companion object {
        const val TYPE = "p2w_chat_snapshot"
    }
}

/** Neue/geänderte Nachrichten (§2); Anwendung-Regeln in [WearChatStoreRules]. */
data class P2WChatDelta(
    val type: String = TYPE,
    val agent: AgentStatusInfo,
    val add: List<ChatMsgInfo>,
    val upd: List<ChatMsgInfo>,
) {
    companion object {
        const val TYPE = "p2w_chat_delta"
    }
}

/** Datei folgt im Datei-Kanal (§3) — Handshake für die Uhr-Medien-Bubble. */
data class P2WVoiceReady(
    val type: String = TYPE,
    val serverMsgId: String,
    val mime: String,
    val sizeBytes: Long,
) {
    companion object {
        const val TYPE = "p2w_voice_ready"
    }
}

/**
 * PIN-Spiegel (§2): Handy-AppLock-Verifikationsmaterial (hash + salt +
 * iterations, NIE Klartext-PIN) — bei Änderung + Connect. Die Uhr
 * verifiziert LOAKAL (PBKDF2, gleiche Parametrierung wie Handy-AppLock);
 * die reinen Parameter-Regeln liegen in [PinVerifyRules].
 */
data class P2WPinConfig(
    val type: String = TYPE,
    val active: Boolean,
    val hashBase64: String?,
    val saltBase64: String?,
    val iterations: Int,
) {
    companion object {
        const val TYPE = "p2w_pin_config"
    }
}

/** Handy kennt Agent/Relay nicht (§2) — Uhr zeigt eine ehrliche Zeile. */
data class P2WOfflineHint(
    val type: String = TYPE,
    val reason: String,
) {
    companion object {
        const val TYPE = "p2w_offline"
    }
}
