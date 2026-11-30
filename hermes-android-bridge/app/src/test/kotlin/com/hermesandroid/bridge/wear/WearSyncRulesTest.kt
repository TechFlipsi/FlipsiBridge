package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M1 (Lane P) — Engine-Regeln-Tests (JVM-rein, KEIN Robolectric — die
 * Logik liegt im [WearSyncRules]-Verband): Delta-Coalescing (Dedup je
 * serverMsgId, add/upd-Trennung nach dem gesendeten Stand, Cap), Snapshot-
 * Slice, monotone Chip-Faltung, ChatMsgInfo-Mapping (Voice-Regeln,
 * synthetische serverMsgId) und der Drill-Riegel.
 */
class WearSyncRulesTest {

    private fun msg(
        id: String,
        ts: Long = 100L,
        text: String = "m",
        state: String = "",
        fromUser: Boolean = true,
        voice: VoiceInfo? = null,
    ): ChatMsgInfo = ChatMsgInfo(
        serverMsgId = id,
        fromUser = fromUser,
        ts = ts,
        text = text,
        state = state,
        voice = voice,
    )

    // ── Delta-Coalescing ────────────────────────────────────────────────────

    @Test
    fun delta_coalesce_fasst_dieselbe_id_einmal_zusammen() {
        val acc = WearSyncRules.DeltaAccumulator()
        assertTrue(acc.push(msg("a")))
        assertTrue(acc.push(msg("a", state = "delivered")))
        val (add, upd) = acc.drain()
        assertEquals(1, add.size)
        assertEquals("delivered", add[0].state)
        assertEquals(0, upd.size)
        val (add2, upd2) = acc.drain()
        assertTrue(add2.isEmpty())
        assertTrue(upd2.isEmpty())
    }

    @Test
    fun delta_trennt_upd_nach_gesendetem_stand() {
        val acc = WearSyncRules.DeltaAccumulator()
        acc.push(msg("a"))
        val (add, _) = acc.drain()
        assertEquals(1, add.size)
        acc.push(msg("a", state = "read"))
        val (add2, upd2) = acc.drain()
        assertTrue(add2.isEmpty())
        assertEquals(listOf("read"), upd2.map { it.state })
    }

    @Test
    fun delta_add_liefert_fremde_ids_je_einmal() {
        val acc = WearSyncRules.DeltaAccumulator()
        acc.push(msg("a"))
        acc.push(msg("b"))
        val (add, upd) = acc.drain()
        assertEquals(listOf("a", "b"), add.map { it.serverMsgId })
        assertEquals(0, upd.size)
    }

    @Test
    fun delta_cap_wirft_alleste_pushes() {
        val acc = WearSyncRules.DeltaAccumulator(pendingCap = 2)
        acc.push(msg("a"))
        acc.push(msg("b"))
        acc.push(msg("c"))
        assertEquals(2, acc.pendingCount())
        val (add, _) = acc.drain()
        assertEquals(listOf("b", "c"), add.map { it.serverMsgId })
    }

    @Test
    fun delta_ohne_serverMsgId_wird_verworfen() {
        val acc = WearSyncRules.DeltaAccumulator()
        assertFalse(acc.push(msg("")))
    }

    // ── Snapshot-Slice ──────────────────────────────────────────────────────

    @Test
    fun snapshot_slice_liefert_50_neueste_aufsteigend() {
        val msgs = (1L..55L).map { msg("id-$it", ts = it) }
        val sliced = WearSyncRules.snapshot(msgs)
        assertEquals(WearChatStoreRules.SNAPSHOT_MAX_MSGS, sliced.size)
        assertEquals("id-6", sliced.first().serverMsgId)
        assertEquals("id-55", sliced.last().serverMsgId)
        assertTrue(sliced.zipWithNext().all { (a, b) -> a.ts <= b.ts })
    }

    // ── Chip-Faltung (ChatStatusRank-Monotonie) ─────────────────────────────

