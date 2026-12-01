package com.hermesandroid.bridge.client

/**
 * W30 M2-L2 (Uhren-Relay-Bein, Design-SSOT docs/w30-m2-watch-pairing-design.md
 * §5 Schritt 5–10 + §6/§7/§9): REINE Regeln des kompakten Uhren-Relay-Clients —
 * JVM-pure (kein Android-Import, keine Netz-Klassen), deshalb von Tests des
 * Harness-Verbands vollständig abstimmbar. Der ORCHESTRIERENDE Teil lebt im
 * [WearRelayClient] (S2), das echte Netz im [WearRelayOkHttpWire]-Adapter
 * (OkHttp, PC-Gate) — beide hängen an denselben Regeln (eine Wahrheit).
 *
 * Verbandsanker (aus dem Design gelesen, nicht geraten):
 * - URL-Bau = Parität der Handy-Seite (RelayClient.buildHttpUrl/buildWsUrl,
 *   Beweis RelayClient.kt:2427/5698): Plaintext ohne Port → Default-Port,
 *   TLS ohne Port → KEIN Port-Anbau (v0.12.3-Fix-Verband).
 * - Bearer = B64-Decode des p2w_pair_cfg-Codes (Frame trägt Base64, Draht
 *   trägt ROH — Parität der Handy-Welt `Bearer ${PairingManager.getCode()}`;
 *   [L1]: KEIN Passwort-Header existiert am Uhren-Bein).
 * - Backoff = TcpClientTransport-69597a5-Muster (300 → 600 → 1200 → 2400 →
 *   Deckel 5 s; Runden-Loop, ESTABLISHED-Runde resettet).
 * - [L7]-Gate: Chat-/Backfill-Verkehr erst NACH verifyiertem hello_ack.
 * - Spool fail-soft (Aufgabe §„Eigen-Modus-Chat"): Cap + Verlust-Zähler,
 *   Ehrlichkeit statt Lügen-Bubble.
 * - [L4]: Log-Zeilen des Beins tragen NUR Kurzel/Längen (Typen hier, Werte nie).
 */

// ── URL-Bau (Parität Handy buildHttpUrl/buildWsUrl) ─────────────────────────

object WearRelayUrlRules {

    /** Default-Port des Plaintext-Kopplungsstands (Handy-Parität). */
    const val DEFAULT_PLAINTEXT_PORT = 8766

    /** Links je Relay-URL: WS-Basis (Handshake) + HTTP-Basis (Routen). */
    data class RelayLinks(val wsUrl: String, val httpBase: String)

    /**
     * relayUrl aus p2w_pair_cfg → {wsUrl, httpBase}. null = unbrauchbare Form
     * (kein Scheme/Host) — fail-closed, kein Rate-Gewitter.
     */
    fun build(relayUrlIn: String): RelayLinks? {
        val trimmed = relayUrlIn.trim().trimEnd('/')
        if (trimmed.isBlank()) return null
        val useTls = trimmed.startsWith("https://") || trimmed.startsWith("wss://")
        val hasScheme = useTls || trimmed.startsWith("http://") || trimmed.startsWith("ws://")
        if (!hasScheme) return null
        var base = trimmed
            .removePrefix("http://").removePrefix("https://")
            .removePrefix("ws://").removePrefix("wss://")
        if (base.isBlank() || base.startsWith("/") || base.contains("/")) return null
        // Plaintext ohne Port: Default-Port anbauen (Handy-Parität); TLS NIE
        // Port-Anbau (v0.12.3: https-Reverse-Proxy auf 443 stirbt sonst).
        if (!useTls && !base.contains(":")) base = "$base:$DEFAULT_PLAINTEXT_PORT"
        val scheme = if (useTls) "wss" else "ws"
        val httpScheme = if (useTls) "https" else "http"
        return RelayLinks(wsUrl = "$scheme://$base/ws", httpBase = "$httpScheme://$base")
    }

    /** Route an den HTTP-Basis (fail-soft gegen Leerzeichen — nie wirft). */
    fun route(links: RelayLinks, path: String): String? =
        if (path.startsWith("/")) "${links.httpBase}$path" else null
}

// ── Bearer-Dekodierung (p2w_pair_cfg pairingCodeB64 → Draht-Bearer) ─────────

object WearRelayCodeRules {

