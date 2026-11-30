package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.P2WChatDelta
import com.hermesandroid.bridge.wearcontract.P2WOfflineHint
import com.hermesandroid.bridge.wearcontract.P2WPinConfig
import com.hermesandroid.bridge.wearcontract.P2WVoiceReady
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M1 (Lane W): Frame-Spiegel-Tests — Roundtrips je Frame-Typ, Gson-
 * Default-Output-Kompatibilität (fehle Felder/null-Literale/kein prettyprint),
 * Escape-Cover (Quotes/Backslash/Newline/Control/Escapes/Emoji), fail-soft je
 * Kaputt-JSON. Der Wire ist JEDE App-Verband-Eigenschaft: genaue JSON-Formen
 * werden hier festgenagelt (Field-Order + Nulls-weggelassen == Gson-Default).
 */
class WearFrameCodecTest {

    @Test
    fun `textsend roundtrip mit fester form`() {
        val json = WearFrameCodec.encodeTextSend("c-1", "Hallo Uhr")
        assertEquals(
            "{\"type\":\"w2p_text\",\"clientMsgId\":\"c-1\",\"text\":\"Hallo Uhr\"}",
            json,
        )
        val frame = WearFrameCodec.decodeW2P(json)
        assertTrue(frame is W2PTextSend)
        frame as W2PTextSend
        assertEquals("c-1", frame.clientMsgId)
        assertEquals("Hallo Uhr", frame.text)
    }

    @Test
    fun `voicesend roundtrip mit mime und groesse`() {
        val json = WearFrameCodec.encodeVoiceSend("c-2", WearChatViewModel.VOICE_MIME, 2048L)
        assertEquals(
            "{\"type\":\"w2p_voice_send\",\"clientMsgId\":\"c-2\",\"mime\":\"audio/mp4\",\"sizeBytes\":2048}",
            json,
        )
        val frame = WearFrameCodec.decodeW2P(json)
        assertTrue(frame is W2PVoiceSend)
        frame as W2PVoiceSend
        assertEquals("audio/mp4", frame.mime)
        assertEquals(2048L, frame.sizeBytes)
    }

    @Test
    fun `playback und readup roundtrip`() {
        val playback = WearFrameCodec.decodeW2P(WearFrameCodec.encodePlaybackRequest("s-9"))
        assertTrue(playback is W2PPlaybackRequest)
        assertEquals("s-9", (playback as W2PPlaybackRequest).serverMsgId)

        val readUp = WearFrameCodec.decodeW2P(WearFrameCodec.encodeReadUp("s-9"))
        assertTrue(readUp is W2PReadUp)
        assertEquals("s-9", (readUp as W2PReadUp).serverMsgId)
    }

    @Test
    fun `escapes bleiben verlustfrei`() {
        val text = "Zitat \"\\\" Ende\nZeile\tTab\rCR\\Slash\u0007CJK中😀"
        val json = WearFrameCodec.encodeTextSend("c-3", text)
        val frame = WearFrameCodec.decodeW2P(json) as W2PTextSend
        assertEquals(text, frame.text)
        // Kein Roher Control-Charakter im Draht:
        assertTrue(!json.substringAfter("\"text\":\"").substringBefore("\"").contains("\u0007"))
    }

    @Test
    fun `decode versteht gson-default-form ohne prettyprint`() {
        // Handy-Seite nutzt Gson() default: null-Felder WEGGELASSEN, kein Whitespace.
        val delta = WearFrameCodec.decode(
            "{\"type\":\"p2w_chat_delta\",\"agent\":{\"working\":true,\"label\":\"Cron\"}," +
                "\"add\":[{\"serverMsgId\":\"s-1\",\"fromUser\":false,\"ts\":42," +
                "\"state\":\"read\",\"voice\":{\"mime\":\"audio/mp4\",\"sizeBytes\":77}}]," +
                "\"upd\":[]}",
        )
        assertTrue(delta is P2WChatDelta)
        delta as P2WChatDelta
        val msg = delta.add.single()
        assertEquals("s-1", msg.serverMsgId)
        assertEquals(42L, msg.ts)
        assertEquals(null, msg.text) // Voice-Bubble ohne Text-Feld (Gson läßt nulls weg)
        assertEquals("audio/mp4", msg.voice!!.mime)
        assertEquals(77L, msg.voice!!.sizeBytes)
        assertTrue(delta.agent.working)
        assertEquals("Cron", delta.agent.label)
    }

