package com.hermesandroid.bridge.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WELLE-13 P11 (Datum-Chip) — Regeln der Tageswechsel-Gruppierung als
 * JVM-Vertrag (die Composables rendern nur, die Regeln sind pur):
 *
 * - chipVisible: Datum bekannt UND verschieden vom Vorgänger (null-Vorgänger
 *   = erste Nachricht → Chip); leeres Datum = BEWUSST kein Chip (kein
 *   erfundenes Datum für alte Disk-Restore-Einträge).
 * - dayLabel: „Heute“/„Gestern“ je Schlüssel-Vergleich, sonst ausgeschrieben
 *   deutsches Datum; unbrauchbarer Schlüssel = null (kein Chip, ehrlich).
 * - dayKey: Tages-Schlüssel aus Unix-Millisekunden, stabil „yyyy-MM-dd“.
 */
class ChatDateRulesTest {

    // ── chipVisible ────────────────────────────────────────────────────────

    @Test
    fun chipVisibleOnKnownDayChangeAndFirstMessage() {
        assertTrue("Tageswechsel", ChatDateRules.chipVisible("2026-11-10", "2026-11-11"))
        assertTrue("erste Nachricht", ChatDateRules.chipVisible(null, "2026-11-11"))
    }

    @Test
    fun chipInvisibleOnSameDayOrUnknownDate() {
        assertFalse("gleicher Tag", ChatDateRules.chipVisible("2026-11-11", "2026-11-11"))
        assertFalse("kein Datum bekannt", ChatDateRules.chipVisible("2026-11-11", ""))
        assertFalse("erste Nachricht ohne Datum", ChatDateRules.chipVisible(null, ""))
    }

    // ── dayLabel ────────────────────────────────────────────────────────────

    @Test
    fun dayLabelTodayAndYesterday() {
        assertEquals("Heute", ChatDateRules.dayLabel("2026-11-11", "2026-11-11", "2026-11-10"))
        assertEquals("Gestern", ChatDateRules.dayLabel("2026-11-10", "2026-11-11", "2026-11-10"))
    }

    @Test
    fun dayLabelSpelledOutGermanDate() {
        val label = ChatDateRules.dayLabel("2026-11-08", "2026-11-11", "2026-11-10")
        assertNotNull(label)
        assertTrue("ausgeschrieben, deutsch", label!!.contains("November"))
    }

    @Test
    fun dayLabelUnknownOrBrokenDateIsNull() {
        assertNull("leer", ChatDateRules.dayLabel("", "2026-11-11", "2026-11-10"))
        assertNull("Müll-Schlüssel", ChatDateRules.dayLabel("kein-datum", "2026-11-11", "2026-11-10"))
    }

    // ── dayKey ──────────────────────────────────────────────────────────────

    @Test
    fun dayKeyIsStableIsoFormat() {
        val now = System.currentTimeMillis()
        val a = ChatDateRules.dayKey(now)
        val b = ChatDateRules.dayKey(now + 3_600_000L) // +1 h: i. d. R. derselbe Tag
        // ISO-Format garantiert; Gleichheit nur, solange die Stunde den Tag
        // nicht wechselt (23:00-Fall → bewusst nur das Format gepinnt).
        assertTrue(a.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        assertTrue(b.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
    }

    // ── W33-L17: dayKey in fester Zone (kein LocalDate.ofInstant, API 34) ───

    /**
     * W33-L17: dayKey rechnet den Moment in der ÜBERGEBENEN Zone auf den
     * Kalendertag um (Instant → atZone → toLocalDate, seit API 26) — nicht
     * über LocalDate.ofInstant (erst ab API 34; auf Android 8–13
     * NoSuchMethodError). Mit fester Zone Europe/Vienna pinnen die Tests
     * Tageswechsel und die Sommerzeit-/Winterzeit-Umstellungen; der Moment
     * kurz vor Mitternacht und kurz danach liegt teils im UTC-Vortag — die
     * Zonen-Logik darf nicht an UTC hängen.
     */
    @Test
    fun dayKeyAtZoneGroupsAcrossMidnightOnTheLocalDay() {
        val wien = java.time.ZoneId.of("Europe/Vienna")
        // 23:30 Wiener Zeit am 10.11. → Moment liegt UTC am 10.11. (22:30 UTC)
        assertEquals(
            "vor Mitternacht, gleicher Lokal-Tag",
            "2026-11-10",
            ChatDateRules.dayKey(1794349800000L, wien),
        )
        // 00:30 Wiener Zeit am 11.11. → derselbe Moment liegt UTC am 10.11.
        // (23:30 UTC): der Tag zählt zur Lokalzone, NICHT zu UTC.
        assertEquals(
            "nach Mitternacht, Lokal-Tag trotz UTC-Vortag",
            "2026-11-11",
            ChatDateRules.dayKey(1794353400000L, wien),
        )
    }

    @Test
    fun dayKeyAtZoneSurvivesSpringAndAutumnClockChange() {
        val wien = java.time.ZoneId.of("Europe/Vienna")
        // Sommerzeit-Frühling 2026: 29.03. 02:00 → 03:00.
        // 01:30 Lokalzeit (vor der Umstellung, UTC 00:30) → 29.03.
        assertEquals(
            "Frühling, Stunde vor der Umstellung",
            "2026-03-29",
            ChatDateRules.dayKey(1774744200000L, wien),
        )
        // 00:30 Lokalzeit (UTC 23:30 am 28.03.) → trotzdem 29.03.
        assertEquals(
            "Frühling, Mitternachts-Nachbar am UTC-Vortag",
            "2026-03-29",
            ChatDateRules.dayKey(1774740600000L, wien),
        )
        // 23:30 am 28.03. (UTC 22:30) → noch der Vortag.
        assertEquals(
            "Frühling, Tag vor der Umstellung",
            "2026-03-28",
            ChatDateRules.dayKey(1774737000000L, wien),
        )
        // Winterzeit-Herbst 2026: 25.10. 03:00 → 02:00 (Stunde doppelt).
        // 02:30 Sommerzeit (UTC 00:30), 01:30 Normalzeit (UTC 23:30 am 24.10.)
        // und 03:30 Normalzeit (UTC 02:30) — alle drei gehören lokal zum 25.10.
        assertEquals(
            "Herbst, Sommerzeit-Stunde",
            "2026-10-25",
            ChatDateRules.dayKey(1792888200000L, wien),
        )
        assertEquals(
            "Herbst, wiederholte Stunde",
            "2026-10-25",
            ChatDateRules.dayKey(1792884600000L, wien),
        )
        assertEquals(
            "Herbst, Normalzeit nach der Umstellung",
            "2026-10-25",
            ChatDateRules.dayKey(1792895400000L, wien),
        )
    }
}
