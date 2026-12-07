package com.hermesandroid.bridge.client

/**
 * W33-SE6 (S3) — Send-Warteschlange mit begrenztem Neu-Senden: rein, JVM-
 * testbar (RelayClient führt nur aus; kein Android-Bezug). Vorbild:
 * WearRelaySpoolRules (fail-soft FIFO + Cap + ehrliche Verlust-Zählung) und
 * die WearRelayBackoff-Kurve.
 *
 * Bisher wurde eine nicht zustellbare Nachricht in sendChat nur als
 * „✕ Fehlgeschlagen“ markiert — keine Warteschlange, kein automatisches
 * Neu-Senden. Jetzt: vorübergehende Sende-Arten (keine Verbindung, Warte-
 * Pflicht auf die E2E-Session, 5xx-Ablehnung, Netz-Ausnahme) landen in der
 * FIFO-Warteschlange und werden beim nächsten Connect bzw. hello_ack neu
 * gesendet — BEGRENZT: je Nachricht max. [MAX_ATTEMPTS] Versuche, danach
 * endgültig raus (ehrlich gezählt, nie still). Endgültige Ablehnungen
 * (4xx, fehlende Konfiguration) kommen NIE in die Warteschlange.
 */
object ChatSendQueueRules {

    /** Cap der wartenden Nachrichten (fail-soft, Parität WearRelaySpoolRules). */
    const val QUEUE_CAP = 16

    /** Begrenztes Neu-Senden: max. GESAMT-VERSUCHE je Nachricht (Danach ENDE). */
    const val MAX_ATTEMPTS = 3

    /** Basis-Pause zwischen zwei Versuchen (Drain läuft an Connect-Knoten). */
    const val RETRY_BASE_MS = 30_000L

    /** Deckel der Backoff-Kurve (30 s → 60 s → 120 s). */
    const val RETRY_CAP_MS = 120_000L

    // Drei Versuche je Nachricht: Ein neuer Queue-Eintrag startet mit
    // attempts = 1. Nach dem ersten Fehlschlag wird 30 s gewartet
    // (backoffMs(1)), nach dem zweiten 60 s (backoffMs(2)); verworfen wird
    // erst, wenn der nächste Versuch über MAX_ATTEMPTS hinausginge — die
    // Stufe 120 s bleibt Deckel der Kurve, als Wartezeit nie erreicht.

    /** Sende-Arten je Fehlerpfad — die Einordnung passiert am Aufrufort. */
    enum class SendFailureKind {
        RELAY_UNREACHABLE,        // kein scope / WS nicht verbunden
        WAIT_VISIBLE_SESSION,     // fail-closed: noch keine E2E-Session (SE1)
        RELAY_REJECT_5XX,         // Relay antwortet 5xx (vorübergehend)
        NETWORK,                  // Netz-/URL-Ausnahme beim Senden
        RELAY_REJECT_FINAL,       // Relay antwortet 4xx (endgültig)
        NO_CONFIG,                // kein Relay-Server konfiguriert (endgültig)
    }

    /**
     * Nur VORÜBERGEHENDE Arten dürfen neu gesendet werden — endgültige
     * Ablehnungen bleiben beim ehrlichen Chip (kein Endlos-Hammer).
     */
    fun retriable(kind: SendFailureKind): Boolean = when (kind) {
        SendFailureKind.RELAY_UNREACHABLE,
        SendFailureKind.WAIT_VISIBLE_SESSION,
        SendFailureKind.RELAY_REJECT_5XX,
        SendFailureKind.NETWORK,
        -> true
        SendFailureKind.RELAY_REJECT_FINAL,
        SendFailureKind.NO_CONFIG,
        -> false
    }

    /** Wartende Sendung (id = RelayClient-Spender, monoton). */
    data class Item(
        val id: Long,
        val agentId: String,
        val text: String,
        val sentAtMs: Long,
        val model: String? = null,
        val effort: String? = null,
        val attempts: Int = 1,
        val nextAttemptMs: Long = 0L,   // 0 = sofort fällig (Drain am Connect)
    )

    /**
     * Warteschlangen-Stand: FIFO + kumulative Ehrlichkeits-Zählung (gelungen /
     * endgültig verworfen — niemals still).
     */
    data class State(
        val items: List<Item> = emptyList(),
        val deliveredTotal: Int = 0,
        val droppedTotal: Int = 0,
    )

    fun empty(): State = State()

    /** FIFO-Cap: der ÄLTESTE fliegt bei Überschuss zuerst raus (gezählt). */
    fun enqueue(state: State, item: Item): State {
        val fresh = state.items + item
        return if (fresh.size <= QUEUE_CAP) {
            State(fresh, state.deliveredTotal, state.droppedTotal)
        } else {
            State(fresh.drop(fresh.size - QUEUE_CAP), state.deliveredTotal,
                state.droppedTotal + 1)
        }
    }

