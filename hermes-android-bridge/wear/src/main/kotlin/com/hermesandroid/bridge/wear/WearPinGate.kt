package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.PinVerifyRules
import com.hermesandroid.bridge.wearcontract.P2WPinConfig
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * W30 M1 (Lane W): PIN-Gate-Verifikation der Uhr (Brief Punkt 4) — LOAKAL,
 * PBKDF2WithHmacSHA256, GLEICHE Parametrierung wie der Handy-AppLock:
 * 256-Bit-Schlüssel, 16-Byte-Salt, Iterationszahl aus dem Frame ([Material]
 * — NIE hartkodiert; die Handy-Seite (AppLockManager) generiert mit
 * PBKDF2_ITERATIONS = 130_000, SALT_BYTES = 16, keyLength 256 — Kommentar-
 * Parität, keine Kopie: der Frame gibt die Zahl vor).
 *
 * Material-NIE-Klartext-Regel (Spec §2): der P2WPinConfig-Frame trägt nur
 * hash+salt (Base64, RFC 4648 — Parität zur Handy-Generierung) + iterations;
 * die PIN fließt NIE über den Draht. KEIN Setup-Weg auf der Uhr (Pflege nur
 * Handy — Roadmap); das Gate sperrt die App beim Öffnen, wenn active=true.
 *
 * javax.crypto läuft im JVM-Test mit den bekannten Parametern
 * ([com.hermesandroid.bridge.wear.WearPinGateTest]).
 */
object WearPinGate {

    /**
     * Verifikations-Material aus einem P2WPinConfig: nur gültig, wenn
     * [PinVerifyRules] die Parameter freigibt (decodeable Base64,
     * iterations > 0). hash = 32 Bytes (256-Bit-Ausgang), salt = 16 Bytes
     * laut Handy-Generierung — die Uhr prüft die LÄNGE bewusst nicht hart
     * (der Frame gibt das Material vor; Parität-Kommentar oben).
     */
    data class Material(
        val active: Boolean,
        val iterations: Int,
        val hash: ByteArray?,
        val salt: ByteArray?,
    ) {
        /** true = PIN-Eingaben sind gegen dieses Material verifizierbar. */
        val verifiable: Boolean
            get() = active && hash != null && salt != null && iterations > 0
    }

    /**
     * Frame → Material (reine Zuordnung; [PinVerifyRules.validate] filtert
     * Unbrauchbares aus — kaputte Zeilen kommen NIE zur Verifikation).
     */
    fun material(config: P2WPinConfig): Material {
        val check = PinVerifyRules.validate(
            config.active,
            config.hashBase64,
            config.saltBase64,
            config.iterations,
        )
        val hash = decodeBase64(config.hashBase64)
        val salt = decodeBase64(config.saltBase64)
        return Material(
            active = config.active,
            iterations = if (check.ok) config.iterations else 0,
            hash = hash,
            salt = salt,
        )
    }

    /**
     * PIN prüfen (LOAKAL): PBKDF2WithHmacSHA256 mit Frame-Parametern,
     * 256-Bit; Zeit-konstanter Vergleich ([MessageDigest.isEqual] — kein
     * Byte-Offset-Orakel). false bei inaktivem/ungültigem Material (kein
     * Crash, kein Rate-Verhalten — Autorisieren macht die Handy-App, die Uhr
     * ist nur Display-Sitzung).
     */
    fun verify(material: Material, pin: String): Boolean {
        if (!material.verifiable) return false
        val hash = material.hash ?: return false
        val salt = material.salt ?: return false
        val derived = derivePinHash(pin, salt, material.iterations) ?: return false
        return MessageDigest.isEqual(derived, hash)
    }

    /** PBKDF2-Ableitung — GLEICHE Parametrierung wie Handy-AppLock (KDoc oben). */
    private fun derivePinHash(pin: String, salt: ByteArray, iterations: Int): ByteArray? =
        try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pin.toCharArray(), salt, iterations, 256))
                .encoded
        } catch (_: Exception) {
            null
        }

    private fun decodeBase64(value: String?): ByteArray? =
        value?.takeIf { it.isNotBlank() }?.let { b64 ->
            try {
                java.util.Base64.getDecoder().decode(b64)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
}
