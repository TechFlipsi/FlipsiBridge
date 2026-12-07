package com.hermesandroid.bridge.crypto

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * W33-SE6 (S2) — verzögerte Zustellung: Antworten des Assistenten, die beim
 * Relay ZWISCHENGELAGERT waren (Handy länger offline), scheiterten an der
 * 10-min-Vergangenheits-Prüfung beim Entschlüsseln („Frame zu alt (>10 min)“)
 * und wurden still verworfen.
 *
 * NUR GESCHRIEBEN (nicht am Repo-Host ausführbar — kein Gradle/Android-SDK
 * hier; die core-JVM-Tests laufen später beim Koordinator). OHNE die Korrektur
 * scheitert `zwischengelagerterFrameWirdZugestellt` mit
 * CryptoFrameException „Frame zu alt (>10 min)“ — der Test beweist den
 * Defekt und die Heilung schriftlich.
 *
 * Replay-Sicherheit bleibt beweiskrändig geprüft: derselbe Frame ZWEIMAL →
 * zweiter Konsum scheitert (Ratchet-Konsum), Zukunfts-ts bleibt geblockt.
 */
class PhoneCryptoPeerDelayedDeliveryTest {

    private fun h(bytes: ByteArray) = CryptoEngine.hex(bytes)

    /**
     * Agent-Responder NUR für Tests (Muster PhoneCryptoPeerAadKindTest.
     * TestAadKindResponder): fb-v2-Verhandlung über 'aad_kind_v2' im Hello,
     * Rückfall fb-v1.
     */
    private class TestAgentResponder(
        val agentId: String,
        private val identity: CryptoEngine.X25519KeyPair,
        private val prekey: CryptoEngine.X25519KeyPair,
    ) {
        var sessionId: String? = null
        var aadKindV2: Boolean = false
        var ratchet: DoubleRatchet? = null

        fun respondToHello(hello: JsonObject): JsonObject {
            val sid = hello.get("session_id").asString
            sessionId = sid
            val ikP = CryptoEngine.fromHex(hello.get("ik_pub").asString)
            val ekP = CryptoEngine.fromHex(hello.get("ek_pub").asString)
            val spkP = CryptoEngine.fromHex(hello.get("spk_pub").asString)
            val dh1 = CryptoEngine.x25519Dh(identity.priv, ekP)
            val dh2 = CryptoEngine.x25519Dh(identity.priv, ikP)
            val dh3 = CryptoEngine.x25519Dh(prekey.priv, ekP)
            val kdf = fbV1Kdf(dh1, dh2, dh3, ByteArray(0), sid, agentId,
                ikP, ekP, spkP, identity.pub, prekey.pub)
            val r = DoubleRatchet(kdf.root0, rotateEvery = 100)
            r.initResponder(ekP)
            ratchet = r
            aadKindV2 = hello.get("aad_kind_v2")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
            val ackNonce = CryptoEngine.secureRandomBytes(12)
            val ackCt = CryptoEngine.aesGcmEncrypt(
                kdf.kInit, ackNonce,
                CryptoEngine.utf8("flipsi-verify-v1|$sid"),
                CryptoEngine.utf8("fb-v1|$sid|$agentId"),
            )
            return JsonObject().apply {
                addProperty("type", "crypto.hello_ack")
                addProperty("v", 1)
                addProperty("session_id", sid)
                addProperty("agent_id", agentId)
                addProperty("kex_pub", CryptoEngine.hex(r.dhPubForTest()!!))
                addProperty("nonce", CryptoEngine.b64e(ackNonce))
                addProperty("ct", CryptoEngine.b64e(ackCt))
                if (aadKindV2) addProperty("aad_kind_v2", true)
            }
        }

        private fun aad(frameType: String?, chatId: String): ByteArray {
            val sid = sessionId!!
            return if (aadKindV2 && frameType != null) {
                CryptoEngine.utf8(
                    "fb-v2|$sid|$chatId|$agentId|${frameKindOf(frameType)}")
            } else {
                CryptoEngine.utf8("fb-v1|$sid|$chatId|$agentId")
            }
        }

        fun encryptFrame(frameType: String, chatId: String, payload: Map<String, Any?>): JsonObject {
            val sid = sessionId!!
            val enc = ratchet!!.encrypt(
                CryptoEngine.utf8(CryptoEngine.canonicalJson(payload)),
                aad(frameType, chatId),
            )
            return JsonObject().apply {
                addProperty("type", frameType)
                addProperty("v", 1)
                addProperty("session_id", sid)
                addProperty("chat_id", chatId)
                addProperty("agent_id", agentId)
                add("hdr", JsonObject().apply {
                    addProperty("rk", enc.rkHex)
                    addProperty("n", enc.n)
                    addProperty("pn", enc.pn)
                })
                addProperty("nonce", CryptoEngine.b64e(enc.nonce))
                addProperty("ct", CryptoEngine.b64e(enc.ct))
                addProperty("ts", System.currentTimeMillis())
            }
        }
    }

