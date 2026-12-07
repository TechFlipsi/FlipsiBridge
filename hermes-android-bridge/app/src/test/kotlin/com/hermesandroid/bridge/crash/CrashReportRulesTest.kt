package com.hermesandroid.bridge.crash

import java.io.File
import org.junit.Assert.assertFalse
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
    fun `Schwaerzung laesst gewoehnlichen Text und Quelldateien stehen`() {
        val red = CrashReportRules.redact(
            "Meldung: Boom in BridgeApplication.onCreate(BridgeApplication.kt:31)",
        )
        assertTrue(red.contains("Boom"))
        assertTrue(red.contains("BridgeApplication.kt:31"))
        assertFalse(red.contains("<Pfad>"))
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
