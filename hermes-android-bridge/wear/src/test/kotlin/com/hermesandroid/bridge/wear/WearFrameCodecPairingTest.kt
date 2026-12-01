package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.W2PKeyPresent
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L: Draht-Verband der 4 neuen Frames auf UHREN-Seite — decode/encode
 * über [WireJson] (Gson-kompatible Feldnamen; Handy-Gson-Spiegel parst exakt
 * diese Formen — Beweisform im WearFrameRouterPairingDeliveryTest der App).
 */
class WearFrameCodecPairingTest {

    @Test
    fun `decode p2w_pair_cfg mit und ohne code`() {
        val frame = WearFrameCodec.decode(
            "{\"type\":\"p2w_pair_cfg\",\"relayUrl\":\"https://192.168.1.7:8443\"," +
                "\"pairingCodeB64\":\"QUJDREVGRw==\",\"agentId\":\"agent-core\",\"alias\":\"Sirs Uhr\"}",
        )
        val cfg = frame as? P2WPairConfig
        assertEquals("https://192.168.1.7:8443", cfg!!.relayUrl)
        assertEquals("QUJDREVGRw==", cfg.pairingCodeB64)
        assertEquals("agent-core", cfg.agentId)
        assertEquals("Sirs Uhr", cfg.alias)
        // code=null fehlen kann (Gson-Parität: fehlende Felder = null):
        val ohne = WearFrameCodec.decode(
            "{\"type\":\"p2w_pair_cfg\",\"relayUrl\":\"ws://10.0.2.2:8792\",\"agentId\":\"a\",\"alias\":\"Uhr\"}",
        ) as P2WPairConfig
        assertEquals(null, ohne.pairingCodeB64)
    }

    @Test
    fun `decode p2w_mode own und mirror`() {
        assertEquals(P2WMode.MODE_OWN, (WearFrameCodec.decode("{\"type\":\"p2w_mode\",\"mode\":\"own\"}") as P2WMode).mode)
        assertEquals(P2WMode.MODE_MIRROR, (WearFrameCodec.decode("{\"type\":\"p2w_mode\",\"mode\":\"mirror\"}") as P2WMode).mode)
        // Gson-Parität: fehlendes Feld = Default "" — das ENGINE-Verband
        // (WearPairingRules.isValidMode) verwirft es; der Codec toleriert still.
        assertEquals("", (WearFrameCodec.decode("{\"type\":\"p2w_mode\"}") as P2WMode).mode)
    }

    @Test
    fun `encode key_present — nur pubs, feldnamen exakt`() {
        val json = WearFrameCodec.encodeKeyPresent("dev-1", "aa11", "bb22")
        assertEquals(
            "{\"type\":\"w2p_key_present\",\"deviceId\":\"dev-1\",\"ikPubHex\":\"aa11\",\"spkPubHex\":\"bb22\"}",
            json,
        )
        val decoded = WearFrameCodec.decodeW2P(json) as W2PKeyPresent
        assertEquals("dev-1", decoded.deviceId)
        assertEquals("aa11", decoded.ikPubHex)
        assertEquals("bb22", decoded.spkPubHex)
    }

    @Test
    fun `encode pair_event mit und ohne detail (gson-parität ohne null-feld)`() {
        val ok = WearFrameCodec.encodePairEvent("cfg_received", true)
        assertEquals(
            "{\"type\":\"w2p_pair_event\",\"step\":\"cfg_received\",\"ok\":true}",
            ok,
        )
        assertFalse(ok.contains("detail"))
        val denied = WearFrameCodec.encodePairEvent("connect_denied", false, "password-required")
        assertEquals(
            "{\"type\":\"w2p_pair_event\",\"step\":\"connect_denied\",\"ok\":false,\"detail\":\"password-required\"}",
            denied,
        )
        val decoded = WearFrameCodec.decodeW2P(denied) as W2PPairEvent
        assertEquals(false, decoded.ok)
        assertEquals("password-required", decoded.detail)
    }

    @Test
    fun `handy-gson-form (router-gegenstück) wird von der uhr dekodiert`() {
        // Das Handy serialisiert mit Gson (WearFrameRouter.toJson) — NULL-Felder
        // weggelassen, gleiche Feldnamen; die Uhr liest exakt diese Form:
        val gsonLike = "{\"type\":\"w2p_key_present\"," +
            "\"deviceId\":\"0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0\"," +
            "\"ikPubHex\":\"0102\"," + "\"spkPubHex\":\"0304\"}"
        val decoded = WearFrameCodec.decodeW2P(gsonLike) as W2PKeyPresent
        assertEquals("0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0", decoded.deviceId)
        assertEquals("0102", decoded.ikPubHex)
    }

    @Test
    fun `wirehex norm kleinhex, unlesbar null`() {
        assertEquals("aa0b", WireHex.encode(byteArrayOf(0xaa.toByte(), 0x0b)))
        assertEquals(2, WireHex.decode("aa0b")!!.size)
        assertNull(WireHex.decode("aa0"))
        assertNull(WearFrameCodec.decode("kein json"))
    }
}
