package com.hermesandroid.bridge.wearcontract

import java.util.Base64

/**
 * Reine PIN-Material-Prüfung (Design-SSOT §2, P2WPinConfig): die Uhr
 * verifiziert PIN-Eingaben LOAKAL (PBKDF2, gleiche Parametrierung wie der
 * Handy-AppLock) — HIER liegt NUR die Parameter-Validierung: hashBase64/
 * saltBase64 müssen dekodierbares Base64 sein, iterations muss positiv sein.
 * KEIN Crypto-Aufruf und kein Klartext-PIN-Berührungspunkt (Frames tragen
 * NIE die PIN, nur das Verifikationsmaterial).
 */
object PinVerifyRules {

    const val REASON_OK = "ok"
    const val REASON_MISSING_MATERIAL = "missing_material"
    const val REASON_HASH_NOT_BASE64 = "hash_not_base64"
    const val REASON_SALT_NOT_BASE64 = "salt_not_base64"
    const val REASON_ITERATIONS_NOT_POSITIVE = "iterations_not_positive"

    /**
     * Ergebnis je Prüfung: ok = Parameter verifizierbar; sonst [reason] mit
     * einem stabilen Code (REASON_*-Konstanten — Maschinen-Codes, keine
     * UI-Strings).
     */
    data class PinParamCheck(
        val ok: Boolean,
        val reason: String,
    )

    fun validate(config: P2WPinConfig): PinParamCheck =
        validate(config.active, config.hashBase64, config.saltBase64, config.iterations)

    /**
     * Regeln (reine Prüfung, kein Crypto-Aufruf):
     * - active: hash + salt vorhanden (nicht null/blank) und decodierbares
     *   Base64, iterations > 0 — sonst klarer REASON-Code.
     * - inactive: Material darf fehlen (Kurzel bleibt ohne); wenn Material
     *   ankommt, muss es decodierbar sein (defensive — kaputte Zeilen kommen
     *   nie zur Verifikation). iterations ist bei inaktiver Konfig ohne
     *   Bedeutung und wird nicht geprüft (Spec §2 schreibt inactive-Material
     *   nicht vor — falsche Restriktion würde legale Frames ablehnen).
     *
     * Base64-Variante: RFC 4648 Standard (+/ mit Padding — java-Basis-
     * Decoder); die AppLock-Generierung (Welle 2) muss dieselbe Variante
     * nutzen (Abgleich-Punkt im M1-Bericht).
     */
    fun validate(
        active: Boolean,
        hashBase64: String?,
        saltBase64: String?,
        iterations: Int,
    ): PinParamCheck {
        if (active) {
            if (hashBase64.isNullOrBlank() || saltBase64.isNullOrBlank()) {
                return PinParamCheck(false, REASON_MISSING_MATERIAL)
            }
            if (!isBase64(hashBase64)) return PinParamCheck(false, REASON_HASH_NOT_BASE64)
            if (!isBase64(saltBase64)) return PinParamCheck(false, REASON_SALT_NOT_BASE64)
            if (iterations <= 0) return PinParamCheck(false, REASON_ITERATIONS_NOT_POSITIVE)
        } else {
            if (!hashBase64.isNullOrBlank() && !isBase64(hashBase64)) {
                return PinParamCheck(false, REASON_HASH_NOT_BASE64)
            }
            if (!saltBase64.isNullOrBlank() && !isBase64(saltBase64)) {
                return PinParamCheck(false, REASON_SALT_NOT_BASE64)
            }
        }
        return PinParamCheck(true, REASON_OK)
    }

    /** Base64-Prüfung: Decodierbarkeit + nicht-leer = gültig; leere/blank = ungültig. */
    fun isBase64(value: String): Boolean = try {
        !value.isBlank() && Base64.getDecoder().decode(value).isNotEmpty()
    } catch (_: IllegalArgumentException) {
        false
    }
}