    /**
     * Base64 (RFC 4648) am cfg-Code → ROH-Bearer. null = unlesbar (fail-closed;
     * die Engine meldet cfg_invalid code_not_base64 — hier nur der Stillstand).
     */
    fun bearerFrom(pairingCodeB64: String): String? = runCatching {
        String(java.util.Base64.getDecoder().decode(pairingCodeB64), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

// ── Plan (Feldverbund = WearPairingEngine.ConnectPlan, :wear-Seam) ──────────

/**
 * Connect-Plan des Uhren-Beins (§5 Schritt 5): exakt das Feldbild von
 * `WearPairingEngine.ConnectPlan` (deviceId/relayUrl/pairingCodeB64/Pubs).
 * KEIN privates Key-Material im Plan — die Identity kommt je Handshake über
 * den zugehörigen Identity-Provider (Heap-only, [L9]/§9).
 */
data class WearRelayPlan(
    val deviceId: String,
    val relayUrl: String,
    val pairingCodeB64: String,
    val idPubHex: String,
    val spkPubHex: String,
)

/** Identity der Uhr (privat + pub) — Heap-only, nie geloggt/über den Draht. */
data class WearRelayIdentity(
    val idPrivRaw: ByteArray,
    val idPubHex: String,
    val spkPrivRaw: ByteArray,
    val spkPubHex: String,
) {
    /** Content/Equals für Tests (ByteArray-Felder). */
    override fun equals(other: Any?): Boolean =
        other is WearRelayIdentity &&
            idPrivRaw.contentEquals(other.idPrivRaw) &&
            idPubHex == other.idPubHex &&
            spkPrivRaw.contentEquals(other.spkPrivRaw) &&
            spkPubHex == other.spkPubHex

    override fun hashCode(): Int = idPubHex.hashCode() * 31 + spkPubHex.hashCode()
}

// ── Backoff (TcpClientTransport-69597a5-Runden-Muster) ──────────────────────

object WearRelayBackoff {

    /** Basis-Pause der Reconnect-Welle (ms). */
    const val BASE_MS = 300L

    /** Deckel (~5 s, TcpClientTransport-Parität). */
    const val CAP_MS = 5_000L

    /**
     * 300 → 600 → 1200 → 2400 → ab attempt ≥ 4 dauerhaft Deckel (identische
     * Kurve wie TcpClientTransport.backoffMs — bewusste Spiegelung).
     */
    fun backoffMs(attempt: Int): Long {
        val a = attempt.coerceIn(0, 16)
        return if (a >= 4) CAP_MS else BASE_MS shl a
    }
}

// ── Spool fail-soft (Eigen-Modus-Chat, Cap + Verlust-Ehrlichkeit) ───────────

object WearRelaySpoolRules {

    /** Cap des Offline-Spools (Wartende (id, text)-Paare). */
    const val SPOOL_CAP = 8

    /** Spool-Feldstand: wartende Paare + kumulativ verworfene (Ehrlichkeit). */
    data class State(val pending: List<Pair<String, String>>, val droppedTotal: Int)

    /**
     * FIFO-Cap: der ÄLTESTE fliegt bei Überschuss zuerst raus (Spool-Verband
     * „fail-soft" — die Welle stirbt nie, der Verlust wird gezählt und über
     * [WearRelayHost.onSpoolChanged] ehrlich gemeldet, nie still).
     */
    fun append(
        pending: List<Pair<String, String>>,
        id: String,
        text: String,
        droppedTotal: Int,
    ): State {
        val fresh = pending + (id to text)
        return if (fresh.size <= SPOOL_CAP) {
            State(fresh, droppedTotal)
        } else {
            State(fresh.drop(fresh.size - SPOOL_CAP), droppedTotal + 1)
        }
    }
}

// ── Phase (ehrliche Zustands-Zeile, Design §7/§8 + D10) ─────────────────────

/**
 * Phasen des Uhren-Beins — mapping zur Status-Zeile passiert im :wear (Strings-
 * Welle), der Client bleibt ehrlich grob: OFFLINE (kein Draht), CONNECTING
 * (Welle läuft), LINKED (WS am eigenen Slot).
 */
enum class WearRelayPhase { OFFLINE, CONNECTING, LINKED }

// ── Send-Ergebnis ([L7]-Gate + Spool-Sichtbarkeit) ──────────────────────────

/** Outcome je sendChatText — id für die VM-Bubble, result für die Ehrlichkeit. */
data class WearRelaySendOutcome(val msgId: String, val result: WearRelaySendResult)

enum class WearRelaySendResult {

    /** Übergeben (im Flug zum Relay — POST-Ergebnis kommt via onOwnSent). */
    SENT,

    /** In den fail-soft-Spool (offline / ohne [L7]-Session). */
    QUEUED,

    /** Nicht angenommen (gestoppt / leerer Text) — Bubble zeigt `failed`. */
    REFUSED,
}
