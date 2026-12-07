package com.hermesandroid.bridge.auth

import android.content.Context
// Robolectric-eigener Application-Zugriff (androidx.test:core ist keine
// Dependency — gleiche Wahl wie PairingVaultTest):
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * SE16 (07.12.2026, Befund SE16): der Vault-Spiegel (`app_vault/
 * pairing_code.v1`) schrieb den Kopplungscode WEITERHIN im KLARTEXT — die
 * SE2-Verschlüsselung (06e67a5) wirkte nur auf die Prefs. Zweierlei beweisbar:
 *
 *  1. REINE Umzugs-Matrix (unten, JVM-seitig, ohne Android-Deps — Vorlage:
 *     PairingCodeMigrationTest): Alt-Klartext vs. enc1:-Spiegel vs. leer.
 *  2. Robolectric-Verhalten am ECHTEN Datei-Spiegel: alter Klartext überlebt
 *     das Lesen OHNE Verlust. Robolectric hat KEINEN AndroidKeyStore —
 *     PairingCodeCipher fällt auf null zurück — deshalb beweisen die
 *     Robolectric-Fälle hier bewusst den SE2-Ausfall-Verband (Spiegel bleibt
 *     LESBAR, sichtbarer Log statt stiller Todes-Falle); die echte
 *     enc1:-Verschlüsselung läuft nur am Gerät (Keystore-Werkzeuge).
 */
class PairingVaultMigrationTest {

    @Test
    fun `alt-stand klartext ohne praefix wird als legacy erkannt`() {
        assertEquals(
            PairingVaultMigration.KIND_LEGACY_PLAIN,
            PairingVaultMigration.kindAsName("XK7Q2M9V4RZT"),
        )
        assertEquals(
            PairingVaultMigration.KIND_LEGACY_PLAIN,
            PairingVaultMigration.kindAsName("  ABC123  "),
        )
    }

    @Test
    fun `enc1 praefix wird als verschluesselt erkannt`() {
        assertEquals(
            PairingVaultMigration.KIND_ENCRYPTED,
            PairingVaultMigration.kindAsName("enc1:aXZjxk9xYZ=="),
        )
        assertEquals(
            PairingVaultMigration.KIND_ENCRYPTED,
            PairingVaultMigration.kindAsName("enc1:"),
        )
    }

    @Test
    fun `leer oder null zählt als blank`() {
        assertEquals(PairingVaultMigration.KIND_BLANK, PairingVaultMigration.kindAsName(null))
        assertEquals(PairingVaultMigration.KIND_BLANK, PairingVaultMigration.kindAsName(""))
        assertEquals(PairingVaultMigration.KIND_BLANK, PairingVaultMigration.kindAsName("   \n"))
    }

    @Test
    fun `kein alt-code des alphabets enthaelt je das enc1 praefix`() {
        // "enc1:" enthält (e, n, c, :) — alles außerhalb des Code-Alphabets
        // (A-Z/2-9): ein generierter Alt-Code kann das Präfix strukturell
        // nie tragen, keine Kollision bei der Alt-Neu-Unterscheidung.
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        assertTrue("enc1:".any { it !in alphabet })
    }
}

@RunWith(RobolectricTestRunner::class)
class PairingVaultEncryptionTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = RuntimeEnvironment.getApplication() as Context
        context.getSharedPreferences("hermes_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getDir("vault", Context.MODE_PRIVATE)
            .resolve("pairing_code.v1").delete()
    }

    private fun vaultRaw(): String? {
        val f = context.getDir("vault", Context.MODE_PRIVATE).resolve("pairing_code.v1")
        return if (f.exists()) f.readText().trim() else null
    }

    private fun writeRawVault(content: String) {
        val f = context.getDir("vault", Context.MODE_PRIVATE).resolve("pairing_code.v1")
        f.writeText(content)
    }

    @Test
    fun `alter klartext-spiegel überlebt das lesen ohne verlust`() {
        val alt = "XK7Q2M9V4RZT"
        writeRawVault(alt)

        PairingManager.init(context)
        assertEquals(alt, PairingManager.getCode())
        assertEquals(PairingManager.CodeEvent.RESTORED, PairingManager.getLastCodeEvent())

        // Robolectric ohne AndroidKeyStore → Verschlüsselung schlägt fehl und
        // der SE2-Ausfall-Verband greift: der Spiegel bleibt LESBAR (Klartext,
        // sichtbarer Log) — der Wert geht beim Umzieh-Versuch NICHT verloren.
        assertEquals(alt, vaultRaw())
    }

    @Test
    fun `spiegel nach dem init lesbar (keystore-fallback, robol. ohne keystore)`() {
        PairingManager.init(context)
        val code = PairingManager.getCode()
        assertEquals(12, code.length)
        val raw = vaultRaw()
        assertTrue("Spiegel muss existieren und lesbar sein", raw != null)
        assertEquals(code, raw)
    }

    @Test
    fun `unlesbarer verschlüsselter spiegel → sichtbar neu generiert, kein crash`() {
        writeRawVault("enc1:muellBROKEN")

        // Prefs leer + Spiegel entschlüsselt nicht → NEU-GENERIEREN, aber
        // NIE still (sichtbares Event) und ohne Ausnahme-Schmettern.
        PairingManager.init(context)
        assertEquals(12, PairingManager.getCode().length)
        assertEquals(PairingManager.CodeEvent.REGENERATED, PairingManager.getLastCodeEvent())
    }
}
