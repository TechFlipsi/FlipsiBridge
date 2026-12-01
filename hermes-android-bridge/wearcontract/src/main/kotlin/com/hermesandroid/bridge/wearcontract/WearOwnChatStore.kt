package com.hermesandroid.bridge.wearcontract

/**
 * W30 M2-L2 (S5a, Design-SSOT w30-m2-watch-pairing-design.md §5 Schritt 10
 * + §6 + D3/D4): REINE Regeln des EIGENSTÄNDIG-Modus-Chat-Speichers der Uhr —
 * own-Modus-Bubbles leben IN-MEMORY (D3: keine Platte; §6: Verwerfen beim
 * Rückwechsel auf Mitgelt), Cap = [WearChatStoreRules.STORE_CACHE] (gleiche
 * Store-Welt wie der M1-Spiegel), id-Dedup wie die Snapshot/Delta-Welt.
 *
 * Feldverbund: dieselbe [ChatMsgInfo]-Welt wie der M1-Verband — die ChatPane
 * zeigt BEIDE Quellen ohne Doppel-Format (eine Liste, state-Welt identisch).
 * own-Modus-Status: QUEUED/delivered/failed wie der Spiegel-Verband
 * ([WearChatStoreRules.STATE_*]), failed = REFUSED/dropt, queued = Spool.
 */
object WearOwnChatStore {

    /** Wearcontract-eigener Verlauf-Entry (kein :core-Bezug — Modulgrenze). */
    data class ChatHistoryEntry(
        val msgId: String?,
        val text: String,
        val fromAgent: Boolean,
        val ts: Long,
    )

    /** Eigene Zeile: Bubble mit Spool-Stand „queued“ (von sendChatText). */
    fun appendOwnBubble(
        current: List<ChatMsgInfo>,
        msgId: String,
        text: String,
        ts: Long,
    ): List<ChatMsgInfo> = capped(current, ChatMsgInfo(
        serverMsgId = msgId,
        fromUser = true,
        ts = ts,
        text = text,
        state = WearChatStoreRules.STATE_QUEUED,
        voice = null,
    ))

    /** Send-Ergebnis [L7]-Draht: ok → delivered, !ok → failed (Refused/Drop). */
    fun markOwnSent(
        current: List<ChatMsgInfo>,
        msgId: String,
        ok: Boolean,
    ): List<ChatMsgInfo> {
        val target = current.firstOrNull { it.fromUser && it.serverMsgId == msgId }
            ?: return current
        // Monotonie (ChatStatusRank-Parität): NUR aus queued schaltet der
        // Send-Ausfluss um — delivered/failed sind Endzustände (kein
        // Rückschritt, kein Phönix nach failed).
        if (target.state != WearChatStoreRules.STATE_QUEUED) return current
        val replaced = target.copy(
            state = if (ok) WearChatStoreRules.STATE_DELIVERED else WearChatStoreRules.STATE_FAILED,
        )
        return capped(current, replaced)
    }

    /**
     * Agenten-Antwort (chat.event.enc → onChatReply): fromUser=false,
     * serverMsgId = msg_id (Dedup — Spool-Replay des Relays kommt doppelt
     * mit derselben msg_id; ohne msg_id = append ohne Dedup-Schutz).
     */
    fun appendAgentReply(
        current: List<ChatMsgInfo>,
        text: String,
        msgId: String?,
        ts: Long,
    ): List<ChatMsgInfo> {
        if (text.isBlank()) return current
        if (!msgId.isNullOrBlank() && current.any { !it.fromUser && it.serverMsgId == msgId }) {
            return current
        }
        return capped(current, ChatMsgInfo(
            serverMsgId = msgId ?: "own-agg-${ts}",
            fromUser = false,
            ts = ts,
            text = text,
            state = "",
            voice = null,
        ))
    }

    /**
     * B6-Backfill (onChatHistory): je Entry eine Bubble (msg-Dedup je
     * BackfillEntry.msgId), chronologisch je ts, Cap beibehalten.
     */
    fun mergeBackfill(
        current: List<ChatMsgInfo>,
        entries: List<ChatHistoryEntry>,
        nowMs: Long,
    ): List<ChatMsgInfo> {
        var list = current
        for (entry in entries) {
            val id = entry.msgId ?: "own-backfill-${entry.ts}-${nowMs}"
            // Dedup je Bestand UND je Batch (Spool-Replay-Sicherheit):
            if (current.any { it.serverMsgId == id }) continue
            if (list.any { it.serverMsgId == id }) continue
            list += ChatMsgInfo(
                serverMsgId = id,
                fromUser = !entry.fromAgent,
                ts = entry.ts,
                text = entry.text,
                state = "",
                voice = null,
            )
        }
        return list.sortedBy { it.ts }.let { sorted ->
            if (sorted.size <= WearChatStoreRules.STORE_CAP) sorted
            else sorted.subList(sorted.size - WearChatStoreRules.STORE_CAP, sorted.size)
        }
    }

    /** Sortierung (neueste unten) + Cap — Parität [WearChatStoreRules]. */
    private fun capped(current: List<ChatMsgInfo>, added: ChatMsgInfo): List<ChatMsgInfo> {
        val byId = LinkedHashMap<String, ChatMsgInfo>(current.size + 1)
        for (msg in current) byId[msg.serverMsgId] = msg
        byId[added.serverMsgId] = added
        return byId.values.sortedBy { it.ts }.let { sorted ->
            if (sorted.size <= WearChatStoreRules.STORE_CAP) sorted
            else sorted.subList(sorted.size - WearChatStoreRules.STORE_CAP, sorted.size)
        }
    }
}
