package com.hermesandroid.bridge.wear

import com.google.gson.Gson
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
 * W30 M2-L: Router-Zustell-Asserts [L6] — JE neuer Vertrags-Typ wird in
 * WearFrameRouter.fromJson explizit ZUGESTELLT (ALLOWLIST ≠ ZUSTELLUNG; der
 * else-Verwerf-Weg darf die neuen Typen nie treffen), plus die [L4]-Logcat-
 * Redaktion über peekType (Body NIE in einer Log-Zeile).
 */
class WearFrameRouterPairingDeliveryTest {

    private val gson = Gson()

    @Test
    fun `w2p_key_present wird zugestellt — kein else-verwerfen (L6)`() {
        val frame = W2PKeyPresent(
            deviceId = "0b7cf7d4-1c2f-4e8a-9a3d-7f1ea2b6c9d0",
            ikPubHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90112233445566778899aabbccddeeff00",
            spkPubHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20",
        )
        val decoded = WearFrameRouter.fromJson(gson.toJson(frame))
        assertTrue(decoded is W2PKeyPresent)
        assertEquals(frame, decoded)
    }

    @Test
    fun `w2p_pair_event wird zugestellt — mit fehler-kurzel (L6)`() {
        val frame = W2PPairEvent(
            step = "connect_denied", ok = false,
            detail = "password-required",
        )
        val decoded = WearFrameRouter.fromJson(gson.toJson(frame))
        assertTrue(decoded is W2PPairEvent)
        assertEquals(frame, decoded)
    }

    @Test
    fun `p2w_pair_cfg ist im router mappbar (richtungs-abwehr, L6-Branch)`() {
        val frame = P2WPairConfig(
            relayUrl = "https://192.168.1.7:8443",
            pairingCodeB64 = "QUJDREVGRw==",
            agentId = "agent-core",
            alias = "Sirs Uhr",
        )
        val decoded = WearFrameRouter.fromJson(gson.toJson(frame))
        assertTrue(decoded is P2WPairConfig)
        assertEquals(frame, decoded)
    }

    @Test
    fun `p2w_mode ist im router mappbar (L6-Branch)`() {
        val frame = P2WMode(mode = P2WMode.MODE_OWN)
        val decoded = WearFrameRouter.fromJson(gson.toJson(frame))
        assertTrue(decoded is P2WMode)
        assertEquals(frame, decoded)
    }

    @Test
    fun `type-strand fehlt → null (else-weg bleibt für fremde formen)`() {
        assertNull(WearFrameRouter.fromJson("""{"type":"fremd_typ","x":1}"""))
        assertNull(WearFrameRouter.fromJson("kein json"))
        assertNull(WearFrameRouter.fromJson("[]"))
    }

    @Test
    fun `peekType redaktion — nur type, nie body-inhalt (L4)`() {
        val sensitive = P2WPairConfig(
            relayUrl = "https://192.168.1.7:8443",
            pairingCodeB64 = "GEHEIMCODE_B64==",
            agentId = "agent-core",
            alias = "Sirs Uhr",
        )
        val json = gson.toJson(sensitive)
        assertEquals("p2w_pair_cfg", WearFrameRouter.peekType(json))
        // Die Redaktion selbst trägt das Geheimnis NICHT:
        val peeked = WearFrameRouter.peekType(json)
        assertFalse(peeked!!.contains("GEHEIMCODE"))
        // Fehl-Formen: ehrlich null (der Aufrufer loggt Länge statt Inhalt):
        assertNull(WearFrameRouter.peekType("kein json"))
        assertNull(WearFrameRouter.peekType("""{"noType":1}"""))
    }

    @Test
    fun `serializer-seite unverändert — toJson trägt vertrags-feldnamen`() {
        val frame = W2PPairEvent(step = "session_active", ok = true)
        val json = WearFrameRouter.toJson(frame)
        assertTrue(json.contains("\"step\""))
        assertTrue(json.contains("\"ok\""))
        assertEquals(frame, WearFrameRouter.fromJson(json) as W2PPairEvent)
    }
}
