package com.hermesandroid.bridge.crypto

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * P1 a (Parität zu 3d6e780): Das Klartext-Hello trägt die aktuelle Kennung
 * der Unterhaltung (Feld `chat_id`) — der Vermittlungsdienst reicht sie
 * durch (tools/android_relay.py, 8–128/UTF-8, ungültig = 400) und der
 * Adapter bindet sie je Gerät (contrib/hermes-chat-plugin/adapter.py,
 * `_handle_crypto_hello`, Form-Gate `_CHAT_ID_HANDSHAKE_RE`:
 * `^[A-Za-z0-9][A-Za-z0-9_.-]{7,127}$`). Die Tests fixieren: Feldname,
 * Wert, Form-Gate und die Aufrufer-Muster (`chat-` + 12 Hex).
 */
class PhoneCryptoPeerHelloChatIdTest {

    private fun h(bytes: ByteArray) = CryptoEngine.hex(bytes)

    private fun freshPhone(agentId: String = "agent1"): PhoneCryptoPeer {
        val agentIk = CryptoEngine.x25519Generate()
        val agentSpk = CryptoEngine.x25519Generate()
        return PhoneCryptoPeer(
            agentId = agentId,
            agentIkPubHex = h(agentIk.pub),
            agentSpkPubHex = h(agentSpk.pub),
        )
    }

    @Test
    fun helloTraegtChatIdImKlartext() {
        val phone = freshPhone()
        val hello: JsonObject = phone.makeHello("sess-chatid-0001", "chat-chatid-001")
        assertEquals(
            "Klartext-Hello enthält das Feld `chat_id` (Relay-Gate-Name)",
            "chat-chatid-001", hello.get("chat_id")?.asString,
        )
        assertEquals(
            "Kennung zusätzlich am Peer gemerkt (enc-AAD-Bindung unverändert)",
            "chat-chatid-001", phone.chatId,
        )
    }

    @Test
    fun helloIgnorierenNachtraeglicheFremdFeldAenderungNicht() {
        // Extra-Feld darf den Responder nicht stören (Server ignoriert
        // Unbekanntes nur bei VALIDER Form — hier bleibt alles valide).
        val phone = freshPhone()
        val hello = phone.makeHello("sess-chatid-0002", "chat-chatid-002")
        assertTrue(hello.has("chat_id"))
        assertEquals("crypto.hello", hello.get("type").asString)
    }

    @Test
    fun formGateAkzeptiertAufruferMuster() {
        // Produktion: RelayClient/WearRelayClient bauen `chat-` + 12 Hex.
        assertTrue(isChatIdHandshakeForm("chat-" + h(CryptoEngine.secureRandomBytes(6))))
        assertTrue(isChatIdHandshakeForm("chat-schema-0001"))
        assertTrue(isChatIdHandshakeForm("chat-cross01"))
        assertTrue("8 Zeichen = Minimum", isChatIdHandshakeForm("chatid01"))
        assertTrue("128 Zeichen = Maximum", isChatIdHandshakeForm("a".repeat(127) + "0"))
    }

    @Test
    fun formGateVerwirftSchrottForm() {
        assertFalse(isChatIdHandshakeForm(null))
        assertFalse("7 Zeichen = zu kurz", isChatIdHandshakeForm("chatid0"))
        assertFalse("129 Zeichen = zu lang", isChatIdHandshakeForm("a".repeat(128) + "0"))
        assertFalse("Leerzeichen verboten", isChatIdHandshakeForm("chat id01"))
        assertFalse("Leerzeichen am Rand", isChatIdHandshakeForm("chat-id01 "))
        assertFalse("kein + ", isChatIdHandshakeForm("chat+id01"))
        assertFalse("kein / ", isChatIdHandshakeForm("chat/id01"))
        assertFalse("erstes Zeichen muss alphanumerisch sein",
            isChatIdHandshakeForm("-chatid01"))
        assertFalse("nicht-ASCII", isChatIdHandshakeForm("chät-id01"))
    }

    @Test
    fun makeHelloWirftBeiSchrottChatId() {
        val phone = freshPhone()
        // Schrott-Form fail-fast lokal statt Relay-400/Adapter-Stillschweigen.
        try {
            phone.makeHello("sess-chatid-0003", "chat id01")
            fail("erwartet IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("chat_id"))
        }
        try {
            phone.makeHello("sess-chatid-0004", "-chatid01")
            fail("erwartet IllegalArgumentException (erstes Zeichen)")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("chat_id"))
        }
    }
}
