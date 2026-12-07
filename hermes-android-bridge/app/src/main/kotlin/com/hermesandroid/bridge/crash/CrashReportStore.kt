package com.hermesandroid.bridge.crash

import android.content.Context
import android.os.Build
import java.io.File
import com.hermesandroid.bridge.auth.PairingManager
import com.hermesandroid.bridge.client.RelayClient

/**
 * W33-P7e: Android-seitiger Absturzfang. Wird SO FRÜH wie möglich in
 * BridgeApplication.onCreate eingerichtet (VOR allen eigenen
 * Initialisierungen), damit auch ein Absturz beim Start erfasst wird.
 *
 * Verhalten:
 *  - Der Fang selbst darf nie abstürzen: jeder Schritt einzeln in try/catch.
 *  - Er schreibt schnell und klein (eine Datei, synchron — der Prozess stirbt
 *    gleich; hier NICHT in Thread/Warteschlange ausweichen).
 *  - Danach bleibt das Systemverhalten unverändert: der frühere
 *    UncaughtExceptionHandler (Ruhe-Meldung an das System) wird normal
 *    aufgerufen wie bisher.
 *  - Ablage NUR lokal als eine Datei im privaten App-Datenbereich; ein neuer
 *    Bericht ersetzt den alten (siehe [CrashReportRules.saveReportFile]).
 *  - Der Bericht ist vor der Ablage vollständig geschwärzt (Keine Nachrichten,
 *    Serveradressen, Schlüssel — Pfade/Adressen als Platzhalter).
 */
object CrashReportStore {

    private const val FILE_NAME = "absturzbericht.txt"

    /**
     * W33-L15: Merker-Datei — Kennung des Berichts, dessen Start-Hinweis
     * bereits gezeigt wurde; gleiche Ablageart wie der Bericht selbst
     * (eine Datei im privaten App-Datenbereich, atomar überzogen).
     */
    private const val SHOWN_MARKER_NAME = "absturzbericht_gezeigt.txt"

    @Volatile
    private var appVersion: String = "?"

    /** Einmalig beim App-Start (BridgeApplication.onCreate, erste Zeile). */
    fun install(context: Context) {
        appVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0)?.versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val report = CrashReportRules.buildReport(
                    timeLabel = CrashReportRules.formatTime(System.currentTimeMillis()),
                    appVersion = appVersion,
                    androidVersion = Build.VERSION.RELEASE ?: "?",
                    manufacturer = Build.MANUFACTURER ?: "?",
                    model = Build.MODEL ?: "?",
                    throwable = throwable,
                    // Punkt 4: die bekannte Serveradresse der App als Muster
                    // mitschicken — ein blässer Hostname (ohne https://) würde
                    // sonst von den URL-/IP-Mustern NICHT geschwärzt.
                    serverAddresses = knownServerAddresses(),
                )
                CrashReportRules.saveReportFile(reportFile(context), report)
            } catch (_: Throwable) {
                // Fang darf selbst nie abstürzen — stillschweigend.
            }
            try {
                // Systemverhalten unverändert: bisheriger Handler meldet den
                // Absturz wie gehabt weiter.
                previous?.uncaughtException(thread, throwable)
            } catch (_: Throwable) {
            }
        }
    }

    /** Die eine Bericht-Datei im privaten App-Datenbereich (keine Weiterspeicher). */
    fun reportFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun hasReport(context: Context): Boolean = try {
        reportFile(context).isFile
    } catch (_: Throwable) {
        false
    }

    fun readReport(context: Context): String? = try {
        reportFile(context).takeIf { it.isFile }?.readText()
    } catch (_: Throwable) {
        null
    }

    /** Uhrzeit des Berichts (Datei-Änderungszeit) für den Start-Hinweis. */
    fun dateLabel(context: Context): String? = try {
        val file = reportFile(context)
        if (file.isFile) CrashReportRules.formatTime(file.lastModified()) else null
    } catch (_: Throwable) {
        null
    }

    /**
     * W33-L15: Kennung des Berichts, dessen Start-Hinweis bereits gezeigt
     * wurde (aus der Merker-Datei) — null = noch nie gezeigt.
     */
    fun shownReportId(context: Context): String? = try {
        File(context.filesDir, SHOWN_MARKER_NAME)
            .takeIf { it.isFile }
            ?.readText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    /**
     * W33-L15: Merker ablegen, sobald der Start-Hinweis zu einem Bericht
     * gezeigt wurde — kein Scheitern kann den Ablauf stören.
     */
    fun markReportShown(context: Context, reportId: String?) {
        if (reportId.isNullOrBlank()) return
        try {
            CrashReportRules.saveReportFile(File(context.filesDir, SHOWN_MARKER_NAME), reportId)
        } catch (_: Throwable) {
        }
    }

    /**
     * Die bekannte Serveradresse der App — dieselbe Quelle, die auch
     * RelayClient.connect nutzt (Prefs `serverUrl`, Fallback Vault-Rettung).
     * Im Fang (je Absturz frisch gelesen) und beim Zeigen (probe) verbraucht;
     * jedes Scheitern still — der Bericht wird in jedem Fall geschwärzt.
     */
    fun knownServerAddresses(): List<String> = try {
        listOfNotNull(
            RelayClient.serverUrl ?: PairingManager.restoreUrlIfPrefsLost(),
        )
    } catch (_: Throwable) {
        emptyList()
    }
}