    /** Fällige Einträge (fällig = nächster Versuch-Zeitpunkt <= nowMs). */
    fun due(state: State, nowMs: Long): List<Item> =
        state.items.filter { it.nextAttemptMs <= nowMs }

    /**
     * W33-L26 (B, Gegen-Leser) — Anspruch (claim): fällige Einträge werden
     * VOR dem Versand ATOMAR beansprucht (der Aufrufer hält sein Gate, z. B.
     * RelayClient.chatSendQueueGate). Bis der Versuch endet ([onAttempt]:
     * Erfolg = raus, Fehlversuch = neue Wartezeit), liefert [due] den ein-
     * gesperrten Eintrag NICHT erneut — onOpen und hello_ack können dieselbe
     * Nachricht nicht mehr doppelt senden. Fail-soft: der Anspruch schwindet
     * nach CLAIM_HELD_MS — ein VERLORENER Versuch (Abbruch des Sende-Korou-
     * tine bei Verbindungsverlust, ausbleibende Quittung) wird wieder fällig,
     * statt die Sendung für immer einzusperren. Rückgabe: die zu sendenden
     * Einträge (Reihenfolge FIFO) + der neue Stand.
     */
    const val CLAIM_HELD_MS = 120_000L

    fun claimDue(state: State, nowMs: Long): Pair<List<Item>, State> {
        val ready = state.items.filter { it.nextAttemptMs <= nowMs }
        if (ready.isEmpty()) return emptyList<Item>() to state
        val held = state.items.map {
            if (it.nextAttemptMs <= nowMs) it.copy(nextAttemptMs = nowMs + CLAIM_HELD_MS)
            else it
        }
        return ready to State(held, state.deliveredTotal, state.droppedTotal)
    }

    /**
     * W33-L26 (B, Gegen-Leser) — nächster fälliger ZEITPUNKT nach nowMs
     * (Wecker-Setzer) oder null, wenn nichts wartet (leer oder alles jetzt
     * fällig). Der Aufrufer plant genau diesen Zeitpunkt als verzögerten
     * Neu-Send-Aufruf; ohne ihn starb der 30 s/60 s-Backoff am fehlenden
     * Timer (Sendung hing bis zum nächsten Reconnect).
     */
    fun nextWakeMs(state: State, nowMs: Long): Long? =
        state.items.minOfOrNull { it.nextAttemptMs }?.takeIf { it > nowMs }

    /**
     * W33-L27 (K1) — Wecker-Merker-Regel: gestattet ein bereits stehender
     * Merker (chatSendQueueWakeMs) einen NEUEN Wecker? Nur 0 (kein Wecker)
     * oder ein SPÄTERER Merker-Zeitpunkt (ein früherer deckt ab, identischer
     * ist längst geplant) lassen nach-planen. Stirbt der Aufgabenbereich
     * (bewusstes Trennen), stirbt die Wecker-Koroutine UNBENANNT — der
     * stehen gebliebene (tote, in der Vergangenheit liegende) Merker block-
     * ierte sonst jeden neuen Wecker für immer; der Aufrufer setzt ihn beim
     * Beenden des Aufgabenbereichs auf 0 (Regeln: nur entscheiden, nie merken).
     */
    fun wakeNeeded(existingWakeMs: Long, candidateMs: Long): Boolean =
        existingWakeMs == 0L || existingWakeMs > candidateMs