    @Test
    fun `decode nimmt null-literale und fehle boolean`() {
        val pin = WearFrameCodec.decode(
            "{\"type\":\"p2w_pin_config\",\"active\":false,\"hashBase64\":null," +
                "\"saltBase64\":null,\"iterations\":0}",
        )
        assertTrue(pin is P2WPinConfig)
        pin as P2WPinConfig
        assertEquals(false, pin.active)
        assertNull(pin.hashBase64)

        // active fehlt komplett (Gson-Default bei Boolean-feld null):
        val pin2 = WearFrameCodec.decode(
            "{\"type\":\"p2w_pin_config\",\"hashBase64\":null}",
        ) as P2WPinConfig
        assertEquals(false, pin2.active)
    }

    @Test
    fun `voice-ready und offline-hint dekodieren`() {
        val ready = WearFrameCodec.decode(
            "{\"type\":\"p2w_voice_ready\",\"serverMsgId\":\"s-5\",\"mime\":\"audio/mp4\"," +
                "\"sizeBytes\":123456}",
        )
        assertTrue(ready is P2WVoiceReady)
        assertEquals(123456L, (ready as P2WVoiceReady).sizeBytes)

        val hint = WearFrameCodec.decode(
            "{\"type\":\"p2w_offline\",\"reason\":\"relay down\"}",
        )
        assertTrue(hint is P2WOfflineHint)
        assertEquals("relay down", (hint as P2WOfflineHint).reason)
    }

    @Test
    fun `unbekannter typ und kaputtes json werden still verworfen`() {
        assertNull(WearFrameCodec.decode("{\"type\":\"p2w_future\",\"x\":1}"))
        assertNull(WearFrameCodec.decode("kein json"))
        assertNull(WearFrameCodec.decode("{\"type\":\"w2p_text\"}")) // W2P kommt auf decode nicht an
        assertNull(WearFrameCodec.decode("null"))
        assertNull(WearFrameCodec.decodeW2P("{\"type\":\"p2w_chat_delta\"}"))
        // Weder Text noch Voice = nichts Anzeigbares →_msgs leer (defensiv skip):
        val empty = WearFrameCodec.decode(
            "{\"type\":\"p2w_chat_snapshot\",\"agent\":{\"working\":true}," +
                "\"msgs\":[{\"serverMsgId\":\"s-6\",\"fromUser\":false,\"ts\":1,\"state\":\"\"}]}",
        ) as com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
        assertEquals(0, empty.msgs.size)
    }

    @Test
    fun `peekFileHandshakeId liefert nur bei voice-ready`() {
        assertEquals(
            "s-7",
            WearFrameCodec.peekFileHandshakeId(
                "{\"type\":\"p2w_voice_ready\",\"serverMsgId\":\"s-7\",\"mime\":\"audio/mp4\"," +
                    "\"sizeBytes\":9}",
            ),
        )
        assertNull(
            WearFrameCodec.peekFileHandshakeId(
                "{\"type\":\"p2w_chat_delta\",\"agent\":{\"working\":false},\"add\":[],\"upd\":[]}",
            ),
        )
        assertNull(WearFrameCodec.peekFileHandshakeId("kaputt"))
    }

    @Test
    fun `snapshot mit cap-ueberzug kommt strukturiert an`() {
        val msgs = (0 until 260).joinToString(",") { i ->
            "{\"serverMsgId\":\"m-$i\",\"fromUser\":false,\"ts\":$i,\"text\":\"n-$i\"," +
                "\"state\":\"read\"}"
        }
        val frame = WearFrameCodec.decode(
            "{\"type\":\"p2w_chat_snapshot\",\"agent\":{\"working\":false},\"msgs\":[$msgs]}",
        ) as com.hermesandroid.bridge.wearcontract.P2WChatSnapshot
        assertEquals(260, frame.msgs.size)
        assertEquals("m-259", frame.msgs.last().serverMsgId)
    }
}
