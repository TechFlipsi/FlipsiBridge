package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.client.ChatStatusRank
import com.hermesandroid.bridge.security.WearPinMaterial
import com.hermesandroid.bridge.wearcontract.AgentStatusInfo
import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.P2WChatDelta
import com.hermesandroid.bridge.wearcontract.P2WPinConfig
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules

/**
 * W30 M1 (Lane P) — PURE Regeln der Handy-Sync-Engine (Design-SSOT
 * docs/w30-wear-sync-contract.md; JVM-rein, KEINE Android-Dep — genau dafür
 * lagert der Brief die Logik hierher, damit die app/src/test-Engine-Suite
 * ohne Robolectric läuft).
 *
 * Umfang:
 * - [DeltaAccumulator]: Coalescing der Sync-Deltas — Dedup je serverMsgId
 *   (KEIN Frame-Sturm: mehrere Pushes im Debounce-Fenster = EIN Eintrag je
 *   serverMsgId) + add/upd-Trennung über den zuletzt gesendeten Stand.
 * - [chipState]: monotone Chip-Faltung (ChatStatusRank-Kette: Persist-
 *   Snapshot → Side-Car → Live) — die Rang-Monotonie wird nie durchbrochen
 *   (Karte §9.2: Status-Spiegelungen laufen über die shouldApply-Regel Welt).
 * - [msgInfo]/[msgInfoLive]: Handy-Chat-Zeile → ChatMsgInfo (Contract §2),
 *   inkl. deterministischer synthetischer serverMsgId für Bubbles OHNE
 *   Broker-msg_id (Karte §1.4: eingehende Agenten-Bubbles persistieren mit
 *   msgId=null) — die Formel ist chatId-frei (agentId, fromAgent, ts, text),
 *   weil ChatMessageEvent.ts == Entry.seq (persistChatBubble Z.4918: seq=ts)
 *   und damit Live-Event, Sende-Ergebnis und Store-Entry DIESELBE id erzeugen.
 * - [snapshot]: Produzent-Slice (SNAPSHOT_MAX_MSGS — Verband
 *   WearChatStoreRules.sliceSnapshotNewest).
 * - [pinConfig]: WearPinMaterial → P2WPinConfig-Verband (Karte §4).
 * - [useTcpDrill]: Drill-Riegel (Debug-Bau + Settings-Flag beide nötig —
 *   Karte §6.8 Muster fb_debug_trust_drill; im Release-Zweig immer false).
 */
object WearSyncRules {

    /** Settings.Global-Flag des Drill-Sockets (Brief/Spec §4 „wear_drill_tcp"). */
    const val WEAR_DRILL_TCP_FLAG = "wear_drill_tcp"

    /** Drill-Port (Brief): ServerSocket 127.0.0.1:8792. */
    const val TCP_DRILL_PORT = 8792

    /** Debounce/Coalesce-Fenster der Deltas (Brief: ~200 ms). */
    const val DEBOUNCE_MS = 200L

    /**
     * MIME-Parität (Brief HART, mit Lane W identisch): Voice = AAC im M4A-
     * Container (VoiceMemoRecorder-Config: MPEG_4-Container + AAC-Encoder,
     * Karte §2.1) — Frame-Feld exakt „audio/mp4".
     */
    const val MIME_VOICE = "audio/mp4"

    /** Präfix der synthetischen serverMsgId (Bubbles ohne Broker-msg_id). */
    const val SYNTHETIC_PREFIX = "local-"

    /**
     * Cap des pendierenden Delta-Fensters (RAM-Deckel: läuft die Uhr lange
     * offline, fliegt der ÄLTESTE Eintrag zuerst raus — Snapshot bei Connect
     * holt den Verstand nach, es geht kein Wahrheits-Store verloren).
     */
    const val PENDING_CAP = 100

    /**
     * TRUE = Drill-Socket (Debug-Bau UND Settings-Flag = 1 — beide Riegel,
     * sonst DataLayer-Produktionstransport).
     */
    fun useTcpDrill(debugBuild: Boolean, drillFlagValue: Int): Boolean =
        debugBuild && drillFlagValue == 1

    // ── Delta-Coalescing ────────────────────────────────────────────────────

