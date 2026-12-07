package com.hermesandroid.bridge.crypto

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * W33-Prüfer-Fund F1: Ein fehlender Ratchet (Null) wurde in decryptFrame als
 * „GCM-Tag ungültig“ gemeldet — die Kotlin-Null (ratchet!!) fiel in den ge-
 * neren Catch und verfärbte einen Programmfehler zum vermeintlichen Krypto-
 * Versagen. Korrektur: fail-fast RatchetException (Parität encryptFrame) und
 * RatchetException wird unverfälscht weitergereicht (mit 0,25-s-Sleep gegen
 * Timing-Abfragerechte).
 */
class PhoneCryptoPeerMissingRatchetTest {

    /** Frame-Hülle, die bis zum Ratchet-Aufruf durch alle Vorab-Prüfungen kommt. */
    private fun plausibleFrame(sid: String): JsonObject {
        // Zähler-Verband: nonce[..4..12] = Long-BigEndian(n); n = 0 → 8×0x00.
        val nonce = CryptoEngine.secureRandomBytes(4) + ByteArray(8)
        val ct = CryptoEngine.secureRandomBytes(32)
        return JsonObject().apply {
            addProperty("type", "chat.send.enc")
            addProperty("session_id", sid)
            addProperty("chat_id", "chat-aaaa-1111")
            add("hdr", JsonObject().apply {
                addProperty("rk", CryptoEngine.hex(CryptoEngine.secureRandomBytes(32)))
                addProperty("n", 0)
                addProperty("pn", 0)
            })
            addProperty("nonce", CryptoEngine.b64e(nonce))
            addProperty("ct", CryptoEngine.b64e(ct))
            addProperty("ts", System.currentTimeMillis())
        }
    }

    /** Macht den Ratchet-Zustand test-erreichbar (private Var, JVM-Reflexion). */
    private fun nullOutRatchet(phone: PhoneCryptoPeer) {
        val field = PhoneCryptoPeer::class.java.getDeclaredField("ratchet")
        field.isAccessible = true
        field.set(phone, null)
    }

    @Test
    fun fehlender_ratchet_bennent_den_programmfehler_nicht_gcm_tag() {
        val phone = PhoneCryptoPeer(
            agentId = "agent1",
            agentIkPubHex = CryptoEngine.hex(CryptoEngine.x25519Generate().pub),
            agentSpkPubHex = CryptoEngine.hex(CryptoEngine.x25519Generate().pub),
        )
        val sid = "sess-missingratchet-01"
        phone.makeHello(sid, "chat-aaaa-1111")
        nullOutRatchet(phone)

        try {
            phone.decryptFrame(plausibleFrame(sid))
            fail("decryptFrame MUSS ohne Ratchet scheitern")
        } catch (e: RatchetException) {
            // W33-F1: Zustandsfehler unverfärbt benannt (kein GCM-Tag-Fail).
            assertEquals("kein Ratchet — zuerst Handshake", e.message)
        } catch (e: CryptoFrameException) {
            fail("F1: fehlender Ratchet wurde als „${e.message}“ gemeldet — die Verfärbung")
        }
    }

    @Test
    fun echte_gcm_verletzung_bleibt_weiterhin_gcm_tag_meldung() {
        // Paritäts-Sicherheit: die Korrektur ändert NICHT die echte ct-Fälschungs-
        // Meldung. Vollständiger Handshake (verify-ACK), dann fremder Ratchet-
        // Key im hdr → die Kette decryptet die Fälschung → GCM-Tag-Versagen.
        val agentIdentity = CryptoEngine.x25519Generate()
        val agentPrekey = CryptoEngine.x25519Generate()
        val phone = PhoneCryptoPeer(
            agentId = "agent1",
            agentIkPubHex = CryptoEngine.hex(agentIdentity.pub),
            agentSpkPubHex = CryptoEngine.hex(agentPrekey.pub),
        )
        val sid = "sess-gcmcheck-0001"
        val hello = phone.makeHello(sid, "chat-aaaa-1111")
        val ikP = CryptoEngine.fromHex(hello.get("ik_pub").asString)
        val ekP = CryptoEngine.fromHex(hello.get("ek_pub").asString)
        val spkP = CryptoEngine.fromHex(hello.get("spk_pub").asString)
        val dh1 = CryptoEngine.x25519Dh(agentIdentity.priv, ekP)
        val dh2 = CryptoEngine.x25519Dh(agentIdentity.priv, ikP)
        val dh3 = CryptoEngine.x25519Dh(agentPrekey.priv, ekP)
        val kdf = fbV1Kdf(dh1, dh2, dh3, ByteArray(0), sid, "agent1", ikP, ekP, spkP, agentIdentity.pub, agentPrekey.pub)
        val responderPub = CryptoEngine.x25519Generate().pub
        val ackNonce = CryptoEngine.secureRandomBytes(12)
        val ackCt = CryptoEngine.aesGcmEncrypt(
            kdf.kInit, ackNonce,
            CryptoEngine.utf8("flipsi-verify-v1|$sid"),
            CryptoEngine.utf8("fb-v1|$sid|agent1"),
        )
        phone.consumeAck(JsonObject().apply {
            addProperty("type", "crypto.hello_ack")
            addProperty("v", 1)
            addProperty("session_id", sid)
            addProperty("agent_id", "agent1")
            addProperty("kex_pub", CryptoEngine.hex(responderPub))
            addProperty("nonce", CryptoEngine.b64e(ackNonce))
            addProperty("ct", CryptoEngine.b64e(ackCt))
        })

        try {
            phone.decryptFrame(plausibleFrame(sid))
            fail("decryptFrame MUSS bei gefälschtem ct scheitern")
        } catch (e: RatchetException) {
            fail("echte GCM-Verletzung ist KEIN Ratchet-Zustandsfehler: ${e.message}")
        } catch (e: CryptoFrameException) {
            assertEquals("GCM-Tag ungültig", e.message)
        }
    }
}
