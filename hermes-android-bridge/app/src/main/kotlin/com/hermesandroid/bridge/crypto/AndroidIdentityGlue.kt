package com.hermesandroid.bridge.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * W30 M2 S2 (Lane M2-K): Android-Glue des Identity-Speichers — Adapter-Seite
 * nach Design-SSOT docs/w30-m2-core-extraction-design.md (§2 "Bleibt in :app"):
 * SharedPreferences + AndroidKeyStore sind Android-Konstrukte; das :core-Modul
 * bekommt nur die Interfaces [IdentityKeyValueStore]/[IdentitySealer] (in
 * crypto/IdentityStore.kt, gleiche Package-Linie — Split-Package über
 * :core+:app ist in Kotlin/Gradle 2.0.21 ohne JPMS legal, Risiko §7.1). Die
 * Original-KDoc-Zeilen der beiden Klassen wanderten unverändert mit —
 * Verhalten byte-identisch zum Vorher-Stand von app/crypto/IdentityStore.kt.
 */

/** SharedPreferences-Adapter (Produktion). */
class PrefsIdentityStore(context: Context) : IdentityKeyValueStore {
    private val prefs = context.getSharedPreferences("flipsibridge_crypto", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/** Produktion: AES-256-GCM-Schlüssel im AndroidKeyStore, Blob = [12-Byte-IV][ct‖Tag]. */
class AndroidKeystoreIdentitySealer : IdentitySealer {

    private fun keyOrNull(): javax.crypto.SecretKey? = runCatching {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
            }.generateKey()
    }.getOrNull()

    override fun seal(plain: ByteArray): ByteArray? = runCatching {
        val key = keyOrNull() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.iv + cipher.doFinal(plain)
    }.getOrNull()

    override fun unseal(blob: ByteArray): ByteArray? = runCatching {
        if (blob.size <= GCM_IV_BYTES) return null
        val key = keyOrNull() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, blob, 0, GCM_IV_BYTES))
        cipher.doFinal(blob, GCM_IV_BYTES, blob.size - GCM_IV_BYTES)
    }.getOrNull()

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "flipsibridge_identity_wrap"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
