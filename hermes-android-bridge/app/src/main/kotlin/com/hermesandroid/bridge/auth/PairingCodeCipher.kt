package com.hermesandroid.bridge.auth

import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SE2 (07.12.2026): Kopplungscode im Klartext in den App-Einstellungen
 * (SharedPreferences `pairing_code`) war der Befund — der Code liegt ab
 * jetzt AES/GCM-verschlüsselt (Schlüssel im ANDROIDEN Schlüsselspeicher,
 * Alias [KEY_ALIAS]) in den Prefs. Ein Prefs-Exfiltrat (Backup/Root-Leser
 * außerhalb der Sandbox) sieht dann nur noch Ciphertext.
 *
 * Umzug (Migration) alter Klartext-Werte passiert BEIM ERSTEN LESEN im
 * [PairingManager.ensureCodeExists]: Klartext verschlüsseln, enc-Eintrag
 * schreiben, Klartext-Eintrag löschen. Die ENTRIEG-Entscheidung selbst ist
 * die REINE Funktion [PairingCodeMigration.decide] — ohne Android-Deps,
 * direkt JVM-testbar, damit die Migration-Matrix rot/grün beweisbar ist.
 *
 * Ausfall-Falle (Bewusst-Entscheidung, W-S-Kommentar übernommen): schlägt
 * die Verschlüsselung ab (Keystore-Korruption/PKM-Fehler), bleibt der
 * Klartext-Pref bewusst STEHEN (sichtbarer Log) statt stille Regenerate-
 * Kaskade — der Tresor härten darf nicht den Wiederherstellungs-Weg töten.
 */
object PairingCodeMigration {

    /** Was mit den beiden Prefs-Ständen (Klartext, verschlüsselt) zu tun ist. */
    enum class Decision {
        /** Klartext vorhanden, noch kein enc-Wert → verschlüsseln, Klartext löschen. */
        MIGRATE,

        /** enc-Wert vorhanden, kein Klartext → normaler Betrieb (entschlüsseln). */
        USE_ENCRYPTED,

        /** Klartext UND enc-Wert vorhanden → Klartext gewinnt (neuere Quelle), erneut umziehen. */
        RE_MIGRATE,

        /** Beide leer → Vault-Nachzug/Neuerzeugung durch den Aufrufer. */
        NEITHER,
    }

    const val DECISION_MIGRATE = "MIGRATE"
    const val DECISION_USE_ENCRYPTED = "USE_ENCRYPTED"
    const val DECISION_RE_MIGRATE = "RE_MIGRATE"
    const val DECISION_NEITHER = "NEITHER"

    /**
     * Reine Umzugs-Entscheidung: Klartext gewinnt NIE gegen den enc-Wert,
     * ABER existiert Klartext (Alt-Stand) neben leerem enc, wird migratiert.
     * Whitespace-only zählt als leer (trim-Verband wie im PairingManager).
     */
    fun decide(plainPrefs: String?, encPrefs: String?): Decision {
        val plain = plainPrefs?.trim().orEmpty()
        val enc = encPrefs?.trim().orEmpty()
        return when {
            plain.isNotEmpty() && enc.isNotEmpty() -> Decision.RE_MIGRATE
            plain.isNotEmpty() -> Decision.MIGRATE
            enc.isNotEmpty() -> Decision.USE_ENCRYPTED
            else -> Decision.NEITHER
        }
    }

    /** Same-Verband als String (für Logs/Tests ohne Enum-Import). */
    fun decideAsName(plainPrefs: String?, encPrefs: String?): String = when (decide(plainPrefs, encPrefs)) {
        Decision.MIGRATE -> DECISION_MIGRATE
        Decision.USE_ENCRYPTED -> DECISION_USE_ENCRYPTED
        Decision.RE_MIGRATE -> DECISION_RE_MIGRATE
        Decision.NEITHER -> DECISION_NEITHER
    }
}

/**
 * Schlüsselspeicher-Cipher für den Kopplungscode: AES/GCM, Schlüssel im
 * AndroidKeyStore (nicht exportierbar), Format Base64(iv || ciphertext).
 * Gibt null zurück, wenn der Schlüsselspeicher nicht erreichbar ist —
 * der Aufrufer fällt dann bewusst auf den alten Klartext-Stand zurück.
 */
object PairingCodeCipher {

    private const val TAG = "PairingCodeCipher"
    private const val KEY_ALIAS = "flipsi_pairing_code_key_v1"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** Verschlüsselt Klartext → Base64(iv||ct); null = Keystore-Ausfall. */
    fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }.onFailure { Log.w(TAG, "Keystore-Verschlüsselung fehlgeschlagen: ${it.message}") }
        .getOrNull()

    /** Entschlüsselt Base64(iv||ct); null = Ausfall/Korruption (fail-closed). */
    fun decrypt(encoded: String): String? = runCatching {
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        if (blob.size <= GCM_IV_BYTES) return@runCatching null
        val iv = blob.copyOfRange(0, GCM_IV_BYTES)
        val ct = blob.copyOfRange(GCM_IV_BYTES, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.onFailure { Log.w(TAG, "Keystore-Entschlüsselung fehlgeschlagen: ${it.message}") }
        .getOrNull()

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", ANDROID_KEYSTORE).apply {
            init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                        android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }
}
