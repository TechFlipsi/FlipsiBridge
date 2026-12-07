package com.hermesandroid.bridge.chat

import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SE4 (Auftrag des Eigentümers, Vorbild PairingCodeCipher 06e67a5): Der
 * Inhalt des Chat-Verlaufs ([ChatHistoryStore], <agent>_<hash>.jsonl) wird
 * auf dem Handy VERSCHLÜSSELT gespeichert — ab jetzt ZEILENweise AES/GCM
 * mit einem Schlüssel aus dem ANDROIDEN Schlüsselspeicher (nicht exportier-
 * bar). Ein Disk-Exfiltrat (Backup/Root-Leser außerhalb der Sandbox) sieht
 * nur noch Ciphertext-Bubbles.
 *
 * Verträge (Parität zum bestehenden Store/Seal-Verbund):
 * - Das Integritäts-Siegel [HistorySeal] (P24) bleibt UNVERÄNDERT: es
 *   siegelt weiter den gesamten Datei-Inhalt — der jetzt verschlüsselte.
 *   TAMPERED/RECOVERED/KEY_UNAVAILABLE-Semantik unangetastet.
 * - Alt-Bestand (0.20.0: Klartext-Zeilen) wird OHNE Verlust beim ERSTEN
 *   LESEN umgezogen (ChatHistoryStore.load/loadAll schreiben die Datei
 *   atomar verschlüsselt zurück). Die reine Umzugs-Entscheidung ist die
 *   JVM-reine Funktion [migrationPending] — Testbarkeits-Parität zur
 *   PairingCodeMigration (PairingCodeCipher-Vorbild).
 * - AUSFALL-FALLE (Parität PairingCodeCipher): schlägt die Verschlüsselung
 *   ab (Keystore-Korruption/Ausfall), bleibt die Zeile bewusst KLARTEXT
 *   auf der Platte statt zu fehlen (sichtbarer Log beim Aufrufer) — der
 *   Tresor härten darf NIE Datenverlust produzieren. Sobald der Schlüssel-
 *   speicher wieder antwortet, migriert der nächste Leselauf den Mischstand
 *   komplett über.
 * - Verschleiert-unlesbare Zeile (Lesen ohne Chiffre): die Zeile wird beim
 *   Parsen übersprungen, AUF der Platte aber UNVERÄNDERT stehen gelassen
 *   (kein destructives Lesen) — Kürzen/Migrieren geschieht nur, solange
 *   zeilenweise entschlüsselbar ist.
 * - Zeilen-Granularität behält den J12-Append-Vertrag: je Bubble EIN GCM-
 *   Vorgang/EINE Zeile anhängen — kein Voll-Rewrite je Nachricht.
 *
 * Bewusst KEINE Fremd-Bibliothek: javax.crypto/KeyStore (Mittel wie
 * PairingCodeCipher).
 */
object ChatHistoryVault {

    /** Format-Marker (Zeilen-Präfix verschlüsselter Disk-Zeilen). */
    const val FORMAT_MARKER = "fbenc1:"

    /** Chiffre-Quelle: AndroidKeyStore-Welt im Store, JCE-Mock im Test. */
    interface VaultCipher {
        /** Klartext → Ciphertext-String; null = Chiffre-Ausfall (→ Klartext-Fallback). */
        fun seal(plain: String): String?

        /** Ciphertext-String → Klartext; null = Ausfall/Korruption (fail-closed je Zeile). */
        fun open(blob: String): String?
    }

    /** Disk-Zeile verschlüsselt? */
    fun isEncryptedLine(line: String): Boolean = line.startsWith(FORMAT_MARKER)

    /**
     * Klartext-Zeile → Disk-Zeile. Ohne Chiffre (null) oder bei Chiffre-
     * Ausfall wird die Zeile UNVERÄNDERT zurückgegeben (Klartext-Fallback,
     * Parität PairingCodeCipher — kein Datenverlust).
     */
    fun encodeLine(plain: String, cipher: VaultCipher?): String =
        cipher?.seal(plain)?.let { FORMAT_MARKER + it } ?: plain

