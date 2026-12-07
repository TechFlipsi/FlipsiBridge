package com.hermesandroid.bridge.client

/**
 * SE6/N4: Zuordnungs-Guard für crypto.hello_ack (Kompagnon zu
 * [isOwnSessionReset] in SessionResetBehavior.kt).
 *
 * Der hello_ack-Frame kommt als WS-Frame über den Vermittlungsdienst und
 * nennt BEIDES: session_id UND agent_id. Bisher hing die App den verifizierten
 * Peer allein an der session_id hervor und hing ihn an der im Frame
 * GENANNTEN agent_id in cryptoSessions ein — eine fremde/vertauschte
 * Kennung bei passender Session-ID (Alt-Relay, Querrouter, gespoolter
 * Alt-Frame) verdrängte sonst den Slot des echten Agenten.
 *
 * Bewusst als eigene, seiteneffektfreie Funktion (kein Zugriff auf die
 * privaten RelayClient-Interna): JVM-testbarer Vertrag — TRUE nur, wenn
 * die Kennung des Frames zur Kennung des Handshakes des Peers passt.
 *
 * Fail-closed: fehlende/leere Kennung auf JEDER Seite = false (verwerfen).
 * Vergleich nach Trim, Groß-/Kleinschreibung egal (der Vermittlungsdienst
 * normalisiert agent_id klein — der Peer-Agenten kam aus derselben Liste).
 */
fun isOwnHelloAck(frameAgentId: String?, handshakeAgentId: String?): Boolean {
    val frame = frameAgentId?.trim().orEmpty()
    val own = handshakeAgentId?.trim().orEmpty()
    if (frame.isEmpty() || own.isEmpty()) return false
    return frame.equals(own, ignoreCase = true)
}
