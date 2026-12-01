package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.WearPairingRules

/**
 * W30 M2-L (Design-SSOT w30-m2-watch-pairing-design.md §3/§5/§6): die Guide-
 * Regeln des Uhr-Pairings auf der HANDY-Seite — reine JVM-Faser (KEINE
 * Android-/Compose-Berührung, JUnit-Verband wie WearPairingRulesTest).
 *
 * Die Handy-Engine (WearSyncEngine) speist die Transitions aus den zwei
 * zustellbaren W2P-Frames (w2p_pair_event, w2p_key_present); der
 * Freigabe-Stand („Freigabe unter Geräte“) lebt SEPARAT im bestehenden
 * RelayClient.pairingFrame (KEIN zweites Tor-Handling, Design §3) — hier
 * also bewusst OHNE Approve/Deny-Welt.
 *
 * [D8]: watchDeviceId lebt NUR in diesem Zustand (RAM) — kein Prefs-Persist;
 * die Fingerprint-Anzeige ist reine Ableitung aus ikPubHex (fingerprintOfPub),
 * die Engine übergibt sie vorgeformt (fingerprintDisplay-Form).
 *
 * [L5]-Phone-Seite: wiederkehrende Frames derselben Welle werden IDEMPOTENT
 * verworfen (kein State-Spam): w2p_key_present maximal EINE Annahme je Guide,
 * je PairEvent-Step maximal EINE Fortschritts-Schreibung.
 */
object WearPairingGuideRules {

    /** Guide-Stationen (§5-Schritte abgebildet — UI-Zeilen-Verband). */
    enum class Stage {
        /** Kein Guide-Fenster offen. */
        IDLE,
        /** Uhr hat die Konfig angenommen (cfg_received). */
        CFG_DELIVERED,
        /** Uhr hat Keys erzeugt (keys_generated) — Pubs unterwegs. */
        KEYS_CREATED,
        /** Uhr verbindet am Tor (connect_try-Welle; Freigabe am Handy). */
        CONNECTING,
        /** Uhr enrolled (eigener Slot). */
        ENROLLED,
        /** E2E je Agent steht (session_active) — Eigenständig aktiv. */
        ACTIVE,
        /** Fehl-Kurzel (cfg_invalid/connect_denied-Detail) — ehrliche Zeile. */
        ABORTED,
    }

    /**
     * Guide-Verband: alles RAM [D8], kein Geheimnis (Fingerprint = Ableitung,
     * deviceId = Uhr-Vorgabe — beide ohne Sensormaterial).
     */
    data class GuideState(
        val stage: Stage,
        /** Uhr-eigene Kennung (RAM-only, D8). */
        val watchDeviceId: String?,
        /** fingerprintDisplay-Form (8 Gruppen à 8 Hex) der Uhr-IK. */
        val watchFingerprintDisplay: String?,
        /** Ehrliche Fehl-Kurzel (cfg_invalid-Reason oder connect_denied-Detail). */
        val detail: String?,
        /** Bereits angenommene Steps (Idempotenz je Guide, [L5]). */
        val stepsSeen: Set<String>,
    )

    fun initial(): GuideState =
        GuideState(Stage.IDLE, null, null, null, emptySet())

    /** true = Guide-Fenster lebt (Empfangs-Zustellung nur dann; [L5] „außerhalb … keinen Frame“). */
    fun isGuideActive(state: GuideState): Boolean =
        state.stage != Stage.IDLE && state.stage != Stage.ABORTED && state.stage != Stage.ACTIVE

    /**
     * w2p_key_present annehmen: NUR der ERSTE je Guide bildet ab (KeyPresent
     * max 1 je Welle, [L5]); wiederholte/sätere Frames → null = unverändert.
     * [fingerprintDisplay] ist der vorgeformte fingerprintOfPub-Ableitungs-
     * Wert der Engine (fingerprintDisplay-Form).
     */
    fun applyKeyPresent(
        state: GuideState,
        deviceId: String,
        fingerprintDisplay: String?,
    ): GuideState? {
        if (deviceId.isBlank()) return null
        if (state.watchDeviceId != null) return null // bereits angenommen
        return state.copy(
            stage = Stage.KEYS_CREATED,
            watchDeviceId = deviceId,
            watchFingerprintDisplay = fingerprintDisplay?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * w2p_pair_event anwenden: unbekannter Step/illegaler Detail-Wert wird
     * verworfen (Vertragsform); jeder Step schreibt max. EINMAL (Idempotenz,
     * [L5]); cfg_invalid/connect_denied führen ehrlich in ABORTED (mit
     * Kurzel — Ablehnungs-Zeilen Design §8).
     */
    fun applyPairEvent(
        state: GuideState,
        step: String,
        ok: Boolean,
        detail: String?,
    ): GuideState? {
        if (!WearPairingRules.isValidStep(step)) return null
        // Step-gebundene Detail-Form: connect_denied → X-Bridge-Error-Familie,
        // cfg_invalid → REASON-Formen; sonst Verwerfen (kein Code-Material).
        if (!WearPairingRules.isValidDetailForStep(step, detail)) return null
        if (step in state.stepsSeen) return null // Wiederhol-Spam-Verband [L5]
        val next = when {
            ok -> when (step) {
                WearPairingRules.STEP_CFG_RECEIVED -> state.copy(
                    stage = Stage.CFG_DELIVERED,
                    detail = null,
                )
                WearPairingRules.STEP_KEYS_GENERATED -> state.copy(
                    stage = Stage.KEYS_CREATED,
                    detail = null,
                )
                WearPairingRules.STEP_CONNECT_TRY -> state.copy(
                    stage = Stage.CONNECTING,
                    detail = null,
                )
                WearPairingRules.STEP_ENROLLED -> state.copy(
                    stage = Stage.ENROLLED,
                    detail = null,
                )
                WearPairingRules.STEP_SESSION_ACTIVE -> state.copy(
                    stage = Stage.ACTIVE,
                    detail = null,
                )
                else -> null // cfg_received/keys etc. mit ok=true sind oben gefangen — defensive Null
            }
            else -> when (step) {
                WearPairingRules.STEP_CFG_INVALID -> state.copy(
                    stage = Stage.ABORTED,
                    // Fehl-Reason KEIN allowlisted Kurzel-Wert — Reason-Form aus
                    // WearPairingRules (REASON_*-Form), nie Frame-Inhalt.
                    detail = detail?.takeIf { it.isNotBlank() } ?: "invalid",
                )
                WearPairingRules.STEP_CONNECT_DENIED -> state.copy(
                    stage = Stage.ABORTED,
                    // X-Bridge-Error-Kurzel (Allowlist-geprüft) = die ehrliche
                    // Ablehnungs-Zeile (password-required/device-cap/code-in-use).
                    detail = detail?.takeIf { it.isNotBlank() } ?: "denied",
                )
                else -> null // Fehlfälle anderer Schritte sind keine Vertragsform
            }
        } ?: return null
        return next.copy(stepsSeen = state.stepsSeen + step)
    }
}