    private fun freshPair():
        Pair<PhoneCryptoPeer, TestAgentResponder> {
        val agentIdentity = CryptoEngine.x25519Generate()
        val agentPrekey = CryptoEngine.x25519Generate()
        val responder = TestAgentResponder("agent1", agentIdentity, agentPrekey)
        val phone = PhoneCryptoPeer(
            agentId = "agent1",
            agentIkPubHex = h(agentIdentity.pub),
            agentSpkPubHex = h(agentPrekey.pub),
            rotateEvery = 100,
        )
        val chatId = "chat-" + h(CryptoEngine.secureRandomBytes(6))
        val hello = phone.makeHello(
            "sess-" + h(CryptoEngine.secureRandomBytes(6)),
            chatId,
        )
        val ack = responder.respondToHello(hello)
        phone.consumeAck(ack)
        return phone to responder
    }

    @Test
    fun zwischengelagerterFrameWirdZugestellt() {
        val (phone, agent) = freshPair()
        // Handy 20 Minuten offline — die Antwort lag beim Relay zwischen.
        val altTs = System.currentTimeMillis() - 20 * 60 * 1000L
        val frame = agent.encryptFrame(
            "chat.event.enc",
            phone.chatId ?: error("keine Session-chat_id"),
            mapOf("text" to "zwischengelagerte Antwort"),
        )
        frame.addProperty("ts", altTs)
        // OHNE Korrektur: CryptoFrameException „Frame zu alt (>10 min)“.
        val pt = phone.decryptFrame(frame)
        assertEquals("zwischengelagerte Antwort", pt.get("text").asString)
    }

    @Test
    fun replayBleibtGeblockt_undZukunftTsAuch() {
        val (phone, agent) = freshPair()
        val chatId = phone.chatId ?: error("keine Session-chat_id")
        val frame = agent.encryptFrame(
            "chat.event.enc", chatId, mapOf("text" to "einmalig"),
        )
        frame.addProperty("ts", System.currentTimeMillis() - 15 * 60 * 1000L)
        // Erste Zustellung (verzögert) geht durch…
        phone.decryptFrame(frame)
        // … dieselbe Nachricht NOCHMALS (Replay) scheitert am Ratchet-Konsum
        // — die gelockerte Vergangenheits-Prüfung öffnet KEIN Replay-Fenster.
        try {
            phone.decryptFrame(frame)
            fail("Replay darf nicht zweimal entschlüsseln")
        } catch (e: CryptoFrameException) {
            assertTrue(e.message!!.isNotBlank())
        }
        // Sanity-Bound bleibt: massiv Zukunfts-ts wird weiter verworfen.
        val zukunft = agent.encryptFrame(
            "chat.event.enc", chatId, mapOf("text" to "zukunft"),
        )
        zukunft.addProperty("ts", System.currentTimeMillis() + 60 * 60 * 1000L)
        try {
            phone.decryptFrame(zukunft)
            fail("Zukunfts-ts muss geblockt bleiben")
        } catch (e: CryptoFrameException) {
            assertEquals("Frame-ts in der Zukunft (>10 min)", e.message)
        }
    }
}