    /**
     * Disk-Zeile → Klartext-Zeile. Unmarkierte (Alt-)Zeilen gehen unverändert
     * durch; verschlüsselte Zeilen werden entschlüsselt oder (Ausfall) als
     * null gemeldet — der Aufrufer überspringt sie, OHNE die Disk-Zeile zu
     * verwerfen.
     */
    fun decodeLine(line: String, cipher: VaultCipher?): String? =
        if (!isEncryptedLine(line)) {
            line
        } else {
            cipher?.open(line.removePrefix(FORMAT_MARKER))
        }

    /**
     * Reine Umzugs-Entscheidung (JVM-testbar, Parität PairingCodeMigration):
     * umziehen nur, wenn eine Chiffre da ist UND der Bestand noch Klartext-
     * Zeilen trägt. Ohne Chiffre wird NIEMALS umgeschrieben (Offenbetrieb
     * wie bisher). Leere Liste = nichts zu tun.
     */
    fun migrationPending(diskLines: List<String>, cipher: VaultCipher?): Boolean =
        cipher != null && diskLines.any { !isEncryptedLine(it) }
}

/**
 * SE4: AndroidKeyStore-Chiffre für die Verlauf-Zeilen — AES/GCM 256-bit,
 * Base64(iv||ct), Schlüssel nicht exportierbar, keine User-Auth nötig
 * (Hintergrund-Lese-/Schreib-Pfad wie beim P24-Siegel-Schlüssel).
 * Ausfall je Operation → null (Aufrufer fällt auf Klartext zurück, s.
 * [ChatHistoryVault.encodeLine]); JVM-Testumgebung (kein AndroidKeyStore-
 * Provider): [create] = null → dokumentierter Offenbetrieb (Parität zu
 * ChatHistoryStore.AndroidHistorySealKey).
 */
object AndroidChatHistoryKey {

    private const val TAG = "ChatHistoryVault"
    private const val KEY_ALIAS = "fb_chat_history_aes_v1"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    /** null = keine AndroidKeyStore-Welt auflösbar (JVM-Testumgebung). */
    fun create(): ChatHistoryVault.VaultCipher? {
        val keystoreResolvable = runCatching {
            KeyStore.getInstance(ANDROID_KEYSTORE).also { it.load(null) }
        }.isSuccess
        return if (keystoreResolvable) AndroidVaultCipher() else null
    }

    private class AndroidVaultCipher : ChatHistoryVault.VaultCipher {
        private val key: SecretKey? by lazy { resolve() }
        private val gcm: Cipher by lazy { Cipher.getInstance("AES/GCM/NoPadding") }

        @Synchronized
        override fun seal(plain: String): String? {
            val secret = key ?: return null
            return runCatching {
                gcm.init(Cipher.ENCRYPT_MODE, secret)
                val ct = gcm.doFinal(plain.toByteArray(Charsets.UTF_8))
                Base64.encodeToString(gcm.iv + ct, Base64.NO_WRAP)
            }.onFailure { Log.w(TAG, "Keystore-Verschlüsselung (Verlauf) fehlgeschlagen: ${it.message}") }
                .getOrNull()
        }

        @Synchronized
        override fun open(blob: String): String? {
            val secret = key ?: return null
            return runCatching {
                val raw = Base64.decode(blob, Base64.NO_WRAP)
                if (raw.size <= GCM_IV_BYTES) return@runCatching null
                gcm.init(
                    Cipher.DECRYPT_MODE,
                    secret,
                    GCMParameterSpec(GCM_TAG_BITS, raw.copyOfRange(0, GCM_IV_BYTES)),
                )
                String(gcm.doFinal(raw.copyOfRange(GCM_IV_BYTES, raw.size)), Charsets.UTF_8)
            }.onFailure { Log.w(TAG, "Keystore-Entschlüsselung (Verlauf) fehlgeschlagen: ${it.message}") }
                .getOrNull()
        }

        /** Schlüssel erzeugen/beschaffen (Muster: PairingCodeCipher). */
        private fun resolve(): SecretKey? = runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            KeyGenerator.getInstance("AES", ANDROID_KEYSTORE).apply {
                init(
                    android.security.keystore.KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                            android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setUserAuthenticationRequired(false)
                        .build(),
                )
            }.generateKey()
        }.getOrNull()
    }
}
