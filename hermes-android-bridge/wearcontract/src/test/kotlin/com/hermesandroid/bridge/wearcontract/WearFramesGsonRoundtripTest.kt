package com.hermesandroid.bridge.wearcontract

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Gson-Roundtrip JE Frame (Design-SSOT §6): Serialisieren + Parsen
 * identisch, Feldnamen exakt je Spec §2. Referenz ist der gson-Katalog-
 * Alias (2.10.1) — dieselbe Version, mit der die App-Spiegel serialisieren.
 */
class WearFramesGsonRoundtripTest {

    private val gson = Gson()

    private inline fun <reified T : Any> roundtrip(frame: T): T =
        gson.fromJson(gson.toJson(frame), T::class.java)

    @Test
    fun `w2p_text roundtrip`() {
        val frame = W2PTextSend(type = W2PTextSend.TYPE, clientMsgId = "c-1", text = "Hallo von der Uhr")
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `w2p_voice_send roundtrip`() {
        val frame = W2PVoiceSend(type = W2PVoiceSend.TYPE, clientMsgId = "c-2", mime = "audio/aac", sizeBytes = 1234567L)
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `w2p_playback_req roundtrip`() {
        val frame = W2PPlaybackRequest(type = W2PPlaybackRequest.TYPE, serverMsgId = "s-9")
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `w2p_read_up roundtrip`() {
        val frame = W2PReadUp(type = W2PReadUp.TYPE, serverMsgId = "s-9")
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `p2w_chat_snapshot roundtrip mit eingebetteten Info-Klassen`() {
        val frame = P2WChatSnapshot(
            type = P2WChatSnapshot.TYPE,
            agent = AgentStatusInfo(working = true, label = "Agent arbeitet"),
            msgs = listOf(
                ChatMsgInfo(serverMsgId = "s-1", fromUser = false, ts = 100L, text = "Antwort", state = "read", voice = null),
                ChatMsgInfo(serverMsgId = "s-2", fromUser = true, ts = 110L, text = null, state = "delivered", voice = VoiceInfo(mime = "audio/mp4", sizeBytes = 55555L)),
            ),
        )
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `p2w_chat_delta roundtrip mit add und upd`() {
        val frame = P2WChatDelta(
            type = P2WChatDelta.TYPE,
            agent = AgentStatusInfo(working = false, label = null),
            add = listOf(ChatMsgInfo("s-3", false, 120L, "neu", "queued", null)),
            upd = listOf(ChatMsgInfo("s-3", false, 120L, "neu", "delivered", null)),
        )
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `p2w_voice_ready roundtrip`() {
        val frame = P2WVoiceReady(type = P2WVoiceReady.TYPE, serverMsgId = "s-4", mime = "audio/mp4", sizeBytes = 999L)
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `p2w_pin_config roundtrip aktiv und ohne material`() {
        val aktiv = P2WPinConfig(type = P2WPinConfig.TYPE, active = true, hashBase64 = "aGFzaA==", saltBase64 = "c2FsdA==", iterations = 120000)
        val ohne = P2WPinConfig(type = P2WPinConfig.TYPE, active = false, hashBase64 = null, saltBase64 = null, iterations = 0)
        assertEquals(aktiv, roundtrip(aktiv))
        assertEquals(ohne, roundtrip(ohne))
    }

    @Test
    fun `p2w_offline roundtrip`() {
        val frame = P2WOfflineHint(type = P2WOfflineHint.TYPE, reason = "relay_offline")
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `type-Konstanten exakt je Spec`() {
        assertEquals("w2p_text", W2PTextSend.TYPE)
        assertEquals("w2p_voice_send", W2PVoiceSend.TYPE)
        assertEquals("w2p_playback_req", W2PPlaybackRequest.TYPE)
        assertEquals("w2p_read_up", W2PReadUp.TYPE)
        assertEquals("p2w_chat_snapshot", P2WChatSnapshot.TYPE)
        assertEquals("p2w_chat_delta", P2WChatDelta.TYPE)
        assertEquals("p2w_voice_ready", P2WVoiceReady.TYPE)
        assertEquals("p2w_pin_config", P2WPinConfig.TYPE)
        assertEquals("p2w_offline", P2WOfflineHint.TYPE)
    }

    @Test
    fun `info-klassen einzeln roundtrip`() {
        val msg = ChatMsgInfo("s-5", false, 42L, null, "queued", VoiceInfo("audio/aac", 1L))
        val voice = VoiceInfo("audio/mp4", 77L)
        val agent = AgentStatusInfo(true, null)
        assertEquals(msg, roundtrip(msg))
        assertEquals(voice, roundtrip(voice))
        assertEquals(agent, roundtrip(agent))
        assertNotNull(roundtrip(msg).voice)
    }
}
