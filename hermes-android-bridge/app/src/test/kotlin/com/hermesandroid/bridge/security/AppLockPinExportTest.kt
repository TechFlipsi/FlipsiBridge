package com.hermesandroid.bridge.security

import android.content.SharedPreferences
import com.hermesandroid.bridge.wear.WearSyncRules
import com.hermesandroid.bridge.wearcontract.PinVerifyRules
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.spec.PBEKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M1 (Lane P) — PIN-Export für den Uhr-Spiegel (JVM-rein, KEIN
 * Robolectric): Fake-SharedPreferences + Fake-Keystore-Engine (Muster der
 * bestehenden AppLockManagerTest-Fake-Engine) → exportForWear-Material-Verband:
 * - keine PIN → inaktives Material (kein Keystore-Berührungspunkt);
 * - aktive PIN → ENTSIEGELTER PBKDF2-Hash (256 bit) + Salt (16 Bytes) +
 *   gespeicherte Iterationen — NIE der versiegelte Blob, NIE die Klartext-PIN;
 * - Keystore-Verband kaputt → fail-soft null → mapping-Verband verwirft.
 * Mapping-Verband über [WearSyncRules.pinConfig] + Validierung mit den
 * Uhr-Regeln ([PinVerifyRules] — dieselbe Base64-RFC-4648-Standard-Welt).
 */
class AppLockPinExportTest {

    /** Deterministische Fake-Engine: seal = Marker-Byte anhängen, unseal invers. */
    private class FakeLockCryptoEngine : LockCryptoEngine {
        var broken = false
        override fun seal(plain: ByteArray): ByteArray? =
            if (broken) null else plain + byteArrayOf(0x5A)

        override fun unseal(blob: ByteArray): ByteArray? =
            if (broken || blob.isEmpty() || blob.last() != 0x5A.toByte()) null
            else blob.dropLast(1).toByteArray()
    }

    /** In-Memory-Prefs (SharedPreferences-Interface ohne Android-Runtime). */
    private class FakeSharedPreferences : SharedPreferences {
        val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as? MutableSet<String>

        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private class FakeEditor(private val store: HashMap<String, Any?>) : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = storeChange(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = storeChange(key, values)
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = storeChange(key, value)
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = storeChange(key, value)
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = storeChange(key, value)
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = storeChange(key, value)
            override fun remove(key: String?): SharedPreferences.Editor { key?.let { removals.add(it) }; return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }

            private fun storeChange(key: String?, value: Any?): SharedPreferences.Editor {
                // W30-M1B-Compile-Fix: key ist String? → null-guard vor Map-Index.
                key?.let { changes[it] = value }
                return this
            }

            private fun flush() {
                if (clearAll) store.clear()
                for (key in removals) store.remove(key)
                for ((key, value) in changes) {
                    if (value == null) store.remove(key) else store[key] = value
                }
                clearAll = false
                removals.clear()
                changes.clear()
            }
        }
    }

    private val prefs = FakeSharedPreferences()
    private val engine = FakeLockCryptoEngine()
    private var now = 1_000_000L

    /** Frisches Manager-Bestand (Iterations-Zahl injiziert wie im Bestehenden-Test). */
    private fun manager(): AppLockManager = AppLockManager(prefs, engine, { now }, iterations = 1_000)

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        return javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    // ── Export-Verband ──────────────────────────────────────────────────────

    @Test
    fun export_ohne_pin_ist_inaktiv_mit_leerem_material() {
        val material = manager().exportForWear()
        assertNotNull(material)
        assertEquals(false, material!!.active)
        assertNull(material.hashBase64)
        assertNull(material.saltBase64)
        assertEquals(0, material.iterations)
        // Mapping: inaktives Frame bleibt uhr-verifizierbar (Material darf fehlen).
        val frame = WearSyncRules.pinConfig(material)
        assertNotNull(frame)
        assertEquals(false, frame!!.active)
        assertTrue(PinVerifyRules.validate(frame).ok)
    }

    @Test
    fun export_active_liefert_entsiegelten_pbkdf2_hash_mit_salt_und_iterationen() {
        val m = manager()
        assertEquals(PinChangeResult.Ok, m.setPin("1234"))
        val material = m.exportForWear()
        assertNotNull(material)
        assertEquals(true, material!!.active)
        assertEquals(1_000, material.iterations)
        val salt = Base64.getDecoder().decode(material.saltBase64)
        assertEquals(16, salt.size)
        // Entiegelung verbandsgenau: der Export-Hash ist der ROHE PBKDF2-Hash ...
        val expected = derive("1234", salt, 1_000)
        assertTrue(MessageDigest.isEqual(expected, Base64.getDecoder().decode(material.hashBase64)))
        // ... und NIE der versiegelte Blob aus den Prefs.
        val sealed = prefs.getString("pin_hash_sealed", null)
        assertNotNull(sealed)
        assertFalse(material.hashBase64 == sealed)
        // Mapping + Uhr-Regeln: aktives Material verifiziert sauber.
        val frame = WearSyncRules.pinConfig(material)
        val check = PinVerifyRules.validate(frame!!.active, frame.hashBase64, frame.saltBase64, frame.iterations)
        assertTrue(check.ok)
    }

    @Test
    fun export_mit_defekter_keystore_engine_failt_soft_null() {
        val m = manager()
        assertEquals(PinChangeResult.Ok, m.setPin("1234"))
        engine.broken = true
        assertNull(m.exportForWear())
        assertNull(WearSyncRules.pinConfig(m.exportForWear()))
    }

    // ── pinEpoch (Spiegel-Faden der Engine) ─────────────────────────────────

    @Test
    fun pin_epoch_springt_je_materialaenderung_und_nicht_bei_fehlern() {
        val m = manager()
        assertEquals(0, m.pinEpoch.value)
        assertEquals(PinChangeResult.Ok, m.setPin("1234"))
        assertEquals(1, m.pinEpoch.value)
        assertEquals(PinChangeResult.Ok, m.changePin("1234", "5678"))
        // manager(iterations=1_000) erzeugt bewusst LEGACY-Material: changePin
        // verifiziert zuerst den alten Hash → löst die W16-P25-Hash-MIGRATION
        // aus (bumpPinEpoch, AppLockManager Z.517: frischer Salt/Hash = neues
        // Uhr-Spiegel-Material) UND setzt danach den neuen Pin (bump) = 2
        // Sprünge. Koordinator-Entscheidung W30 (Lane-B-Befund): PROD folgt
        // seinem dokumentierten Vertrag — die Testerwartung war der Bug.
        assertEquals(3, m.pinEpoch.value)
        assertEquals(PinChangeResult.WrongCurrentPin, m.changePin("9999", "1234"))
        assertEquals(3, m.pinEpoch.value)
        assertTrue(m.clearPin("5678"))
        // setPin-im-changePin schreibt wieder LEGACY-Material (Konstruktor-
        // iterations=1_000) — der clearPin-verify löst die ZWEITE Migration
        // aus (Bump; frischer Salt/Hash = neues Uhr-Spiegel-Material) UND
        // clearPin bumped das entfernte Material = +2. Prod folgt seinem
        // dokumentierten W16-P25-Vertrag (Migration = Materialänderung).
        assertEquals(5, m.pinEpoch.value)
    }
}
