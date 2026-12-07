package com.hermesandroid.bridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        // Versuch 2 scheitert → weiter in der Reihe, Backoff 30 s (Kurve 30→60→120, Deckel).
        s = ChatSendQueueRules.onAttempt(s, 7L, ok = false, nowMs = now)
        assertEquals(2, s.items.single().attempts)
        assertEquals(now + 30_000L, s.items.single().nextAttemptMs)
        assertEquals(ChatSendQueueRules.backoffMs(1), 30_000L)
        assertEquals(ChatSendQueueRules.backoffMs(9), 120_000L)
        // Noch nicht fällig → due leer.
        assertTrue(ChatSendQueueRules.due(s, now + 29_999L).isEmpty())
        assertEquals(1, ChatSendQueueRules.due(s, now + 30_000L).size)
        // Versuch 3 scheitert → IMMER NOCH in der Reihe (dritter Versuch kommt),
        // Backoff 60 s; verworfen wird erst NACH dem dritten Fehlschlag.
        s = ChatSendQueueRules.onAttempt(s, 7L, ok = false, nowMs = now + 30_000L)
        assertEquals(3, s.items.single().attempts)
        assertEquals(now + 30_000L + 60_000L, s.items.single().nextAttemptMs)
        assertEquals(ChatSendQueueRules.backoffMs(2), 60_000L)
        assertTrue(ChatSendQueueRules.due(s, now + 89_999L).isEmpty())
        // Versuch 4 gibt es nicht: der dritte Fehlschlag ist die Grenze →
        // endgültig raus, GEZÄHLT.
        s = ChatSendQueueRules.onAttempt(s, 7L, ok = false, nowMs = now + 90_000L)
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

    // ── W33-S5 (S3): Heilung des 'Fehlgeschlagen'-Eintrags nach bestätigter
    // Neu-Zustellung. Ohne die Regel (b4f4179) blieb der Chip rot, obwohl die
    // Neu-Sendung längst draht war — es gab keinen Pfad, der Quittung ↔ Bubble
    // zusammenführt; die Tests fordern genau diese Zuordnung.

    /** Minuten-Anfang (Sekunde 0, ms 0) — TZ-unabhängig driftfest. */
    private val minuteStart = 1_764_999_960_000L

    @Test
    fun heilungPasstNurZurGleichenNachricht() {
        val healed = ChatSendQueueRules.HealedSend(
            "agent1", "Hallo Welt", sentAtMs = minuteStart, msgId = "msg-9",
        )
        val bubbleTime = ChatSendQueueRules.minuteKey(minuteStart)
        // Agent + Draht-Text + SELBE Minuten-Anzeige → heilt.
        assertTrue(ChatSendQueueRules.heals("agent1", "Hallo Welt", bubbleTime, healed))
        // Sekunden-Drift innerhalb derselben Anzeige-Minute → heilt (die Bubble
        // trägt nur „HH:mm“; persist=false schafft keine Doppel-Zeile).
        assertTrue(
            ChatSendQueueRules.heals(
                "agent1", "Hallo Welt", ChatSendQueueRules.minuteKey(minuteStart + 59_999L),
                healed.copy(sentAtMs = minuteStart + 42_000L),
            ),
        )
        // Nächste Minute → NICHT heilen (andere Bubble-Zeit).
        assertFalse(
            ChatSendQueueRules.heals(
                "agent1", "Hallo Welt", ChatSendQueueRules.minuteKey(minuteStart),
                healed.copy(sentAtMs = minuteStart + 60_000L),
            ),
        )
        // Fremder Agent / fremder Text → nie heilen.
        assertFalse(ChatSendQueueRules.heals("agent2", "Hallo Welt", bubbleTime, healed))
        assertFalse(ChatSendQueueRules.heals("agent1", "Anders", bubbleTime, healed))
        // Leerer Agent (Demo-Eintrag ohne Relay-Ziel) → nie heilen.
        assertFalse(ChatSendQueueRules.heals("", "Hallo Welt", bubbleTime, healed))
        // ohne msg_id heilt ebenfalls (Chip = Gesendet, keine Live-Bindung möglich).
        assertTrue(
            ChatSendQueueRules.heals(
                "agent1", "Hallo Welt", bubbleTime, healed.copy(msgId = null),
            ),
        )
    }

    @Test
    fun minuteKeyIstMinutengenauMitGermanyFormat() {
        // Selbe Minute: Sekunden-Drift ändert den Anzeige-Schlüssel NICHT.
        assertEquals(
            ChatSendQueueRules.minuteKey(minuteStart),
            ChatSendQueueRules.minuteKey(minuteStart + 59_999L),
        )
        // Nächste Minute → neuer Schlüssel.
        assertFalse(
            ChatSendQueueRules.minuteKey(minuteStart) ==
                ChatSendQueueRules.minuteKey(minuteStart + 60_000L),
        )
        // Format „HH:mm“ (5 Zeichen, Trenner Mitte — Parität ChatScreen.
        // formatTimestamp und dem Persist-Formatter HH:mm/Germany).
        val key = ChatSendQueueRules.minuteKey(minuteStart)
        assertEquals(5, key.length)
        assertEquals(':', key[2])
    }

    @Test
    fun eineQuittungHeiltGenauEinenGleichenEintrag() {
        // Zwei identische eigene Nachrichten (gleicher Agent, gleicher Text,
        // gleiche Minute, beide fehlgeschlagen, verschiedene lokale IDs).
        val time = ChatSendQueueRules.minuteKey(minuteStart)
        val bubbles = listOf(
            ChatSendQueueRules.FailedBubble(11L, "agent1", "Hallo Welt", time),
            ChatSendQueueRules.FailedBubble(12L, "agent1", "Hallo Welt", time),
        )
        val healed = ChatSendQueueRules.HealedSend(
            "agent1", "Hallo Welt", sentAtMs = minuteStart, msgId = "msg-9",
        )
        // EINE Quittung heilt genau EINEN Eintrag: den ersten in Nachrichten-
        // reihenfolge — nie beide (Parität recoverFailedSend, seq == sentAtMs,
        // hebt auf der Platte genau EINEN Treffer). Ohne die Regel
        // (healExactlyOne) wurden BEIDE geheilt — der alte ChatScreen-Pfad
        // filterte mit heals() und nahm ALLE Treffer.
        assertEquals(11L, ChatSendQueueRules.healExactlyOne(bubbles, healed))
        // Zwei Quittungen heilen zwei Einträge: die nächste Quittung trifft
        // den nächsten ÜBRIGEN passenden Eintrag — der Zustandsvorschub ist
        // aufruferseitig (healId aus failedLocalIds entfernt, ChatScreen):
        // die Funktion selbst ist zustandslos rein, die unveränderte Liste
        // liefert 11 korrekt erneut (erster Treffer).
        assertEquals(12L, ChatSendQueueRules.healExactlyOne(bubbles.drop(1), healed))
        // Einziger Treffer bleibt trotzdem genau einer.
        assertEquals(
            11L,
            ChatSendQueueRules.healExactlyOne(bubbles.subList(0, 1), healed),
        )
        // Kein passender Eintrag (Agent/Text/Minute fremd oder leer) → null.
        assertNull(ChatSendQueueRules.healExactlyOne(bubbles, healed.copy(agentId = "agent2")))
        assertNull(ChatSendQueueRules.healExactlyOne(emptyList(), healed))
        // Reihenfolge wird EINGEHALTEN: späterer passender Eintrag in umge-
        // kehrter Liste wird genau dann geheilt, wenn er der erste Treffer ist.
        assertEquals(12L, ChatSendQueueRules.healExactlyOne(bubbles.reversed(), healed))
    }

    // ── W33-L26 (B, Gegen-Leser): Anspruch, Wecker, Spur-Deckel ──────────────
    // Ohne Fix rot: claimDue/nextWakeMs/appendHealed existieren ohne die
    // Korrektur gar nicht — die Tests fordern genau diese Regeln.

    @Test
    fun anspruchVerhindertDoppelversuch() {
        val now = 1_000_000L
        var s = ChatSendQueueRules.enqueue(
            ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(1L)), item(2L))
        // Anspruch (onOpen-Flush): beide fälligen Einträge ATOMAR beansprucht.
        val (claimed, after) = ChatSendQueueRules.claimDue(s, now)
        assertEquals(listOf(1L, 2L), claimed.map { it.id })
        assertTrue(after.items.all { it.nextAttemptMs == now + ChatSendQueueRules.CLAIM_HELD_MS })
        s = after
        // Zweiter Anspruch (hello_ack-Flush, NEBENLÄUFIG, gleiche Zeit):
        // nichts mehr fällig — ein Doppel-Versand ist nicht mehr ausdrückbar.
        val (second, s2) = ChatSendQueueRules.claimDue(s, now)
        assertTrue(second.isEmpty())
        assertEquals(2, s2.items.size)
        assertTrue(ChatSendQueueRules.due(s2, now).isEmpty())
        // onAttempt beendet den Anspruch: Erfolg → raus, GEZÄHLT.
        val ok = ChatSendQueueRules.onAttempt(s2, 2L, ok = true, nowMs = now)
        assertEquals(listOf(1L), ok.items.map { it.id })
        assertEquals(1, ok.deliveredTotal)
        // Fehlversuch → Anspruch durch NEUE Wartezeit beendet (Backoff 30 s).
        val fail = ChatSendQueueRules.onAttempt(ok, 1L, ok = false, nowMs = now)
        assertEquals(now + 30_000L, fail.items.single().nextAttemptMs)
        assertTrue(ChatSendQueueRules.due(fail, now + 29_999L).isEmpty())
        // Fail-soft: der Anspruch schwindet nach CLAIM_HELD_MS — ein
        // verlorener Versuch (keine Quittung) wird wieder fällig.
        val single = ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(9L))
        val (firstClaim, held) = ChatSendQueueRules.claimDue(single, now)
        assertEquals(listOf(9L), firstClaim.map { it.id })
        assertTrue(ChatSendQueueRules.due(held, now + ChatSendQueueRules.CLAIM_HELD_MS - 1L).isEmpty())
        val (again, _) = ChatSendQueueRules.claimDue(held, now + ChatSendQueueRules.CLAIM_HELD_MS)
        assertEquals(listOf(9L), again.map { it.id })
    }

    @Test
    fun weckerNachFehlversuchEinerNeuSendung() {
        val now = 1_000_000L
        var s = ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(4L))
        // Alles sofort fällig → KEIN Wecker (Abholen am Connect deckt ab).
        assertNull(ChatSendQueueRules.nextWakeMs(s, now))
        // Nach dem ersten Fehlversuch schlägt kein Connect mehr vor —
        // der nächste fällige ZEITPUNKT ist der Backoff (30 s).
        s = ChatSendQueueRules.onAttempt(s, 4L, ok = false, nowMs = now)
        assertEquals(now + 30_000L, ChatSendQueueRules.nextWakeMs(s, now))
        assertTrue(ChatSendQueueRules.nextWakeMs(s, now + 29_999L)!! > now + 29_999L)
        assertEquals(now + 30_000L, ChatSendQueueRules.nextWakeMs(s, now + 29_999L))
        // Nach dem zweiten Fehlversuch: 60 s-Backoff (Kurve 30→60).
        s = ChatSendQueueRules.onAttempt(s, 4L, ok = false, nowMs = now + 30_000L)
        assertEquals(now + 90_000L, ChatSendQueueRules.nextWakeMs(s, now + 30_000L))
        // Mehrere Wartende: der FRÜHESTE fällige Zeitpunkt gewinnt (ein
        // Wecker deckt alle — das Abholen nimmt alles Fällige).
        val zwei = ChatSendQueueRules.enqueue(
            ChatSendQueueRules.enqueue(ChatSendQueueRules.empty(), item(10L, next = now + 60_000L)),
            item(11L, next = now + 30_000L))
        assertEquals(now + 30_000L, ChatSendQueueRules.nextWakeMs(zwei, now))
        // Leere Schlange → kein Wecker.
        assertNull(ChatSendQueueRules.nextWakeMs(ChatSendQueueRules.empty(), now))
    }

    @Test
    fun heilSpurBleibtBegrenzt() {
        var list = emptyList<ChatSendQueueRules.HealedSend>()
        for (i in 1..ChatSendQueueRules.HEALED_CAP + 5) {
            list = ChatSendQueueRules.appendHealed(
                list, ChatSendQueueRules.HealedSend("agent1", "t$i", sentAtMs = i.toLong()))
        }
        assertEquals(32, ChatSendQueueRules.HEALED_CAP)
        // Deckel: nur die LETZTEN 32 bleiben, ÄLTESTE fallen zuerst raus.
        assertEquals(ChatSendQueueRules.HEALED_CAP, list.size)
        assertEquals("t${ChatSendQueueRules.HEALED_CAP + 5}", list.last().text)
        assertFalse(list.any { it.text == "t1" })
        assertTrue(list.any { it.text == "t6" })
        // Reihenfolge bleibt: der älteste behaltene Eintrag steht zuerst.
        assertEquals("t6", list.first().text)
    }

    // ── W33-L27 (K1): Wecker-Merker nach dem Beenden des Aufgabenbereichs ────
    //
    // Ohne Korrektur rot: wakeNeeded existierte nicht (die Guard-Einzeiler-
    // Bedingung im RelayClient war unausdrückbar) und nach dem bewussten
    // Trennen blieb der Merker stehen — der Test-Verband fordert genau die
    // Trennen-Räumung herbei (Merker 0 danach).

    @Test
    fun weckerMerkerNullGestattetJedenNeuenWecker() {
        // Nach der Trennen-Räumung (Merker 0): jeder neue Wecker entsteht.
        assertTrue(ChatSendQueueRules.wakeNeeded(0L, 1_000_000L))
        assertTrue(ChatSendQueueRules.wakeNeeded(0L, 0L))
    }

    @Test
    fun toterMerkerBlockiertBisZurRaumungRegelBleibtAusschliesslich() {
        // AM CODE HERGELEITET: alt stehender Merker (nach Trennen in der
        // Vergangenheit, nie mehr feuern — Koroutine tot) VOR der Räumung:
        // alter Zeitpunkt < neuer Vorschlag → kein neuer Wecker = BLOCKADE
        // (daher muss RelayClient beim Beenden des Aufgabenbereichs auf 0
        // räumen — Verhalten, nicht Regel).
        assertFalse(ChatSendQueueRules.wakeNeeded(1_000L, 31_000L))
        // Identischer Zeitpunkt: längst geplant → kein zweiter Wecker.
        assertFalse(ChatSendQueueRules.wakeNeeded(31_000L, 31_000L))
        // FRÜHERER Merker als Vorschlag: neuer (früherer) Wecker ersetzt.
        assertTrue(ChatSendQueueRules.wakeNeeded(31_000L, 1_000L))
    }
}
