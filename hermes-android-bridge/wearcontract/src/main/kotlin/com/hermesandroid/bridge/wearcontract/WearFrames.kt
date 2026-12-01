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

// ── W30 M2-L: Uhr-Pairing „Eigenständig“ (Design-SSOT w30-m2-watch-pairing-design §4) ──
//
// ADDITIVE 4 Frames zu den 9 Bestands-Typen ([L8]) — Feldnamen verbindlich,
// Gson-Konventionen (fehlende Felder = null/false, Diskriminator `type`).
// [L1]: p2w_pair_cfg trägt KEIN Passwort-Feld — das W17.2-Kopplungs-Passwort
// verlässt das Handy NIE (fail-closed Enroll nur über approve; ein gesetztes
// PW-Tor antwortet der passwortlosen Uhr `password-required` [Detail-Kurzel]).

/**
 * Konfig-Transfer Handy→Uhr (§4, Guide-Schritt 2): Relay-Stand + Kopplungs-
 * code (Base64 RFC 4648 — Norm wie P2WPinConfig.hashBase64) + Agent-Anker.
 * `pairingCodeB64` ist das EINZIGE Geheimnis auf dem gerätekoppelten
 * Wear-Link (§9: gleiche Vertrauensstufe wie der M1-PIN-Spiegel). null =
 * Handy hält keines (fail: Uhr bricht mit cfg_invalid ab).
 */
data class P2WPairConfig(
    val type: String = TYPE,
    val relayUrl: String,
    val pairingCodeB64: String?,
    val agentId: String,
    val alias: String,
) {
    companion object {
        const val TYPE = "p2w_pair_cfg"
    }
}

/**
 * Modus-Umschalter Handy→Uhr (§6): MODE_OWN startet/stützt den Eigenständig-
 * Betrieb (Guide-Konfig fließt nur in diesem Modus), MODE_MIRROR schließt
 * den eigenen Relay-Bein sauber und kehrt zur Mitgelt-Spiegel-Sitzung
 * zurück (Identity/Registry-Entry bleiben — Reconnect ohne Tor). Kein
 * Auto-Wechsel bei Link-Verlust (D6) — bewusster Handy-Act.
 */
data class P2WMode(
    val type: String = TYPE,
    val mode: String,
) {
    companion object {
        const val TYPE = "p2w_mode"
        const val MODE_MIRROR = "mirror"
        const val MODE_OWN = "own"
    }
}

/**
 * Schlüssel-Vorlage Uhr→Handy (§4, Guide-Schritt 4): Uhren-EIGENE UUID
 * (auf der Uhr erzeugt, Vault-Spiegel-Norm — NICHT vom Handy vorgegeben)
 * + HEX-Pubs in der /key_publish-Norm. NUR pubs — private Keys verlassen
 * die Uhr nie (IdentityStore-Verband). Das Handy leitet den Uhr-Fingerprint
 * selbst ab (fingerprintOfPub) und hält [deviceId] nur im Guide-Speicher (D8).
 */
data class W2PKeyPresent(
    val type: String = TYPE,
    val deviceId: String,
    val ikPubHex: String,
    val spkPubHex: String,
) {
    companion object {
        const val TYPE = "w2p_key_present"
    }
}

/**
 * Fortschritt/Ergebnis Uhr→Handy (§4): ein Schritt-Kurzel je Guide-Station
 * (Konstanten in [WearPairingRules.STEP_*]); ok=false mit [detail] = struktu-
 * rierte Relay-Fehl-Kurzel aus der X-Bridge-Error-Familie (Allowlist in
 * [WearPairingRules.isValidDetail]) — NIE Schlüssel-/Code-Werte im Frame.
 * Rate/Cap [L5]: je Schritt max. 1 je Guide-Welle ([WearPairingRules.GuideWaveCaps]).
 */
data class W2PPairEvent(
    val type: String = TYPE,
    val step: String,
    val ok: Boolean,
    val detail: String? = null,
) {
    companion object {
        const val TYPE = "w2p_pair_event"
    }
}
