package com.hermesandroid.bridge.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SE6/N4: Zuordnungs-Guard für crypto.hello_ack — die Verbindungsbestätigung
 * wird NUR bei übereinstimmender Agenten-Kennung dem laufenden Handshake
 * zugeordnet. Abweichende Kennung (Alt-Relay, Querrouter, Spoof bei passender
 * Session-ID) = Frame verwerfen, Pending Peer unangetastet lassen.
 */
class HelloAckRoutingTest {

    @Test
    fun passendeKennungWirdZugeordnet() {
        assertTrue(isOwnHelloAck("agent-1", "agent-1"))
        // Der Vermittlungsdienst normalisiert agent_id klein — der Peer
        // kam aus derselben Liste; Schreibweise ist kein Sicherheitsmerkmal.
        assertTrue(isOwnHelloAck("Agent-1", "agent-1"))
    }

    @Test
    fun abweichendeKennungWirdVerworfen() {
        assertFalse("fremder Agent", isOwnHelloAck("agent-2", "agent-1"))
        assertFalse("Präfix-Ähnlichkeit trennt nicht",
            isOwnHelloAck("agent-1-alt", "agent-1"))
        assertFalse("gespoolter Alt-Agent mit gleicher Kennung-Schreibweise",
            isOwnHelloAck("agent1", "agent-1"))
    }

    @Test
    fun fehlendeKennungFailClosed() {
        assertFalse(isOwnHelloAck(null, "agent-1"))
        assertFalse(isOwnHelloAck("agent-1", null))
        assertFalse(isOwnHelloAck(null, null))
        assertFalse(isOwnHelloAck("", "agent-1"))
        assertFalse(isOwnHelloAck("   ", "agent-1"))
        assertFalse(isOwnHelloAck("agent-1", ""))
    }

    @Test
    fun randLeerzeichenIstUnrelevant() {
        // Trim beidseitig: Whitespaces im Frame sind kein Kennungs-Merkmal.
        assertTrue(isOwnHelloAck(" agent-1 ", " agent-1"))
    }
}
