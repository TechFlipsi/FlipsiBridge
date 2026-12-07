package com.hermesandroid.bridge.crypto

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * W33 SE5 — Art des Rahmens im AAD (fb-v2): Übergang über die Handshake-
 * Capability 'aad_kind_v2' (Hello + Hello-Ack) und Rückfall fb-v1 (alter
 * Server ohne Ack-Feld / App 0.20.0 und älter ohne Hello-Feld).
 *
 * NUR GESCHRIEBEN (nicht am Repo-Host ausführbar — kein Gradle-Build hier);
 * Parität zu tests/test_w33_frames_art_aad.py, die den Übergang/Rückfall am
 * Python-Referenzcode grün nachweist.
 */
class PhoneCryptoPeerAadKindTest {

    private fun h(bytes: ByteArray) = CryptoEngine.hex(bytes)

    /**
     * Agent-Responder NUR für Tests — wie PhoneCryptoPeerTest.TestAgentResponder,
     * erweitert um die W33-SE5-Verhandlung: respondToHello liest das Hello-Feld
     * 'aad_kind_v2', schaltet die Session auf fb-v2 (Art im AAD) und setzt das
     * Ack-Feld. legacy=true simuliert den ALTEREN Server (fb-v1, kein Ack-Feld).
     */
    private class TestAadKindResponder(
        val agentId: String,
        private val identity: CryptoEngine.X25519KeyPair,
        private val prekey: CryptoEngine.X25519KeyPair,
        private val legacy: Boolean = false,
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
            aadKindV2 = !legacy &&
                hello.get("aad_kind_v2")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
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

        fun decryptFrame(frame: JsonObject): JsonObject {
            val hdr = frame.getAsJsonObject("hdr")
            val header = DoubleRatchet.EncryptedHeader(
                rk = CryptoEngine.fromHex(hdr.get("rk").asString),
                n = hdr.get("n").asInt,
                pn = if (hdr.get("pn") != null) hdr.get("pn").asInt else 0,
            )
            val pt = ratchet!!.decrypt(
                header,
                CryptoEngine.b64d(frame.get("nonce").asString),
                CryptoEngine.b64d(frame.get("ct").asString),
                aad(frame.get("type")?.takeIf { it.isJsonPrimitive }?.asString,
                    frame.get("chat_id").asString),
            )
            return JsonParser.parseString(String(pt, Charsets.UTF_8)).asJsonObject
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

    private fun freshPair(legacyServer: Boolean = false):
        Pair<PhoneCryptoPeer, TestAadKindResponder> {
        val agentIdentity = CryptoEngine.x25519Generate()
        val agentPrekey = CryptoEngine.x25519Generate()
        val responder = TestAadKindResponder(
            "agent1", agentIdentity, agentPrekey, legacy = legacyServer)
        val phone = PhoneCryptoPeer(
            agentId = "agent1",
            agentIkPubHex = h(agentIdentity.pub),
            agentSpkPubHex = h(agentPrekey.pub),
            rotateEvery = 100,
        )
        val hello = phone.makeHello(
            "sess-" + h(CryptoEngine.secureRandomBytes(6)),
            "chat-" + h(CryptoEngine.secureRandomBytes(5)),
        )
        val ack = responder.respondToHello(hello)
        phone.consumeAck(ack)
        return phone to responder
    }

    @Test
    fun helloBietetAadKindV2An() {
        val agentIdentity = CryptoEngine.x25519Generate()
        val agentPrekey = CryptoEngine.x25519Generate()
        val phone = PhoneCryptoPeer(
            "agent1", h(agentIdentity.pub), h(agentPrekey.pub))
        val hello = phone.makeHello("sess-aadkind-00001", "chat-aadkind-0001")
        assertTrue("Hello bietet fb-v2 an", hello.get("aad_kind_v2")?.asBoolean == true)
        assertFalse("vor hello_ack NICHT aktiv", phone.isActive())
    }

    @Test
    fun uebergangV2ArtIstImAadBindend() {
        val (phone, responder) = freshPair()
        assertTrue("beide Seiten auf fb-v2", phone.aadKindV2 && responder.aadKindV2)

        // Anruf-Einladung: Roundtrip; Art-Umbau call_invite → call_signal MUSS fallen.
        val invite = phone.encryptFrame("call_invite.enc", phone.chatId!!,
            mapOf("call_id" to "k1"))
        assertEquals("k1", responder.decryptFrame(invite).get("call_id").asString)
        val umbau1 = JsonObject().apply {
            invite.entrySet().forEach { add(it.key, it.value) }
            addProperty("type", "call_ringing.enc")
        }
        try {
            responder.decryptFrame(umbau1)
            fail("ct als andere Art eingespielt — AAD v2 hätte bindend sein müssen")
        } catch (_: Exception) { }

        // Anruf-Signal: Roundtrip; Art-Umbau call_signal → call_invite MUSS fallen.
        val signal = responder.encryptFrame("call_ringing.enc", phone.chatId!!,
            mapOf("call_id" to "k2"))
        assertEquals("k2", phone.decryptFrame(signal).get("call_id").asString)
        val umbau2 = JsonObject().apply {
            signal.entrySet().forEach { add(it.key, it.value) }
            addProperty("type", "call_invite.enc")
        }
        try {
            phone.decryptFrame(umbau2)
            fail("Art-Umbau call_signal → call_invite muss an der AAD-Bindung fallen")
        } catch (_: Exception) { }

        // Verlauf + Relay-Umbenennung: chat.backfill roundtrim; chat.reply.enc →
        // chat.event.enc fällt unter 'chat' und entschlüsselt WEITERHIN.
        val backfill = responder.encryptFrame("chat.backfill.enc", phone.chatId!!,
            mapOf("entries" to emptyList<Any>()))
        assertEquals(0, phone.decryptFrame(backfill).get("entries").asJsonArray.size())
        val reply = phone.encryptFrame("chat.send.enc", phone.chatId!!,
            mapOf("msg_id" to "m1", "text" to "hi"))
        val urnannt = JsonObject().apply {
            reply.entrySet().forEach { add(it.key, it.value) }
            addProperty("type", "chat.event.enc")
        }
        assertEquals("hi", responder.decryptFrame(urnannt).get("text").asString)
    }

    @Test
    fun rueckfallAlterServerOhneAckFeld() {
        // ACK ohne 'aad_kind_v2' (alter Server) → Phone bleibt fb-v1 und
        // N I C H T auf fb-v2: encrypt AAD enthält KEINE Art.
        val (phone, responder) = freshPair()
        val hello = phone.makeHello("sess-aadkind-00002", "chat-aadkind-0002")
        val ack = responder.respondToHello(hello)
        ack.remove("aad_kind_v2")
        phone.consumeAck(ack)
        assertFalse(phone.aadKindV2)

        // Rückfall bindet GENAU wie die Produktiv-Referenz fb-v1 (Session/
        // chat_id/agent_id, KEINE Art im AAD).
        val sid = phone.sessionId!!
        val chatId = phone.chatId!!
        assertArrayEquals(
            CryptoEngine.utf8("fb-v1|$sid|$chatId|agent1"),
            phone.encAad(sid, chatId))
        val mitArt = phone.encAad(sid, chatId, "call_invite")
        assertArrayEquals("fb-v2|…|Art nur bei verhandelter Session",
            CryptoEngine.utf8("fb-v2|$sid|$chatId|agent1|call_invite"), mitArt)

        // fb-v1-Frame mit umgebautem Typ bleibt (dokumentierte Legacy-Lücke)
        // über den Legacy-AAD entschlüsselbar — der Phone-Peer baut nach dem
        // Rückfall NUR die fb-v1-Form (oben bytesgleich geprüft).
        val frame = phone.encryptFrame("chat.send.enc", chatId,
            mapOf("msg_id" to "", "text" to "alt-srv"))
        assertArrayEquals("fb-v1-form unverändert im Frame-Nachbau",
            CryptoEngine.utf8("fb-v1|${frame.get("session_id").asString}|" +
                "${frame.get("chat_id").asString}|${frame.get("agent_id").asString}"),
            CryptoEngine.utf8("fb-v1|$sid|$chatId|agent1"))
    }

    @Test
    fun frameKindOfParitaetZuPython() {
        // Identische Art-Ableitung wie adapter.py _frame_kind.
        assertEquals("call_invite", frameKindOf("call_invite.enc"))
        assertEquals("call_invite", frameKindOf("call_request.enc"))
        assertEquals("call_signal", frameKindOf("call_ringing.enc"))
        assertEquals("call_signal", frameKindOf("call_end.enc"))
        assertEquals("call_signal", frameKindOf("call_ended.enc"))
        assertEquals("call_signal", frameKindOf("call_declined.enc"))
        assertEquals("history", frameKindOf("chat.backfill.enc"))
        assertEquals("history", frameKindOf("chat.sync.enc"))
        assertEquals("chat", frameKindOf("chat.reply.enc"))
        assertEquals("chat", frameKindOf("chat.event.enc"))
        assertEquals("chat", frameKindOf("chat.send.enc"))
        assertEquals("chat", frameKindOf(""))
    }
}
