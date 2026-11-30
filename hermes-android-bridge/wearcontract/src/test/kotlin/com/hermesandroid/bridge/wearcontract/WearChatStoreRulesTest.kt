package com.hermesandroid.bridge.wearcontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zustands-Fluss je Brief (Bau.3): Snapshot → Delta-add → upd →
 * Cap-Overflow → ReadUp — plus Auto-Sort-Eigenschaften und Produzent-Slice.
 */
class WearChatStoreRulesTest {

    private fun msg(
        id: String,
        ts: Long,
        state: String = "queued",
        fromUser: Boolean = false,
        text: String? = "t",
    ) = ChatMsgInfo(serverMsgId = id, fromUser = fromUser, ts = ts, text = text, state = state, voice = null)

    private fun snapshotOf(vararg msgs: ChatMsgInfo) =
        P2WChatSnapshot(P2WChatSnapshot.TYPE, AgentStatusInfo(true, null), msgs.toList())

    private fun deltaOf(add: List<ChatMsgInfo>, upd: List<ChatMsgInfo> = emptyList()) =
        P2WChatDelta(P2WChatDelta.TYPE, AgentStatusInfo(true, null), add, upd)

    @Test
    fun `snapshot dedupliziert doppelte serverMsgId verbindungssicher`() {
        // Drill-Crash-Klasse (DuplicateKey LazyList): derselbe serverMsgId im
        // Snapshot-Verband (Re-Connect-Replay) darf NICHT doppelt landen.
        val store = WearChatStoreRules.applySnapshot(
            snapshotOf(msg("x", 10L), msg("y", 20L), msg("x", 5L)),
        )
        assertEquals(listOf("x", "y"), store.map { it.serverMsgId })
        assertEquals("x", store[0].serverMsgId)
        assertEquals(5L, store[0].ts)
    }

    @Test
    fun `snapshot ersetzt komplette liste und sortiert aufsteigend`() {
        val store = WearChatStoreRules.applySnapshot(
            snapshotOf(msg("s3", 30L), msg("s1", 10L), msg("s2", 20L)),
        )
        assertEquals(listOf("s1", "s2", "s3"), store.map { it.serverMsgId })
    }

    @Test
    fun `delta add haengt neu an und sortiert nach ts`() {
        val base = WearChatStoreRules.applySnapshot(snapshotOf(msg("s1", 10L), msg("s2", 20L)))
        val store = WearChatStoreRules.applyDelta(
            base,
            deltaOf(add = listOf(msg("s4", 40L), msg("s3", 30L))),
        )
        assertEquals(listOf("s1", "s2", "s3", "s4"), store.map { it.serverMsgId })
    }

    @Test
    fun `delta add mit bekannter id ist idempotent ohne doppelt-bubble`() {
        val base = WearChatStoreRules.applySnapshot(snapshotOf(msg("s1", 10L), msg("s2", 20L)))
        val store = WearChatStoreRules.applyDelta(
            base,
            deltaOf(add = listOf(msg("s2", 20L, state = "delivered"))),
        )
        assertEquals(2, store.size)
        assertEquals("delivered", store.first { it.serverMsgId == "s2" }.state)
    }

    @Test
    fun `delta upd ersetzt je serverMsgId ohne geist-bubble`() {
        val base = WearChatStoreRules.applySnapshot(snapshotOf(msg("s1", 10L), msg("s2", 20L)))
        val store = WearChatStoreRules.applyDelta(
            base,
            deltaOf(
                add = emptyList(),
                upd = listOf(msg("s1", 10L, state = "delivered"), msg("s9", 99L, state = "queued")),
            ),
        )
        assertEquals(listOf("s1", "s2"), store.map { it.serverMsgId })
        assertEquals("delivered", store.first { it.serverMsgId == "s1" }.state)
    }

    @Test
    fun `cap overflow behaelt die 200 neuesten`() {
        var store: List<ChatMsgInfo> = emptyList()
        for (ts in 0L until 210L) {
            store = WearChatStoreRules.applyDelta(store, deltaOf(add = listOf(msg("s$ts", ts))))
        }
        store = WearChatStoreRules.applyCap(store)
        assertEquals(200, store.size)
        assertEquals(10L, store.first().ts)
        assertEquals(209L, store.last().ts)
        assertTrue("aufsteigend", store.asSequence().zipWithNext { a, b -> a.ts <= b.ts }.all { it })
        assertTrue("neueste erhalten", store.any { it.serverMsgId == "s209" })
        assertTrue("aelteste gefallen", store.none { it.serverMsgId == "s9" })
    }

    @Test
    fun `read up mappt empfangene bubble auf read monotone kette`() {
        val base = WearChatStoreRules.applySnapshot(
            snapshotOf(
                msg("s1", 10L, state = "delivered"),
                msg("s2", 20L, state = "read"),
                msg("s3", 30L, state = "failed"),
                msg("s4", 40L, state = "delivered", fromUser = true),
            ),
        )
        val nach1 = WearChatStoreRules.applyReadUp(base, "s1")
        assertEquals("read", nach1.first { it.serverMsgId == "s1" }.state)
        val nach3 = WearChatStoreRules.applyReadUp(nach1, "s3")
        assertEquals("read", nach3.first { it.serverMsgId == "s3" }.state)
        val nach4 = WearChatStoreRules.applyReadUp(nach3, "s4")
        assertEquals("eigenes Senden bleibt unberuehrt", "delivered", nach4.first { it.serverMsgId == "s4" }.state)
        assertSame("read bleibt read", nach3, WearChatStoreRules.applyReadUp(nach3, "s2"))
        assertSame("unbekannte id", nach3, WearChatStoreRules.applyReadUp(nach3, "nope"))
    }

    @Test
    fun `snapshot-slice nimmt die 50 neuesten aufsteigend`() {
        val alle = (0L until 60L).map { msg("s$it", it) }
        val slice = WearChatStoreRules.sliceSnapshotNewest(alle)
        assertEquals(50, slice.size)
        assertEquals(10L, slice.first().ts)
        assertEquals(59L, slice.last().ts)
    }

    @Test
    fun `sort ist stabil bei gleichem ts`() {
        val store = WearChatStoreRules.applySnapshot(snapshotOf(msg("a", 5L), msg("b", 5L), msg("c", 5L)))
        assertEquals(listOf("a", "b", "c"), store.map { it.serverMsgId })
    }
}
