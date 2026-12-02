package com.hermesandroid.bridge.client

/**
 * W17 (F1 + F2) — reine Regeln für den WS-Kopplungs-Handshake (JVM-testbar,
 * KEINE Android-/Compose-Imports).
 *
 * F1 (Ein-Gerät-pro-Kopplungscode): der Kopplungs-Handshake trägt eine stabile
 * Gerätekennung ([HEADER_DEVICE_ID]); das Relay registriert sie bei der ersten
 * Annahme und weist ABWEICHENDE Gerät-Handshakes ab, solange die erste Verbin-
 * dung lebt (HTTP 403 + Maschinen-Code, nach dem Upgrade als WS-Close-Code).
 * Das App-Gerät selbst verbindet damit IMMER wieder (desselben Geräts Reconnect
 * hat dieselbe Kennung — kein Aussperren bei Doze/WLAN-Reconnect).
 *
 * F2 (Optionales Kopplungs-Passwort): verlangt der Server Code UND Passwort,
 * antwortet der Handshake mit [HEADER_ERROR]/WS-Close-Code — die App zeigt
 * daraufhin ihr Passwort-Prompt und STOPPT die Auto-Retries (sonst ver-
 * brennen Versuche im IP-Rate-Chain-Schild des Relays: 5 Fehlversuche/300 s).
 */
object PairingHandshakePolicy {

    /** Maschinen-Header des Relays für abgewiesene Kopplungs-Handshakes. */
    const val HEADER_ERROR = "X-Bridge-Error"

    /** Header mit der stabilen Gerätekennung (F1, per App-Install konstant). */
    const val HEADER_DEVICE_ID = "X-Device-Id"

    /** Header mit dem Kopplungs-Passwort (F2, Transport ist TLS wie der Bearer). */
    const val HEADER_PASSWORD = "X-Pairing-Password"

    /** Maschinen-Codes der Kopplungs-Abweisung (Header-Kanal UND JSON-Body). */
    const val ERROR_CODE_IN_USE = "code-in-use"
    const val ERROR_DEVICE_CAP = "device-cap"
    const val ERROR_DEVICE_REVOKED = "device-revoked"
    const val ERROR_BAD_TOKEN = "bad-token"
    const val ERROR_PASSWORD_REQUIRED = "password-required"
    const val ERROR_PASSWORD_INVALID = "password-invalid"

    /**
     * WS-Close-Code für den RACE-SLOT (Post-Upgrade kann kein sauberer 403-JSON
     * mehr laufen; das Relay schließt denselben Sachverhalt als private-use
     * Close-Code, 4000-4999 ist wire-gültig).
     */
    const val CLOSE_CODE_IN_USE = 4403

    /**
     * W30-W12-Familie am Race-Slot (Quelle tools/android_relay.py
     * _device_gate_close_tone): revoked → 4404 'device-revoked' (H-1,
     * Live-Revoke), device-cap → 4405 'device-cap' (App-Dreiton-Welt statt
     * der code-in-use-Missattribution am 4403).
     */
    const val CLOSE_CODE_DEVICE_REVOKED = 4404
    const val CLOSE_CODE_DEVICE_CAP = 4405

    /** Passwortregeln des Servers (mirror /password_set-Validierung). */
    const val PASSWORD_MIN_LEN = 8
    const val PASSWORD_MAX_LEN = 256

    /** Nur bekannte Codes exakt durchlassen — Müll-Header wird NICHT zum Signal. */
    fun handshakeError(headerValue: String?): String? = when (headerValue) {
        ERROR_CODE_IN_USE -> ERROR_CODE_IN_USE
        ERROR_PASSWORD_REQUIRED -> ERROR_PASSWORD_REQUIRED
        ERROR_PASSWORD_INVALID -> ERROR_PASSWORD_INVALID
        ERROR_BAD_TOKEN -> ERROR_BAD_TOKEN
        ERROR_DEVICE_REVOKED -> ERROR_DEVICE_REVOKED
        ERROR_DEVICE_CAP -> ERROR_DEVICE_CAP
        else -> null
    }

