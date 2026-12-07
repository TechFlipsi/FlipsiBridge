package com.hermesandroid.bridge.crash

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W33-P7e: Einheitstests für den reinen Absturzbericht (App/src/test, ohne
 * Android-SDK — der Bericht baut die SDK-losen Angaben je Aufruf ein).
 */
class CrashReportRulesTest {

    @Test
    fun `Bericht enthaelt alle vorgeschriebenen Angaben`() {
        val t = IllegalStateException("Boom")
        t.stackTrace = arrayOf(
            StackTraceElement(
                "com.hermesandroid.bridge.crash.Crashy",
                "run",
                "Crashy.kt",
                42,
            ),
        )
        val report = CrashReportRules.buildReport(
            timeLabel = "07.12.2026 14:33",
            appVersion = "0.13.2",
            androidVersion = "14",
            manufacturer = "Google",
            model = "Pixel 8",
            throwable = t,
        )
        assertTrue(report.contains("Uhrzeit: 07.12.2026 14:33"))
        assertTrue(report.contains("App-Version: 0.13.2"))
        assertTrue(report.contains("Android-Version: 14"))
        assertTrue(report.contains("Gerät: Google Pixel 8"))
        assertTrue(report.contains("Fehlerart: java.lang.IllegalStateException"))
        assertTrue(report.contains("Meldung: Boom"))
        assertTrue(report.contains("Crashy.kt:42"))
    }

    @Test
    fun `Bericht schwaerzt Pfade und Adressen aus Meldung und Aufrufliste`() {
        val t = RuntimeException(
            "Fehler bei /data/user/0/com.hermesandroid.bridge/files/x.txt " +
                "(http://192.168.1.7:8765, mail a@b.co)",
        )
        t.stackTrace = arrayOf(
            StackTraceElement("com.example.Loader", "load", "Loader.kt", 7),
        )
        val report = CrashReportRules.buildReport(
            timeLabel = "07.12.2026 10:00",
            appVersion = "1.0",
            androidVersion = "14",
            manufacturer = "Google",
            model = "Pixel 8",
            throwable = t,
        )
        assertFalse(report.contains("data/user"))
        assertFalse(report.contains("192.168.1.7"))
        assertFalse(report.contains("http://"))
        assertFalse(report.contains("a@b.co"))
        assertTrue(report.contains("<Pfad>"))
        assertTrue(report.contains("<Adresse>"))
    }

    @Test
    fun `Blosser Hostname der bekannten Serveradresse wird geschwaerzt`() {
        // Vorlage: Fehlermeldung mit NUR dem Hostnamen (ohne https://) —
        // URL-/IP-Muster treffen so etwas nicht; nur das mitgeschickte
        // Adress-Muster (Quelle wie RelayClient) schwärzt es.
        val t = RuntimeException("Verbindung zu mein-relais.ddns.net:9443 fehlgeschlagen (Timeout)")
        t.stackTrace = arrayOf(StackTraceElement("com.example.Loader", "load", "Loader.kt", 7))
        val report = CrashReportRules.buildReport(
            timeLabel = "07.12.2026 11:00",
            appVersion = "1.0",
            androidVersion = "14",
            manufacturer = "Google",
            model = "Pixel 8",
            throwable = t,
            serverAddresses = listOf("https://mein-relais.ddns.net:9443"),
        )
        assertFalse(report.contains("mein-relais.ddns.net"))
        assertTrue(report.contains("<Adresse>"))
        // Scheme-los gespeicherte Adresse (wie im Profil-Store möglich) wirkt auch.
        val red2 = CrashReportRules.redact(
            "WS-Endpunkt wein-relais.ddns.net:9443 nicht erreichbar",
            listOf("wein-relais.ddns.net:9443"),
        )
        assertFalse(red2.contains("wein-relais.ddns.net"))
    }

    @Test
    fun `Schwaerzungs-Schranke laesst kurze punktlose Muster und gewoehnlichen Text stehen`() {
        val red = CrashReportRules.redact(
            "Meldung: Pixel 8 berichtet pi und lan im Text",
            listOf("https://pi:9", "http://lan", "ohnePunkt:8765"),
        )
        assertTrue(red.contains("Pixel"))
        assertTrue(red.contains("berichtet pi und lan im Text"))
    }

    @Test
    fun `Schwaerzung laesst gewoehnlichen Text und Quelldateien stehen`() {
        val red = CrashReportRules.redact(
            "Meldung: Boom in BridgeApplication.onCreate(BridgeApplication.kt:31)",
        )
        assertTrue(red.contains("Boom"))
        assertTrue(red.contains("BridgeApplication.kt:31"))
        assertFalse(red.contains("<Pfad>"))
    }

    @Test
    fun `Start-Hinweis erscheint je Bericht genau einmal und nie fuer leeren Bericht`() {
        val idA = CrashReportRules.reportId("Bericht A")
        val idB = CrashReportRules.reportId("Bericht B")
        assertTrue(idA != null && idB != null && idA != idB)
        // Kennung: erste 16 Zeichen der SHA-256 als Hex.
        assertTrue(Regex("^[0-9a-f]{16}$").matches(idA!!))

        // Ohne Bericht → nie.
        assertFalse(CrashReportRules.shouldShowHint(false, idA, null))
        // Neuer Bericht, noch nie gezeigt → ja.
        assertTrue(CrashReportRules.shouldShowHint(true, idA, null))
        // Gleicher Bericht nochmals → nein.
        assertFalse(CrashReportRules.shouldShowHint(true, idA, idA))
        // Neuerer (anderer) Bericht nach gezeigtem alten → ja.
        assertTrue(CrashReportRules.shouldShowHint(true, idB, idA))
        // Leerer Bericht gilt nie als neu (keine Kennung).
        assertNull(CrashReportRules.reportId(null))
        assertNull(CrashReportRules.reportId(""))
        assertNull(CrashReportRules.reportId("   "))
        assertFalse(CrashReportRules.shouldShowHint(true, null, null))
    }

    @Test
    fun `Neuer Bericht ersetzt den alten in derselben Datei`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "w33-p7e-crash-test")
        dir.mkdirs()
        val file = File(dir, "absturzbericht.txt")
        try {
            assertTrue(CrashReportRules.saveReportFile(file, "ALT"))
            assertTrue(CrashReportRules.saveReportFile(file, "NEU"))
            assertTrue(file.readText() == "NEU")
        } finally {
            file.delete()
            dir.delete()
        }
    }
}
