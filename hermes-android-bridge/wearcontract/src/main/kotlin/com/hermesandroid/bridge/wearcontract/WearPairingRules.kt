package com.hermesandroid.bridge.wearcontract

import java.util.Base64

/**
 * W30 M2-L (Design-SSOT docs/w30-m2-watch-pairing-design.md §4/§5/§6): reine
 * Pairing-Regeln der 4 additiven Frames — Form wie [PinVerifyRules] (kein
 * Crypto-Aufruf, keine Android-Berührung, JVM-testbar).
 *
 * [L1]: die Validierung kennt KEIN Passwort-Feld — p2w_pair_cfg trägt bewusst
 * kein W17.2-Kopplungs-Passwort (fail-closed: Enroll läuft NUR über known/
 * approval; ein gesetztes PW-Tor antwortet der passwortlosen Uhr die Kurzel
 * `password-required`, [DETAIL_PASSWORD_REQUIRED]).
 *
 * [L5]: [GuideWaveCaps] ist DER Rate-/Cap-Satz der Guide-Welle — je
 * W2PPairEvent-Schritt max. 1 Sendung, w2p_key_present max. 1 je Welle.
 * Außerhalb der Guide-Welle sendet die Uhr keinen dieser Frames (der
 * Engine-Verband hält die Caps nur im Welle-Fenster lebendig).
 */
object WearPairingRules {

    // ── cfg-Validierung (REASON-Kurzel-Form wie PinVerifyRules) ─────────────

    const val REASON_OK = "ok"
    const val REASON_RELAY_URL_BLANK = "relay_url_blank"
    const val REASON_CODE_NOT_BASE64 = "code_not_base64"
    const val REASON_AGENT_ID_BLANK = "agent_id_blank"
    const val REASON_ALIAS_BLANK = "alias_blank"

    data class PairingCheck(
        val ok: Boolean,
        val reason: String,
    )

    /**
     * p2w_pair_cfg-Formen (§4): relayUrl non-blank; pairingCodeB64 — wenn
     * vorhanden — dekodierbares Base64 (RFC 4648-Standardvariante wie die
     * PIN-Material-Norm); agentId non-blank; alias non-blank (D7: der Alias
     * wandert als Konfig, das Umbenennen kann der Handy später immer nach-
     * ziehen — aber ein BLANKER Alias ist keine Konfig, die die Uhr behalten
     * sollte). KEIN Passwort-Feld [L1] — es gibt nichts zu validieren.
     */
    fun validate(cfg: P2WPairConfig): PairingCheck {
        if (cfg.relayUrl.isBlank()) return PairingCheck(false, REASON_RELAY_URL_BLANK)
        if (cfg.pairingCodeB64 != null && !isBase64(cfg.pairingCodeB64)) {
            // null = Handy hält keines (legal); LEERER/Unlesbarer Code = kaputter
            // Transfer — rejected (nicht still hinnehmen).
            return PairingCheck(false, REASON_CODE_NOT_BASE64)
        }
        if (cfg.agentId.isBlank()) return PairingCheck(false, REASON_AGENT_ID_BLANK)
        if (cfg.alias.isBlank()) return PairingCheck(false, REASON_ALIAS_BLANK)
        return PairingCheck(true, REASON_OK)
    }

    /** Base64-Prüfung (PinVerifyRules-Form): decodierbar + nicht-leer. */
    fun isBase64(value: String?): Boolean = try {
        !value.isNullOrBlank() && Base64.getDecoder().decode(value).isNotEmpty()
    } catch (_: IllegalArgumentException) {
        false
    }

    /** Base64-Material-Kodierung (RFC 4648 Standard, Norm wie hashBase64). */
    fun base64Of(raw: ByteArray): String = Base64.getEncoder().encodeToString(raw)

    // ── Modus (§6) ───────────────────────────────────────────────────────────

    /** Nur die zwei Konstanten des Vertrags sind gültig — sonst verwerfen. */
    fun isValidMode(mode: String): Boolean =
        mode == P2WMode.MODE_MIRROR || mode == P2WMode.MODE_OWN

    // ── Guide-Schritte (§4 W2PPairEvent.step) ───────────────────────────────

    const val STEP_CFG_RECEIVED = "cfg_received"
    const val STEP_CFG_INVALID = "cfg_invalid"
    const val STEP_KEYS_GENERATED = "keys_generated"
    const val STEP_CONNECT_TRY = "connect_try"
    const val STEP_CONNECT_DENIED = "connect_denied"
    const val STEP_ENROLLED = "enrolled"
    const val STEP_SESSION_ACTIVE = "session_active"

    val ALL_STEPS: List<String> = listOf(
        STEP_CFG_RECEIVED,
        STEP_CFG_INVALID,
        STEP_KEYS_GENERATED,
        STEP_CONNECT_TRY,
        STEP_CONNECT_DENIED,
        STEP_ENROLLED,
        STEP_SESSION_ACTIVE,
    )

    /** Nur die 7 Vertrags-Schritte sind Zustellbar — sonst Verwerfen. */
    fun isValidStep(step: String): Boolean = step in ALL_STEPS

    // ── Detail-Kurzel-Familie (X-Bridge-Error, §4) ──────────────────────────

    const val DETAIL_CODE_IN_USE = "code-in-use"
    const val DETAIL_DEVICE_CAP = "device-cap"
    const val DETAIL_DEVICE_REVOKED = "device-revoked"
    const val DETAIL_BAD_TOKEN = "bad-token"
    const val DETAIL_PASSWORD_REQUIRED = "password-required"
    const val DETAIL_PASSWORD_INVALID = "password-invalid"