    /**
     * Sammelt geänderte/Neue Chat-Bubbles zwischen zwei Flush-Ticks. Dedup je
     * serverMsgId (letzte Version gewinnt — keine Doppel-Bubbles im selben
     * Delta); drain trennt nach dem ZULETZT GESENDETEN Stand: unbekannte ids
     * = add, bekannte = upd (Contract §2-Verband; die Uhr-Regel
     * WearChatStoreRules.applyDelta ersetzt add je serverMsgId idempotent).
     */
    class DeltaAccumulator(private val pendingCap: Int = PENDING_CAP) {

        init {
            require(pendingCap > 0) { "PENDING_CAP_INVALID: $pendingCap <= 0" }
        }

        private val pending = LinkedHashMap<String, ChatMsgInfo>()

        @Volatile
        private var sentIds: MutableSet<String> = HashSet()

        /**
         * Nimmt eine Bubble auf; false = ohne serverMsgId verworfen
         * (Vertrags-Pflicht: serverMsgId identifiziert die Bubble je id).
         */
        @Synchronized
        fun push(msg: ChatMsgInfo): Boolean {
            if (msg.serverMsgId.isBlank()) return false
            pending[msg.serverMsgId] = msg
            while (pending.size > pendingCap) {
                val evictId = pending.keys.firstOrNull() ?: break
                pending.remove(evictId)
            }
            return true
        }

        /** Anzahl pendierender Einträge (Beobachtung/Tests). */
        @Synchronized
        fun pendingCount(): Int = pending.size

        /**
         * Zieht das Coalescing-Fenster: (add, upd) je serverMsgId gegen den
         * zuletzt gesendeten Stand; danach sind alle ids als gesendet
         * registriert und das Fenster leer. Leere Listen = kein Frame-Wurf
         * nötig (Aufrufer-Regel).
         */
        @Synchronized
        fun drain(): Pair<List<ChatMsgInfo>, List<ChatMsgInfo>> {
            if (pending.isEmpty()) return emptyList<ChatMsgInfo>() to emptyList()
            val add = ArrayList<ChatMsgInfo>(pending.size)
            val upd = ArrayList<ChatMsgInfo>(pending.size)
            for ((id, msg) in pending) {
                if (!sentIds.add(id)) {
                    upd.add(msg)
                } else {
                    add.add(msg)
                }
            }
            pending.clear()
            return add to upd
        }

        /** Vergisst den „gesendet“-Stand (Engine-Neustart; ids dürfen re-adden). */
        @Synchronized
        fun reset() {
            sentIds = HashSet()
            pending.clear()
        }
    }

    // ── Chat-Mapping (Contract §2: ChatMsgInfo) ─────────────────────────────

    /**
     * Handy-Chat-Zeile → Uhr-Bubble. `state` ist die monotone Chip-Faltung
     * (Persist-Snapshot zuerst, danach Side-Car/Live-Stände — reine
     * shouldApply-Kette). Voice-Bubbles: text = null (reine Voice-Bubble,
     * Contract §2) — MIME exakt [MIME_VOICE] (mediaMime der Platte wird als
     * Abweichungs-Hinweis verworfen, M1 kennt KEINEN anderen Voice-MIME).
     * Eine fehlende msg_id erzeugt eine [syntheticMsgId] (siehe dort).
     */
    fun msgInfo(
        agentId: String,
        chatId: String,
        seq: Long,
        fromAgent: Boolean,
        text: String,
        status: String?,
        mediaKind: String?,
        mediaMime: String?,
        mediaSize: Long?,
        msgId: String?,
        laterStates: List<String?> = emptyList(),
    ): ChatMsgInfo {
        val state = chipState(status, laterStates)
        val isVoice = mediaKind == "voice"
        val voice = if (isVoice) {
            VoiceInfo(mime = mediaMime?.takeIf { it.isNotBlank() } ?: MIME_VOICE, sizeBytes = mediaSize ?: 0L)
        } else {
            null
        }
        return ChatMsgInfo(
            serverMsgId = msgId?.takeIf { it.isNotBlank() } ?: syntheticMsgId(agentId, fromAgent, seq, text),
            fromUser = !fromAgent,
            ts = seq,
            text = if (isVoice) null else text,
            state = state ?: "",
            voice = voice,
            )
    }

