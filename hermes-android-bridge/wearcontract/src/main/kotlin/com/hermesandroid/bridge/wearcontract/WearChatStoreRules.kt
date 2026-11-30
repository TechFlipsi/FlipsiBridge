package com.hermesandroid.bridge.wearcontract

/**
 * Reine Zustands-Regeln der Uhr-Chat-Liste (Design-SSOT §1/§2/§6): die Uhr
 * ist Anzeige-Sitzung — Snapshot/Delta-Anwendung auf eine IN-MEMORY-Liste
 * (KEINE Disk-Persistenz in M1), Cap 200, upd ersetzt je serverMsgId,
 * ReadUp-Mapping, Auto-Sort nach ts (neueste unten).
 *
 * Die state-Kurzel-Welt ist der SPIEGEL der Handy-Seite (ChatStatusRank,
 * app/src/main/kotlin/com/hermesandroid/bridge/client/ChatStatusRank.kt):
 * queued(0) < delivered(1) < read(2), und `failed` (Session-Reset-Sweep,
 * Herz-Befund 8) weicht nur vor `read`. Bewusst Kopie statt
 * app-Abhängigkeit: :wearcontract ist JVM-only und trägt KEINE Android-
 * Modul-Abhängigkeiten.
 */
object WearChatStoreRules {

    /** Cap der Uhr-Chat-Liste (§1: In-Memory, Cap 200). */
    const val STORE_CAP = 200

    /** Produzent-Slice für P2WChatSnapshot (§2: max 50 letzte). */
    const val SNAPSHOT_MAX_MSGS = 50

    const val STATE_QUEUED = "queued"
    const val STATE_DELIVERED = "delivered"
    const val STATE_READ = "read"
    const val STATE_FAILED = "failed"

    /**
     * Snapshot anwenden (§2): ersetzt die Liste KOMPLETT durch den Snapshot-
     * Inhalt (Auto-Sort nach ts + Cap — defensiv auch gegen überzählige
     * Produzenten), inkl. id-Dedup je serverMsgId (Doppel-Keys im
     * LazyList-Verband der ChatPane vermeiden). Das agent-Feld ist
     * Kopfzeilen-Stand und wird vom Aufrufer getrennt gehalten (kein Teil
     * der Nachrichten-Liste).
     */
    fun applySnapshot(snapshot: P2WChatSnapshot): List<ChatMsgInfo> {
        // Defensiv id-Dedup je serverMsgId (letzter Eintrag gewinnt): der
        // LazyList-Kontext keyed je serverMsgId — ein Doppel-Key wuerde die
        // Uhr-UI killen (Drill-Crash-Klasse: Handy spiegelt dieselbe id via
        // Snapshot UND Delta-Re-Connect-Replay).
        val byId = LinkedHashMap<String, ChatMsgInfo>(snapshot.msgs.size)
        for (msg in snapshot.msgs) byId[msg.serverMsgId] = msg
        return sortedCapped(byId.values.toList())
    }

    /**
     * Produzent-Slice für P2WChatSnapshot (Handy-Seite): die
     * [SNAPSHOT_MAX_MSGS] NEUESTEN Nachrichten, Ergebnis aufsteigend
     * (neueste unten — gleiche Reihenfolge-Konvention wie die Uhr-Liste).
     */
    fun sliceSnapshotNewest(msgs: List<ChatMsgInfo>): List<ChatMsgInfo> {
        val sorted = msgs.sortedBy { it.ts }
        return if (sorted.size <= SNAPSHOT_MAX_MSGS) {
            sorted
        } else {
            sorted.subList(sorted.size - SNAPSHOT_MAX_MSGS, sorted.size).toList()
        }
    }

    /**
     * Delta anwenden (§2): add = neue Bubbles; eine serverMsgId, die schon
     * existiert, wird ERSETZT (idempotent bei Re-Connect-Replay — keine
     * Doppelt-Bubble). upd = Änderung je serverMsgId; sie ERSETZT nur
     * BESTEHENDE — ohne Original-Content entstünde sonst ein leerer
     * "Geist"; kommt die Bubble via add/Snapshot nach, greift das nächste
     * upd. Danach Auto-Sort nach ts + Cap.
     */
    fun applyDelta(current: List<ChatMsgInfo>, delta: P2WChatDelta): List<ChatMsgInfo> {
        val byId = LinkedHashMap<String, ChatMsgInfo>(current.size)
        for (msg in current) byId[msg.serverMsgId] = msg
        for (msg in delta.add) byId[msg.serverMsgId] = msg
        for (msg in delta.upd) {
            if (byId.containsKey(msg.serverMsgId)) byId[msg.serverMsgId] = msg
        }
        return sortedCapped(byId.values.toList())
    }

    /**
     * Cap anwenden (§1): behält die [STORE_CAP] NEUESTEN (der Älteste fliegt
     * zuerst raus), Ergebnis bleibt aufsteigend sortiert (neueste unten).
     */
    fun applyCap(list: List<ChatMsgInfo>, cap: Int = STORE_CAP): List<ChatMsgInfo> =
        sortedCapped(list, cap)

    /**
     * ReadUp-Mapping (§2, W2PReadUp): markiert die EMPFANGENE Bubble
     * (fromUser = false) mit serverMsgId als gelesen — das Handy meldet das
     * chat.read-Äquivalent intern weiter wie beim eigenen UI-Lesen.
     * Monotone Übernahme (ChatStatusRank-Parität): `read` gewinnt gegen
     * queued/delivered/failed; `read` bleibt `read`; unbekannte Fremd-
     * Kürzel werden NICHT überklebt (Unbekannte gewinnen nie). Unbekannte
     * serverMsgId → Liste unverändert (identische Instanz).
     */
    fun applyReadUp(current: List<ChatMsgInfo>, serverMsgId: String): List<ChatMsgInfo> {
        if (serverMsgId.isBlank()) return current
        var changed = false
        val next = current.map { msg ->
            if (msg.serverMsgId == serverMsgId && !msg.fromUser) {
                val fused = readFused(msg.state)
                if (fused != msg.state) {
                    changed = true
                    msg.copy(state = fused)
                } else {
                    msg
                }
            } else {
                msg
            }
        }
        return if (changed) next else current
    }

    /**
     * Monotone Read-Up-Fusion (ChatStatusRank-Parität): queued/delivered/
     * failed steigen auf `read` (Herz-Befund 8 — 'failed' weicht nur vor
     * 'read'); ungelesene Semantik bleibt sonst unangetastet.
     */
    private fun readFused(existing: String): String = when (existing) {
        STATE_QUEUED, STATE_DELIVERED, STATE_FAILED -> STATE_READ
        else -> existing
    }

    /** Auto-Sort nach ts (aufsteigend, stabil) + Cap (die Neuesten bleiben). */
    private fun sortedCapped(list: List<ChatMsgInfo>, cap: Int = STORE_CAP): List<ChatMsgInfo> {
        val sorted = list.sortedBy { it.ts }
        if (sorted.size <= cap) {
            return sorted
        }
        return sorted.subList(sorted.size - cap, sorted.size).toList()
    }
}