    @Test
    fun chip_state_kennt_die_monotone_kette() {
        assertEquals("delivered", WearSyncRules.chipState(null, listOf("delivered", "queued")))
        assertEquals("read", WearSyncRules.chipState("read", listOf("delivered")))
        assertEquals("failed", WearSyncRules.chipState("failed", listOf("queued")))
        assertEquals("read", WearSyncRules.chipState("failed", listOf("read")))
        assertEquals(null, WearSyncRules.chipState(null, listOf<String?>()))
        assertEquals("read", WearSyncRules.chipState("failed", listOf("read", "delivered")))
        assertEquals("delivered", WearSyncRules.chipState("delivered", listOf("")))
    }

    // ── ChatMsgInfo-Mapping ─────────────────────────────────────────────────

    @Test
    fun msginfo_voice_bubble_hat_null_text_mit_mime_marker() {
        val m = WearSyncRules.msgInfo(
            agentId = "ag",
            chatId = "ch",
            seq = 5L,
            fromAgent = false,
            text = "[voice] x.m4a",
            status = null,
            mediaKind = "voice",
            mediaMime = null,
            mediaSize = 99L,
            msgId = "m1",
        )
        assertNull(m.text)
        assertEquals(WearSyncRules.MIME_VOICE, m.voice?.mime)
        assertEquals(99L, m.voice?.sizeBytes)
        assertEquals("m1", m.serverMsgId)
        assertEquals(true, m.fromUser)
        assertEquals("", m.state)
    }

    @Test
    fun msginfo_text_bubble_behaelt_text_ohne_voice() {
        val m = WearSyncRules.msgInfo(
            agentId = "ag",
            chatId = "ch",
            seq = 7L,
            fromAgent = true,
            text = "Hallo",
            status = "delivered",
            mediaKind = null,
            mediaMime = null,
            mediaSize = null,
            msgId = "m2",
            laterStates = listOf("read"),
        )
        assertEquals("Hallo", m.text)
        assertNull(m.voice)
        assertEquals("read", m.state)
        assertEquals(false, m.fromUser)
    }

    @Test
    fun msginfo_synthetische_id_ist_deterministisch_und_kollisionsfrei() {
        val a = WearSyncRules.msgInfo("ag", "ch", 9L, true, "Hi", null, null, null, null, null)
        val b = WearSyncRules.msgInfo("ag2", "ch", 9L, true, "Hi", null, null, null, null, null)
        val same = WearSyncRules.msgInfo("ag", "ch", 9L, true, "Hi", null, null, null, null, null)
        assertEquals(a.serverMsgId, same.serverMsgId)
        assertTrue(a.serverMsgId.startsWith(WearSyncRules.SYNTHETIC_PREFIX))
        assertNotEquals(a.serverMsgId, b.serverMsgId)
        assertNotEquals(a.serverMsgId, WearSyncRules.msgInfo("ag", "ch", 10L, true, "Hi", null, null, null, null, null).serverMsgId)
    }

    @Test
    fun msginfo_live_haelt_state_lehr_und_agenten_flag() {
        val m = WearSyncRules.msgInfoLive("ag", "ch", 11L, "Antwort")
        assertEquals("Antwort", m.text)
        assertEquals(false, m.fromUser)
        assertEquals("", m.state)
        assertNull(m.voice)
        assertTrue(m.serverMsgId.startsWith(WearSyncRules.SYNTHETIC_PREFIX))
    }

    // ── Drill-Riegel ────────────────────────────────────────────────────────

    @Test
    fun use_tcp_drill_verlangt_beide_riegel() {
        assertTrue(WearSyncRules.useTcpDrill(true, 1))
        assertFalse(WearSyncRules.useTcpDrill(false, 1))
        assertFalse(WearSyncRules.useTcpDrill(true, 0))
        assertFalse(WearSyncRules.useTcpDrill(false, 0))
    }

    // ── PIN-Material-Mapping (Grundform — Export-Verband im AppLock-Test) ───

    @Test
    fun pinconfig_ohne_material_liefert_nichts() {
        assertNull(WearSyncRules.pinConfig(null))
    }

    @Test
    fun pinconfig_inaktiv_ohne_material_ist_verbandsgueltig() {
        val frame = WearSyncRules.pinConfig(
            com.hermesandroid.bridge.security.WearPinMaterial(
                active = false,
                hashBase64 = null,
                saltBase64 = null,
                iterations = 0,
            ),
        )
        assertEquals(false, frame?.active)
        assertEquals(com.hermesandroid.bridge.wearcontract.P2WPinConfig.TYPE, frame?.type)
    }
}
