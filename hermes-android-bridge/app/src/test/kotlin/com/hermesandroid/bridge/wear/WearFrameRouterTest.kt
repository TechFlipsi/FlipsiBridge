package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.AgentStatusInfo
import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M1 (Lane P) — Frame-Router-Tests (JVM-rein): Gson-Roundtrip der W2P-
 * Frames (Karte §10), Contract-Feldnamen in der P2W-Serialisierung
 * (clientMsgId/serverMsgId/… reisen EXAKT so im JSON — Karte §5) und die
 * Verwort-Semantik der Handy-Seite (P2W-/Fremd-/Kaputt-Verworfen).
 */
class WearFrameRouterTest {

    private val router = WearFrameRouter

    @Test
    fun text_send_roundtrip() {
        val parsed = router.fromJson(router.toJson(W2PTextSend(clientMsgId = "c1", text = "Hallo Uhr")))
        assertTrue(parsed is W2PTextSend)
        parsed as W2PTextSend
        assertEquals(W2PTextSend.TYPE, parsed.type)
        assertEquals("c1", parsed.clientMsgId)
        assertEquals("Hallo Uhr", parsed.text)
    }

    @Test
    fun voice_send_roundtrip() {
        val parsed = router.fromJson(router.toJson(W2PVoiceSend(clientMsgId = "c2", mime = "audio/mp4", sizeBytes = 1234L)))
        assertTrue(parsed is W2PVoiceSend)
        parsed as W2PVoiceSend
        assertEquals(W2PVoiceSend.TYPE, parsed.type)
        assertEquals("c2", parsed.clientMsgId)
        assertEquals("audio/mp4", parsed.mime)
        assertEquals(1234L, parsed.sizeBytes)
    }

    @Test
    fun playback_request_roundtrip() {
        val parsed = router.fromJson(router.toJson(W2PPlaybackRequest(serverMsgId = "m9")))
        assertTrue(parsed is W2PPlaybackRequest)
        parsed as W2PPlaybackRequest
        assertEquals(W2PPlaybackRequest.TYPE, parsed.type)
        assertEquals("m9", parsed.serverMsgId)
    }

    @Test
    fun read_up_roundtrip() {
        val parsed = router.fromJson(router.toJson(W2PReadUp(serverMsgId = "m10")))
        assertTrue(parsed is W2PReadUp)
        parsed as W2PReadUp
        assertEquals(W2PReadUp.TYPE, parsed.type)
        assertEquals("m10", parsed.serverMsgId)
    }

    @Test
    fun snapshot_serialisiert_contract_feldnamen_exakt() {
        val frame = P2WChatSnapshot(
            agent = AgentStatusInfo(working = true, label = "Sucht im Web"),
            msgs = listOf(
                ChatMsgInfo(
                    serverMsgId = "m1",
                    fromUser = false,
                    ts = 5L,
                    text = null,
                    state = "read",
                    voice = VoiceInfo(mime = "audio/mp4", sizeBytes = 42L),
                ),
            ),
        )
        val json = router.toJson(frame)
        assertTrue(json.contains("\"type\":\"p2w_chat_snapshot\""))
        assertTrue(json.contains("\"serverMsgId\":\"m1\""))
        assertTrue(json.contains("\"fromUser\":false"))
        assertTrue(json.contains("\"working\":true"))
        assertTrue(json.contains("\"label\":\"Sucht im Web\""))
        assertTrue(json.contains("\"mime\":\"audio/mp4\""))
        // Roundtrip bleibt verbandsfähig (gleiche Struktur zur Uhr-Seite).
        assertTrue(json.contains("\"msgs\":["))
    }

    @Test
    fun fremder_p2w_typ_wird_verworfen() {
        assertNull(router.fromJson("{\"type\":\"p2w_offline\",\"reason\":\"x\"}"))
        assertNull(router.fromJson("{\"type\":\"w2p_unbekannt\",\"x\":1}"))
    }

    @Test
    fun kaputter_json_wird_verworfen() {
        assertNull(router.fromJson("nicht-json"))
        assertNull(router.fromJson("[1,2,3]"))
        assertNull(router.fromJson("{\"clientMsgId\":\"c1\"}"))
    }
}
