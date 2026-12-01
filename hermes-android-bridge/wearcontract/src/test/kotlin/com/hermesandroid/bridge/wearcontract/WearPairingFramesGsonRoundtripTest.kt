package com.hermesandroid.bridge.wearcontract

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L: Gson-Roundtrip je NEUEM Pairing-Frame (Design-SSOT §11 — Form wie
 * WearFramesGsonRoundtripTest): exakt die 4 additiven Typen plus Typ-Registry
 * (9 Bestand + 4 neu = 13 DISTINCT, [L8]).
 */
class WearPairingFramesGsonRoundtripTest {

    private val gson = Gson()

    private inline fun <reified T : Any> roundtrip(frame: T): T =
        gson.fromJson(gson.toJson(frame), T::class.java)

    @Test
    fun `p2w_pair_cfg roundtrip mit code`() {
        val frame = P2WPairConfig(
            type = P2WPairConfig.TYPE,
            relayUrl = "https://192.168.1.7:8443",
            pairingCodeB64 = "QUJDREVGRw==",
            agentId = "agent-core",
            alias = "Sirs Uhr",
        )
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `p2w_pair_cfg roundtrip ohne code null bleibt null`() {
        val json = gson.toJson(
            P2WPairConfig(
                type = P2WPairConfig.TYPE,
                relayUrl = "ws://10.0.2.2:8443",
                pairingCodeB64 = null,
                agentId = "agent-core",
                alias = "Uhr",
            ),
        )
        val back = gson.fromJson(json, P2WPairConfig::class.java)
        assertEquals(null, back.pairingCodeB64)
        // Gson-Standard: null-Felder WEGGELASSEN — das Feld darf im JSON nicht stehen.
        assertFalse(json.contains("pairingCodeB64"))
    }

    @Test
    fun `p2w_mode roundtrip own und mirror`() {
        val own = P2WMode(type = P2WMode.TYPE, mode = P2WMode.MODE_OWN)
        val mirror = P2WMode(type = P2WMode.TYPE, mode = P2WMode.MODE_MIRROR)
        assertEquals(own, roundtrip(own))
        assertEquals(mirror, roundtrip(mirror))
    }

    @Test
    fun `w2p_key_present roundtrip hex-norm`() {
        val frame = W2PKeyPresent(
            type = W2PKeyPresent.TYPE,
            deviceId = "0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0",
            ikPubHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90112233445566778899aabbccddeeff00",
            spkPubHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20",
        )
        assertEquals(frame, roundtrip(frame))
    }

    @Test
    fun `w2p_pair_event roundtrip ok und fehler-kurzel`() {
        val ok = W2PPairEvent(type = W2PPairEvent.TYPE, step = WearPairingRules.STEP_SESSION_ACTIVE, ok = true, detail = null)
        val denied = W2PPairEvent(type = W2PPairEvent.TYPE, step = WearPairingRules.STEP_CONNECT_DENIED, ok = false, detail = WearPairingRules.DETAIL_PASSWORD_REQUIRED)
        assertEquals(ok, roundtrip(ok))
        assertEquals(denied, roundtrip(denied))
        // Null-Default: detail=null bleibt verbandsgleich ohne das Feld im JSON.
        assertFalse(gson.toJson(ok).contains("detail"))
    }

    @Test
    fun `typ-registry 13 distinct — 9 bestand plus 4 neu (L8)`() {
        val types = listOf(
            W2PTextSend.TYPE, W2PVoiceSend.TYPE, W2PPlaybackRequest.TYPE, W2PReadUp.TYPE,
            P2WChatSnapshot.TYPE, P2WChatDelta.TYPE, P2WVoiceReady.TYPE, P2WPinConfig.TYPE,
            P2WOfflineHint.TYPE,
            P2WPairConfig.TYPE, P2WMode.TYPE, W2PKeyPresent.TYPE, W2PPairEvent.TYPE,
        )
        assertEquals(13, types.size)
        assertEquals(13, types.toSet().size)
        // Neue Typen exakt je Spec §4:
        assertEquals("p2w_pair_cfg", P2WPairConfig.TYPE)
        assertEquals("p2w_mode", P2WMode.TYPE)
        assertEquals("w2p_key_present", W2PKeyPresent.TYPE)
        assertEquals("w2p_pair_event", W2PPairEvent.TYPE)
        // [L1] BESCHLUSS-Gate: kein Passwort-Feld im cfg-Frame-JSON (auch nicht als Rest).
        val cfgJson = gson.toJson(P2WPairConfig("p2w_pair_cfg", "https://x", "QUJD", "a", "Uhr"))
        assertFalse(cfgJson.contains("Password"))
        assertFalse(cfgJson.contains("password"))
    }

    @Test
    fun `konfig-tragende Feldnamen exakt je Spec`() {
        val json = gson.toJson(P2WPairConfig("p2w_pair_cfg", "https://x", "QUJD", "a", "Uhr"))
        assertTrue(json.contains("\"relayUrl\""))
        assertTrue(json.contains("\"pairingCodeB64\""))
        assertTrue(json.contains("\"agentId\""))
        assertTrue(json.contains("\"alias\""))
        val keyJson = gson.toJson(W2PKeyPresent("w2p_key_present", "d", "aa", "bb"))
        assertTrue(keyJson.contains("\"deviceId\""))
        assertTrue(keyJson.contains("\"ikPubHex\""))
        assertTrue(keyJson.contains("\"spkPubHex\""))
        val evJson = gson.toJson(W2PPairEvent("w2p_pair_event", "enrolled", true))
        assertTrue(evJson.contains("\"step\""))
        assertTrue(evJson.contains("\"ok\""))
    }
}