    /**
     * Live-Event-Spiegel (chatEvents — eingehende Agenten-Antwort): ts ist
     * der Persist-Verband (ChatMessageEvent.ts == Entry.seq), die id also
     * IDENTISCH zur späteren Platte-Entry (kein Doppelt-Bubble-Verband über
     * Delta-add → Snapshot-Replay). Kein Claim im state ("" = nichts
     * erfunden — eingehende haben keine Chip-Kette).
     */
    fun msgInfoLive(agentId: String, chatId: String, ts: Long, text: String): ChatMsgInfo =
        msgInfo(
            agentId = agentId,
            chatId = chatId,
            seq = ts,
            fromAgent = true,
            text = text,
            status = null,
            mediaKind = null,
            mediaMime = null,
            mediaSize = null,
            msgId = null,
        )

    /**
     * Deterministische synthetische serverMsgId für Bubbles OHNE Broker-
     * msg_id. chatId-frei bewusst: das Sende-Ergebnis (onResult) kennt die
     * history-chatId nicht — Formel (agentId|fromAgent|ts|text) deckt alle
     * drei Quellen (Live-Event, Sende-Ergebnis, Store-Entry) mit EINER id.
     * Deterministisch = Re-Connect-Snapshot erzeugt DIESELBE id (idempotent).
     */
    fun syntheticMsgId(agentId: String, fromAgent: Boolean, seq: Long, text: String): String {
        val seed = "$agentId|${if (fromAgent) 1 else 0}|$seq|${text.hashCode()}"
        return SYNTHETIC_PREFIX + Integer.toHexString(seed.hashCode())
    }

    /**
     * Produzent-Slice für den Snapshot (Contract §2: max 25/50 — hier
     * SNAPSHOT_MAX_MSGS letzte, aufsteigend). Delegation an den Vertrag
     * (WearChatStoreRules.sliceSnapshotNewest — EINE Regeln-Quelle).
     */
    fun snapshot(msgs: List<ChatMsgInfo>): List<ChatMsgInfo> =
        WearChatStoreRules.sliceSnapshotNewest(msgs)

    /**
     * Monotone Chip-Faltung (Karte §1.1/§9.2 — ChatStatusRank-Welt): base ist
     * der Sendezeit-Snapshot (Entry.status), jeder spätere Stand (Side-Car ⊔
     * Live) NUR mit shouldApply-Regel anwenden — Downgrades/Fremd-Kürzel
     * kommen nie durch, 'failed' blockt bis auf read. null = kein Wert.
     */
    fun chipState(base: String?, laterStates: List<String?>): String? {
        var current = base?.takeIf { it.isNotBlank() }
        for (raw in laterStates) {
            val incoming = raw?.takeIf { it.isNotBlank() } ?: continue
            if (current == null || ChatStatusRank.shouldApply(current, incoming)) {
                current = incoming
            }
        }
        return current
    }

    // ── Delta/Snapshot-Frames ───────────────────────────────────────────────

    /** Delta-Frame (Contract §2): agent-Kopfzeile + add/upd-Listen. */
    fun delta(agent: AgentStatusInfo, add: List<ChatMsgInfo>, upd: List<ChatMsgInfo>): P2WChatDelta =
        P2WChatDelta(agent = agent, add = add, upd = upd)

    /**
     * PIN-Spiegel-Frame (Contract §2): Material-Mapping — active=false ohne
     * Material (Karte §4/§10); null = KEIN Material ausliefern (Keystore-
     * Verband kaputt — fail-soft, kein halber Titel auf die Uhr).
     */
    fun pinConfig(material: WearPinMaterial?): P2WPinConfig? {
        material ?: return null
        if (!material.active) {
            return P2WPinConfig(active = false, hashBase64 = null, saltBase64 = null, iterations = 0)
        }
        val hash = material.hashBase64?.takeIf { it.isNotBlank() } ?: return null
        val salt = material.saltBase64?.takeIf { it.isNotBlank() } ?: return null
        if (material.iterations <= 0) return null
        return P2WPinConfig(active = true, hashBase64 = hash, saltBase64 = salt, iterations = material.iterations)
    }
}