    /**
     * EXAKT die X-Bridge-Error-Familie des Relays (Quelle
     * tools/android_relay.py — 403-Header :4521-4627). W30-W14 (Jäger-Delta
     * D2-F1): die W12-Töne `device-revoked` (H-1-Tombstone-Tor) und
     * `bad-token` (tot Code / Code-Rotation [L2]) sind nachgetragen — OHNE
     * sie warf `isValidDetail` die ehrlichen Ablehnungs-Zeilen weg und der
     * Handy-Guide blieb in CONNECTING stehen.
     */
    val ALL_DETAILS: List<String> = listOf(
        DETAIL_CODE_IN_USE,
        DETAIL_DEVICE_CAP,
        DETAIL_DEVICE_REVOKED,
        DETAIL_BAD_TOKEN,
        DETAIL_PASSWORD_REQUIRED,
        DETAIL_PASSWORD_INVALID,
    )

    /** REASON-Formen als cfg_invalid-Detail (eigene Vertrags-Vocabulary). */
    val ALL_REASONS: List<String> = listOf(
        REASON_RELAY_URL_BLANK,
        REASON_CODE_NOT_BASE64,
        REASON_AGENT_ID_BLANK,
        REASON_ALIAS_BLANK,
    )

    /**
     * Allowlist der Fehl-Kurzel (§4: exakt die X-Bridge-Error-Familie):
     * null = kein Detail (ok-Fall); alles andere im Frame = Verwerfen —
     * damit kann NIE Schlüssel-/Code-Material als „detail“ reisen.
     */
    fun isValidDetail(detail: String?): Boolean =
        detail == null || detail in ALL_DETAILS

    /**
     * Step-gebundene Detail-Form (Verband): connect_denied → NUR die
     * X-Bridge-Error-Familie (Relay-Tor-Töne); cfg_invalid → NUR die
     * REASON-Formen der cfg-Validierung; alle anderen Schritte → null.
     * Damit trägt KEIN Frame-Feld Code-/Schlüssel-Material.
     */
    fun isValidDetailForStep(step: String, detail: String?): Boolean = when {
        detail == null -> true
        step == STEP_CONNECT_DENIED -> detail in ALL_DETAILS
        step == STEP_CFG_INVALID -> detail in ALL_REASONS
        else -> false
    }

    // ── [L5] Guide-Welle: eigener Rate-/Cap-Satz je Frame ────────────────────

    /**
     * Caps einer Guide-Welle (Parität J4F1 android_relay.py:2686 — NIE ein
     * geteiltes Budget, HIER bewusst auch nicht mit dem M1-Chat-Verband):
     * - je W2PPairEvent-STEP max. 1 Sendung je Welle (Wiederhol-Spam-Verbot,
     *   §5 Schritt 10 „KEIN Wiederhol-Spam“),
     * - W2PKeyPresent max. 1 je Welle,
     * - reset() eröffnet die NEUE Welle (Re-Provision [L2] = neue Welle).
     * Sendet die Engine außerhalb einer lebenden Welle (begin() nicht
     * gerufen), willigt maySend() NIEMALS ein — „außerhalb der Guide-Welle
     * sendet die Uhr keinen dieser Frames“.
     */
    class GuideWaveCaps {
        private var active = false
        private val sentSteps = HashSet<String>()
        private var keyPresentSent = false

        /**
         * W30-W14 (Jäger-Delta D1-F1): die Caps-Welt wird seit f8ac8c8 von
         * MEHREREN Fäden berührt — der Relay-Loop ruft endWave (nach
         * session_active) und die notify*-Töne, der gms-Bein-Faden mutiert
         * beginWave/may/mark via onPairConfig/onMode/beginConnectWave. Ohne
         * Verband: plain Boolean/HashSet (Sichtbarkeits-Falle + Concurrent-
         * HashSet-Verluste → [L5]-Cap-Bruch, doppelte Guide-Zeilen). ALLE
         * Zugriffe hängen jetzt an EINEM Monitor — beginWave/endWave vom
         * Relay-Faden sind dem Handy-Bein sofort sichtbar und umgekehrt.
         * Rest (bewusst unverändert): das may→mark-Zwei-Zug-Muster der Engine
         * bleibt je SCHRITT an EINEN Faden gebunden (je Step sendet genau ein
         * Faden) — der Monitor sichert Sichtbarkeit/Integrität, keine
         * Same-Step-Kollision im heutigen Aufruf-Verband.
         */

        /** Neue Welle: alle Zähler leeren (Re-Provision/Neustart des Guides). */
        @Synchronized
        fun beginWave() {
            active = true
            sentSteps.clear()
            keyPresentSent = false
        }

        /** Welle zu Ende — ausserhalb davon sendet die Uhr keinen Paar-Frame. */
        @Synchronized
        fun endWave() {
            active = false
            sentSteps.clear()
            keyPresentSent = false
        }

        val waveActive: Boolean @Synchronized get() = active

        /** true = dieser PairEvent-Step darf JETZT gesendet werden (1 je Welle). */
        @Synchronized
        fun maySendStep(step: String): Boolean =
            active && isValidStep(step) && step !in sentSteps

        /** Nach der Sendung buchen (macht den Cap wirksam). */
        @Synchronized
        fun markStepSent(step: String) {
            sentSteps.add(step)
        }

        /** true = W2PKeyPresent darf JETZT gesendet werden (max 1 je Welle). */
        @Synchronized
        fun maySendKeyPresent(): Boolean = active && !keyPresentSent

        /** Nach der KeyPresent-Sendung buchen. */
        @Synchronized
        fun markKeyPresentSent() {
            keyPresentSent = true
        }
    }
}
