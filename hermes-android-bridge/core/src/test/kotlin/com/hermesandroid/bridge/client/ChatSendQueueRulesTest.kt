package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-SE6 (S3) — Send-Warteschlange mit begrenztem Neu-Senden: reine JVM-
 * Regel (Vorbild WearRelaySpoolRules) — RelayClient führt nur aus.
 *
 * NUR GESCHRIEBEN (JVM-Tests, kein Android-Bezug; am Repo-Host kein Gradle —
 * Ausführung später beim Koordinator). Ohne die Regel (sendChat markierte
 * nur '✕ Fehlgeschlagen') ist diese Zustandsmaschine gar nicht ausdrückbar:
 * die Tests fordern enqueue→due→Versuch→Backoff→Grenze, es gibt keinen
 * Code-Pfad, der eine gescheiterte Sendung je wiederholte.
 */
class ChatSendQueueRulesTest {

    private fun item(id: Long, agent: String = "agent1", next: Long = 0L) =
        ChatSendQueueRules.Item(id, agent, "text $id", sentAtMs = 1000L + id,
            nextAttemptMs = next)

    @Test
    fun nurVoruebergehendeArtenNeuSenden() {
        assertTrue(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.RELAY_UNREACHABLE))
        assertTrue(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.WAIT_VISIBLE_SESSION))
        assertTrue(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.RELAY_REJECT_5XX))
        assertTrue(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.NETWORK))
        // Endgültige Ablehnungen: kein Hammer gegen ein echtes Nein.
        assertFalse(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.RELAY_REJECT_FINAL))
        assertFalse(ChatSendQueueRules.retriable(ChatSendQueueRules.SendFailureKind.NO_CONFIG))
    }

    @Test
    fun fifoMitCapUndEhrlicherVerlustZaehlung() {
        var s = ChatSendQueueRules.empty()
        for (i in 1..ChatSendQueueRules.QUEUE_CAP) s = ChatSendQueueRules.enqueue(s, item(i.toLong()))
        assertEquals(ChatSendQueueRules.QUEUE_CAP, s.items.size)
        assertEquals(0, s.droppedTotal)
        // 17. Eintrag: der ÄLTESTE (id 1) fliegt — gezählt, nie still.
        s = ChatSendQueueRules.enqueue(s, item((ChatSendQueueRules.QUEUE_CAP + 1).toLong()))
        assertEquals(ChatSendQueueRules.QUEUE_CAP, s.items.size)
        assertEquals(1, s.droppedTotal)
        assertFalse(s.items.any { it.id == 1L })
        // Vorne steht jetzt der zweitälteste Eintrag, hinten der neue (Gegen-Leser-Fund).
        assertEquals(2L, s.items.first().id)
        assertEquals(ChatSendQueueRules.QUEUE_CAP + 1L, s.items.last().id)
    }

    @Test
    fun versuchGrenzeBackoffUndEhrlichesEnde() {
        var s = ChatSendQueueRules.empty()
        val now = 1_000_000L
        s = ChatSendQueueRules.enqueue(s, item(7L))
        // Versuch 2 scheitert → Backoff 30 s (Kurve 30→60→120, Deckel).
        s = ChatSendQueueRules.onAttempt(s, 7L, ok = false, nowMs = now)
        assertEquals(2, s.items.single().attempts)
        assertEquals(now + 30_000L, s.items.single().nextAttemptMs)
        assertEquals(ChatSendQueueRules.backoffMs(1), 30_000L)
        assertEquals(ChatSendQueueRules.backoffMs(9), 120_000L)
        // Noch nicht fällig → due leer.
        assertTrue(ChatSendQueueRules.due(s, now + 29_999L).isEmpty())
        assertEquals(1, ChatSendQueueRules.due(s, now + 30_000L).size)
        // Versuch 3 = MAX_ATTEMPTS erreicht → endgültig raus, GEZÄHLT.
        s = ChatSendQueueRules.onAttempt(s, 7L, ok = false, nowMs = now + 30_000L)
        assertTrue(s.items.isEmpty())
        assertEquals(1, s.droppedTotal)
        assertEquals(3, ChatSendQueueRules.MAX_ATTEMPTS)
    }

    @Test
    fun erfolgNimmtHerausUndZaehlt() {
        var s = ChatSendQueueRules.enqueue(
            ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(1L)), item(2L))
        s = ChatSendQueueRules.onAttempt(s, 2L, ok = true, nowMs = 0L)
        assertEquals(listOf(1L), s.items.map { it.id })
        assertEquals(1, s.deliveredTotal)
        assertEquals(0, s.droppedTotal)
    }

    @Test
    fun endgueltigerVerwurfOhneVersuchVerbrauch() {
        var s = ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(5L))
        s = ChatSendQueueRules.onGiveUp(s, 5L)
        assertTrue(s.items.isEmpty())
        assertEquals(1, s.droppedTotal)
        // Idempotent: fremde/doppelte id ändert nichts (kein Zähl-Desaster).
        s = ChatSendQueueRules.onGiveUp(s, 5L)
        s = ChatSendQueueRules.onAttempt(s, 99L, ok = false, nowMs = 0L)
        assertTrue(s.items.isEmpty())
        assertEquals(1, s.droppedTotal)
    }
}