    fun backoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 2)
        return (RETRY_BASE_MS shl shift).coerceAtMost(RETRY_CAP_MS)
    }

    /**
     * Versuch-Ergebnis: gelungen → raus (deliveredTotal++). Gescheitert →
     * attempts+1 mit Backoff weiter in der Reihe, so lange ein Fehlversuch
     * übrig ist; der dritte Fehlschlag übersteigt die GRENZE [MAX_ATTEMPTS]
     * → endgültig raus (droppedTotal++). Fremde id = unverändert
     * (idempotent, kein Zähl-Desaster bei Doppel-Lieferung).
     */
    fun onAttempt(state: State, id: Long, ok: Boolean, nowMs: Long): State {
        val item = state.items.firstOrNull { it.id == id } ?: return state
        val rest = state.items.filterNot { it.id == id }
        if (ok) return State(rest, state.deliveredTotal + 1, state.droppedTotal)
        val attempts = item.attempts + 1
        if (attempts > MAX_ATTEMPTS) {
            return State(rest, state.deliveredTotal, state.droppedTotal + 1)
        }
        // Backoff nach dem gerade verbrauchten Versuch: nur, wenn der Eintrag
        // weiterlebt (Fehlversuche übrig), eine Wartezeit — bei attempts = 1
        // → +30 s, bei attempts = 2 → +60 s. Übersteigt der neue Wert die
        // GRENZE, geht es oben in den Verwurf-Zweig ohne weitere Wartezeit.
        val again = item.copy(
            attempts = attempts,
            nextAttemptMs = nowMs + backoffMs(item.attempts),
        )
        return State(rest + again, state.deliveredTotal, state.droppedTotal)
    }

    /**
     * Endgültiger Verwurf ohne Verbrauch eines Versuchs (z. B. lehnt das
     * Relay im Nachversand endgültig mit 4xx ab) — raus und gezählt.
     */
    fun onGiveUp(state: State, id: Long): State {
        val item = state.items.firstOrNull { it.id == id } ?: return state
        val rest = state.items.filterNot { it.id == id }
        return State(rest, state.deliveredTotal, state.droppedTotal + 1)
    }

    // ── W33-S5 (S3): Chip-Heilung nach bestätigter Neu-Zustellung ────────────
    //
    // b4f4179 ließ die gescheiterte Bubble stehen: die ERSTE Zustellung
    // markierte '✕ Fehlgeschlagen' (Chip + Platte-Zeile), der spätere Erfolg
    // der Neu-Sendung buchte nur die Warteschlange — der Chip blieb rot, ob-
    // schon die Nachricht längst draht war. Diese Regeln beschreiben die
    // Heilung rein (RelayClient sendet die Quittung, ChatScreen wendet an).

    /** Quittung einer bestätigt zugestellten Neu-Sendung (RelayClient → UI). */
    data class HealedSend(
        val agentId: String,
        val text: String,
        val sentAtMs: Long,
        val msgId: String? = null,
    )

    /**
     * Minuten-Schlüssel „HH:mm“ (Germany-Locale, Parität zur Bubble-Zeit:
     * ChatScreen.formatTimestamp und der Persist-Formatter des Verlaufs).
     */
    fun minuteKey(sentAtMs: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.GERMANY)
            .format(java.util.Date(sentAtMs))

    /**
     * Heilungs-Regel: passt die Quittung der Neu-Sendung zur gescheiterten
     * Bubble? Identität = Agent + Draht-Text + SELBE Anzeige-Minute (die
     * Bubble trägt nur „HH:mm“; der Neu-Versand läuft persist=false —
     * keine Doppel-Zeile, der erste Eintrag bleibt der einzige). Leerer
     * Agent (Demo-Eintrag ohne Relay-Ziel) heilt nie.
     */
    fun heals(
        failedAgentId: String,
        failedText: String,
        failedTime: String,
        healed: HealedSend,
    ): Boolean =
        failedAgentId.isNotBlank() &&
            failedAgentId == healed.agentId &&
            failedText == healed.text &&
            failedTime == minuteKey(healed.sentAtMs)

    /** Kandidat einer gescheiterten eigenen Bubble (Anzeige-Modell, rein). */
    data class FailedBubble(
        val localId: Long,
        val agentId: String,
        val wireText: String,
        val time: String,
    )

    /**
     * W33-S5 Korrektur (Gegen-Leser): EINE Quittung heilt GENAU EINEN Eintrag.
     * [heals] kennt nur Agent + Text + Minute — zwei identische eigene Nach-
     * richten (gleicher Text, gleiche Minute, beide fehlgeschlagen) passten
     * auf dieselbe Quittung und der ChatScreen heilte BEIDE, während der Rest
     * (recoverFailedSend, seq == sentAtMs) auf der Platte GENAU EINEN Treffer
     * hebt. Die Bubble trägt KEINE Millisekunden (nur „HH:mm“, primitiver
     * Saver) — daher exakte Zeit nicht zuordenbar: der ERSTE passende Ein-
     * trag in Nachrichtenreihenfolge (die Disk-Reihenfolge paritätisch,
     * älteste zuerst) ist der zu heilende; die nächste Quittung trifft den
     * nächsten. Liefert die lokale ID (null = nichts passt — nicht heilen).
     */
    fun healExactlyOne(
        candidatesInOrder: List<FailedBubble>,
        healed: HealedSend,
    ): Long? = candidatesInOrder
        .firstOrNull { c -> heals(c.agentId, c.wireText, c.time, healed) }
        ?.localId

    // ── W33-L26 (B, Gegen-Leser): Heilungs-Spur mit Deckel ──────────────────
    //
    // RelayClient sammelt die Quittungen in einer StateFlow-Liste; der
    // ChatScreen wandert bei JEDEM neuen Wert über die GESAMTE Liste. Ohne
    // Deckel wächst die Spur unbeschränkt (Speicher + Recompose-Wachstum).
    //
    /** Cap der Heilungs-Quittungs-Spur — die letzten N Einträge bleiben. */
    const val HEALED_CAP = 32

    /** Anhängen mit Spur-Deckel: die ÄLTESTEN Quittungen fallen zuerst raus. */
    fun appendHealed(list: List<HealedSend>, healed: HealedSend): List<HealedSend> =
        (list + healed).takeLast(HEALED_CAP)
}
