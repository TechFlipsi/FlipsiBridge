package com.hermesandroid.bridge.auth

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SE2 (07.12.2026): Umzugs-Entscheidung für die verschlüsselte Ablage des
 * Kopplungscodes — REINE Funktion, bewusst ohne Android-Deps (kein Keystore,
 * keine Robolectric-Laufzeit), damit die komplette Migrationsmatrix hier
 * JVM-seitig rot/grün beweisbar ist (Keystore-Werkzeuge selbst laufen nur am
 * Gerät — dort trägt der Fallback die Last, siehe PairingCodeCipher-Header).
 */
class PairingCodeMigrationTest {

    @Test
    fun `alt-stand klartext allein wird migriert`() {
        assertEquals(
            PairingCodeMigration.DECISION_MIGRATE,
            PairingCodeMigration.decideAsName(plainPrefs = "XK7Q2M9V4RZT", encPrefs = null),
        )
        assertEquals(
            PairingCodeMigration.DECISION_MIGRATE,
            PairingCodeMigration.decideAsName(plainPrefs = "ABC123", encPrefs = ""),
        )
    }

    @Test
    fun `verschlüsselter wert gewinnt wenn kein klartext mehr da ist`() {
        assertEquals(
            PairingCodeMigration.DECISION_USE_ENCRYPTED,
            PairingCodeMigration.decideAsName(plainPrefs = null, encPrefs = "aXZjxk=="),
        )
        assertEquals(
            PairingCodeMigration.DECISION_USE_ENCRYPTED,
            PairingCodeMigration.decideAsName(plainPrefs = "", encPrefs = "aXZjxk=="),
        )
    }

    @Test
    fun `klartext neben enc-wert erzwingt erneuten umzug`() {
        assertEquals(
            PairingCodeMigration.DECISION_RE_MIGRATE,
            PairingCodeMigration.decideAsName(plainPrefs = "ABC123", encPrefs = "aXZjxk=="),
        )
    }

    @Test
    fun `beide leer bedeutet weder noch`() {
        assertEquals(
            PairingCodeMigration.DECISION_NEITHER,
            PairingCodeMigration.decideAsName(plainPrefs = null, encPrefs = null),
        )
        assertEquals(
            PairingCodeMigration.DECISION_NEITHER,
            PairingCodeMigration.decideAsName(plainPrefs = "   ", encPrefs = ""),
        )
    }

    @Test
    fun `whitespace um den werten zählt als leer`() {
        assertEquals(
            PairingCodeMigration.DECISION_MIGRATE,
            PairingCodeMigration.decideAsName(plainPrefs = "  ABC123  ", encPrefs = "  "),
        )
    }
}
