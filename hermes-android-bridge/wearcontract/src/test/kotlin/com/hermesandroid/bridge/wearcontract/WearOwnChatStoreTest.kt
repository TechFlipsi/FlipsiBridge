package com.hermesandroid.bridge.wearcontract

/**
 * W30 M2-L2 (S5a): Tests der Eigen-Modus-Chat-Speicher-Regeln — Bubble-Anhang
 * (queued), markOwnSent (delivered/failed, QUEUED-Zeile bleibt), Agenten-
 * Antwort-Dedup je msg_id, B6-Backfill-Merge (Dedup Bestand/Batch, Cap).
 */
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearOwnChatStoreTest {

    private fun msg(id: String, fromUser: Boolean, text: String, ts: Long, state: String = "") =
        ChatMsgInfo(serverMsgId = id, fromUser = fromUser, ts = ts, text = text, state = state, voice = null)

    // ── appendOwnBubble ─────────────────────────────────────────────────────

    @Test
    fun `own-bubble hängt als queued an und sortiert nach ts`() {
        var msgs: List<ChatMsgInfo> = listOf(msg("a1", false, "alt", 5))
        msgs = WearOwnChatStore.appendOwnBubble(msgs, "w-1", "meine zeile", 10)
        assertEquals(2, msgs.size)
        val own = msgs.last()
        assertTrue(own.fromUser)
        assertEquals("w-1", own.serverMsgId)
        assertEquals(WearChatStoreRules.STATE_QUEUED, own.state)
        assertEquals("meine zeile", own.text)
    }

    @Test
    fun `doppelte own-id wird ersetzt (keine zweit-bubble)`() {
        var msgs = WearOwnChatStore.appendOwnBubble(emptyList(), "w-1", "doppelt?", 10)
        msgs = WearOwnChatStore.appendOwnBubble(msgs, "w-1", "doppelt?", 10)
        assertEquals(1, msgs.size)
    }

    // ── markOwnSent ─────────────────────────────────────────────────────────

    @Test
    fun `sent-ok markiert delivered (von queued)`() {
        var msgs = WearOwnChatStore.appendOwnBubble(emptyList(), "w-7", "x", 10)
        msgs = WearOwnChatStore.markOwnSent(msgs, "w-7", ok = true)
        assertEquals(WearChatStoreRules.STATE_DELIVERED, msgs.single().state)
        msgs = WearOwnChatStore.markOwnSent(msgs, "w-7", ok = false)
        // Delivered bleibt delivered (kein Rückschritt):
        assertEquals(WearChatStoreRules.STATE_DELIVERED, msgs.single().state)
    }

    @Test
    fun `sent-fail markiert failed (von queued)`() {
        var msgs = WearOwnChatStore.appendOwnBubble(emptyList(), "w-8", "x", 10)
        msgs = WearOwnChatStore.markOwnSent(msgs, "w-8", ok = false)
        assertEquals(WearChatStoreRules.STATE_FAILED, msgs.single().state)
    }

    @Test
    fun `markOwnSent ohne passende zeile ist kein-effect`() {
        val msgs = listOf(msg("a", false, "agenten-zeile", 1))
        assertEquals(msgs, WearOwnChatStore.markOwnSent(msgs, "fehlt", ok = true))
    }

    // ── appendAgentReply ────────────────────────────────────────────────────

    @Test
    fun `agentenantwort hängt an (fromUser=false)`() {
        val msgs = WearOwnChatStore.appendAgentReply(
            emptyList(), "antwort", "m-1", 42,
        )
        assertEquals(1, msgs.size)
        assertFalse(msgs.single().fromUser)
        assertEquals("m-1", msgs.single().serverMsgId)
        assertEquals("antwort", msgs.single().text)
    }

    @Test
    fun `agentenantwort mit gleicher msg_id wird nicht doppelt (spool-replay)`() {
        val first = WearOwnChatStore.appendAgentReply(emptyList(), "antwort", "m-9", 42)
        val again = WearOwnChatStore.appendAgentReply(first, "antwort", "m-9", 44)
        assertEquals(1, again.size)
    }

    @Test
    fun `leere antwort ist kein-effect`() {
        assertEquals(0, WearOwnChatStore.appendAgentReply(emptyList(), "   ", null, 1).size)
    }

    // ── mergeBackfill ───────────────────────────────────────────────────────

    @Test
    fun `backfill-merge trägt chronologisch mit dedup`() {
        var msgs: List<ChatMsgInfo> = listOf(msg("m9", false, "nacherst", 99))
        msgs = WearOwnChatStore.mergeBackfill(
            msgs,
            listOf(
                WearOwnChatStore.ChatHistoryEntry("m1", "eins", fromAgent = true, ts = 1),
                WearOwnChatStore.ChatHistoryEntry(null, "ohne-id", fromAgent = false, ts = 2),
                WearOwnChatStore.ChatHistoryEntry("m1", "eins-doppelt", fromAgent = true, ts = 3),
            ),
            nowMs = 1000,
        )
        assertEquals(3, msgs.size)
        assertEquals(1, msgs.first().ts)
        assertEquals("eins", msgs.first().text)
        assertTrue(msgs[1].fromUser) // fromAgent=false → Nutzer-Zeile
        // kein dritter m1:
        assertEquals(1, msgs.count { it.serverMsgId == "m1" })
    }

    @Test
    fun `backfill-merge dedup gegen bestand (spool-replay-sicherheit)`() {
        var msgs = WearOwnChatStore.appendAgentReply(emptyList(), "live", "m-5", 42)
        msgs = WearOwnChatStore.mergeBackfill(
            msgs,
            listOf(WearOwnChatStore.ChatHistoryEntry("m-5", "live-alt", fromAgent = true, ts = 41)),
            nowMs = 2000,
        )
        assertEquals(1, msgs.size)
        assertEquals("live", msgs.single().text)
        assertEquals(42, msgs.single().ts)
    }

    // ── Cap-Verband (Parität Store-Cap 200) ─────────────────────────────────

    @Test
    fun `cap hält die neuesten und sortiert weiter aufsteigend`() {
        var msgs = emptyList<ChatMsgInfo>()
        for (i in 1..WearChatStoreRules.STORE_CAP + 5) {
            msgs = WearOwnChatStore.appendAgentReply(msgs, "t$i", "m-$i", i.toLong())
        }
        assertEquals(WearChatStoreRules.STORE_CAP, msgs.size)
        assertEquals("Cap behält die NEUESTEN (FIFO-Verlust oben)", 
            "m-${WearChatStoreRules.STORE_CAP + 5 - WearChatStoreRules.STORE_CAP + 1}", msgs.first().serverMsgId)
        assertEquals("m-${WearChatStoreRules.STORE_CAP + 5}", msgs.last().serverMsgId)
        assertTrue(msgs.first().ts < msgs.last().ts)
        assertFalse(msgs.any { it.serverMsgId == "m-1" && it.ts == 0L })
    }
}