    fun isCodeInUse(error: String?): Boolean = error == ERROR_CODE_IN_USE

    /** true für BEIDE Passwort-Antworten (fehlend/falsch) — App-Prompt-Träger. */
    fun isPasswordGate(error: String?): Boolean =
        error == ERROR_PASSWORD_REQUIRED || error == ERROR_PASSWORD_INVALID

    /**
     * W31-R5 (D2-F1-Rand): bad-token = der Kopplungs-Handshake kam am Relay
     * mit einem TOTEN Code an (403 + Maschinen-Code) — das ist ein ECHTER
     * Auth-Fehlversuch (Gegenstück zum hergebrachten 401/403-Pfad am Handy).
     */
    fun isBadToken(error: String?): Boolean = error == ERROR_BAD_TOKEN

    /**
     * W31-R5: Verwaltungs-Kick — das Server-Management hat das Gerät
     * entfernt (H-1, Live-Revoke). Kein Auth-Ausrutscher des Users.
     */
    fun isDeviceRevoked(error: String?): Boolean = error == ERROR_DEVICE_REVOKED

    /** W31-R5: Verwaltungs-Kick — Geräte-Limit (Race-Slot-Cap). */
    fun isDeviceCap(error: String?): Boolean = error == ERROR_DEVICE_CAP

    /**
     * Verwaltungs-Ablehnung (device-revoked / device-cap): NIE Auth-Streak
     * und Versuche STOPPEN — Neukopplung/Limit-Räumung ist die Handlung,
     * kein Warten. W17.1-Regeln bleiben: code-in-use + Passwort-Tor zählen
     * ebensowenig (code-in-use = Code war KORREKT; Passwort = Prompt-Pfad).
     */
    fun isManagementRejection(error: String?): Boolean =
        error == ERROR_DEVICE_REVOKED || error == ERROR_DEVICE_CAP

    /**
     * Nur echte Auth-Fehlversuche zählen: kein code-in-use, kein Passwort-Tor,
     * keine Verwaltungs-Ablehnung (W31-R5). bad-token ZÄHLT (echter Auth-Fail).
     */
    fun shouldBumpAuthStreak(error: String?): Boolean =
        error == null || (!isCodeInUse(error) && !isPasswordGate(error) && !isManagementRejection(error))

    /** Race-Slot-Antwort des Relays (WS-Close-Code) = code-in-use-Semantik. */
    fun closeCodeMeansCodeInUse(closeCode: Int): Boolean = closeCode == CLOSE_CODE_IN_USE

    /**
     * W30-W14 (Jäger-Delta D2-F2): Close-Code-Bündelung der W30-W12-Dreiton-
     * Welt — der gekickte/abgewiesene WS (Post-Upgrade) trägt seinen Ton als
     * Kurzel, sodass der Clients die Kurzel NICHT aus der Close-Reason parsen
     * müssen. 4403 = code-in-use (App-Vertrag), 4404 = device-revoked (H-1),
     * 4405 = device-cap (Race-Slot-Cap). unbekannt/Netz-Ecke = null — kein
     * Müll-Code wird zum Signal.
     */
    fun closeCodeTone(closeCode: Int): String? = when (closeCode) {
        CLOSE_CODE_IN_USE -> ERROR_CODE_IN_USE
        CLOSE_CODE_DEVICE_REVOKED -> ERROR_DEVICE_REVOKED
        CLOSE_CODE_DEVICE_CAP -> ERROR_DEVICE_CAP
        else -> null
    }

    /** true = Passwort darf NICHT mitgebracht/gesetzt werden (Server-Verband). */
    fun passwordAllowed(password: String?): Boolean =
        password != null && password.length in PASSWORD_MIN_LEN..PASSWORD_MAX_LEN
}
