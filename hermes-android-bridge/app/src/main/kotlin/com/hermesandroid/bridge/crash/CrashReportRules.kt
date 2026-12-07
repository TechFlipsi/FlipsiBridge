package com.hermesandroid.bridge.crash

import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.hermesandroid.bridge.server.ServerProfileRules

/**
 * W33-P7e: reiner (JVM-seitiger) Teil des Absturzberichts — ohne Android-
 * Klassen, darum ohne SDK einsetzt und in app/src/test/ geprüft. Der
 * Android-seitige Fang lebt in [CrashReportStore].
 *
 * Datenschutz-Vertrag (Punkt 4): Der Bericht enthält KEINE Nachrichten, KEINE
 * Serveradressen und KEINE Schlüssel. Fehlermeldungen und Aufruflisten können
 * solche Inhalte tragen (Dateipfade in Meldungen, Adressen in URLs/IPs,
 * Schlüssel in Meldungen) — [redact] schwärzt Pfade und Adressen deshalb
 * VOR jeder Ablage, der gespeicherte Bericht ist vollständig geschwärzt.
 */
object CrashReportRules {

    /** Aufrufliste klein halten — schnell schreiben, bevor der Prozess stirbt. */
    private const val MAX_FRAMES = 25

    private val TIME_FORMAT = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())

    /** Uhrzeit als „dd.MM.yyyy HH:mm“ (Fehler → Millis-Zahl, Fang darf nie scheitern). */
    fun formatTime(millis: Long): String = try {
        TIME_FORMAT.format(Date(millis))
    } catch (_: Throwable) {
        millis.toString()
    }

    /**
     * Baut den Berichttext aus den Vorgabe-Angaben (Uhrzeit, App-Version,
     * Android-Version, Hersteller/Bezeichnung, Fehlerart, Meldung, Aufrufliste
     * mit Datei und Zeile) und schwärzt ihn VOR Rückgabe — der Aufrufer kann
     * nichts Ungeschwärztes mehr speichern.
     */
    fun buildReport(
        timeLabel: String,
        appVersion: String,
        androidVersion: String,
        manufacturer: String,
        model: String,
        throwable: Throwable,
        serverAddresses: Collection<String> = emptyList(),
    ): String {
        val sb = StringBuilder()
        sb.append("FlipsiBridge Absturzbericht\n")
        sb.append("Uhrzeit: ").append(timeLabel).append('\n')
        sb.append("App-Version: ").append(orUnknown(appVersion)).append('\n')
        sb.append("Android-Version: ").append(orUnknown(androidVersion)).append('\n')
        sb.append("Gerät: ")
            .append(orUnknown(manufacturer)).append(' ')
            .append(orUnknown(model)).append('\n')
        sb.append("Fehlerart: ").append(throwable.javaClass.name).append('\n')
        sb.append("Meldung: ").append(throwable.message ?: "").append('\n')
        sb.append("Aufrufliste:\n")
        val frames = throwIfPossible { throwable.stackTrace } ?: emptyArray()
        for (frame in frames.take(MAX_FRAMES)) {
            sb.append("  bei ")
                .append(frame.className).append('.').append(frame.methodName)
                .append('(').append(frame.fileName ?: "Unbekannt").append(':')
                .append(frame.lineNumber).append(")\n")
        }
        if (frames.size > MAX_FRAMES) sb.append("  … (gekürzt)\n")
        return redact(sb.toString(), serverAddresses)
    }

    /**
     * Schwärzung (Punkt 4): Dateipfade (private App-Daten, System-, Speicher-
     * Pfade), URLs und IPs sowie E-Mail-Adressen werden maskiert. Über
     * [extraPatterns] wird die bekannte Serveradresse der App (Quelle wie
     * RelayClient.connect) als MUSTER mitgeschickt — ein BLOSSER Hostname
     * (ohne https://) matcht sonst keines der URL-/IP-Muster und bliebe
     * klartextig im Bericht. Reine Funktion — ein Fehlschlag liefert bewusst
     * einen Platzhalter statt den Klartext.
     */
    fun redact(text: String, extraPatterns: Collection<String> = emptyList()): String = try {
        var out = text
            .replace(URL_REGEX, "<Adresse>")
            .replace(PATH_REGEX, "<Pfad>")
            .replace(IPV4_REGEX, "<Adresse>")
            .replace(EMAIL_REGEX, "<Adresse>")
        for (pattern in extraPatterns) {
            val host = ServerProfileRules.hostOf(pattern)
            // Schranke: zu kurz/punktlos würde Wörter des Klartexts zerlegen
            // („pi“ in „Pixel“) — echte Relay-Hosts tragen einen Punkt.
            if (host.isBlank() || host.length < 5 || !host.contains('.')) continue
            out = out.replace(host, "<Adresse>")
        }
        out
    } catch (_: Throwable) {
        "<Bericht geschwärzt>"
    }

    /**
     * W33-L15: Kennung eines Berichts — Kurzform der Prüfsumme über den
     * Berichtstext (erste 16 Zeichen der SHA-256, Hex). Ein leerer Bericht
     * hat KEINE Kennung (null) und gilt darum nie als neu. Rein, ohne SDK.
     */
    fun reportId(reportText: String?): String? = try {
        if (reportText.isNullOrBlank()) null
        else MessageDigest.getInstance("SHA-256")
            .digest(reportText.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
    } catch (_: Throwable) {
        null
    }

    /**
     * W33-L15: reine Regel für den Start-Hinweis — zeigen nur, wenn ein
     * Bericht vorliegt UND seine Kennung berechenbar ist UND von der
     * zuletzt gezeigten Kennung abweicht (null = noch nie gezeigt).
     */
    fun shouldShowHint(hasReport: Boolean, reportId: String?, shownReportId: String?): Boolean =
        hasReport && reportId != null && reportId != shownReportId

    /**
     * Ablage (Punkt 2): eine einzige Datei im privaten App-Datenbereich —
     * jeder neue Bericht ersetzt den alten (schreiben in temporäre Datei,
     * dann überziehen). Rückgabe false = abgelegt wurde nichts berühmt.
     */
    fun saveReportFile(file: File, text: String): Boolean = try {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun orUnknown(value: String): String = if (value.isBlank()) "?" else value

    private inline fun <T> throwIfPossible(block: () -> T): T? = try {
        block()
    } catch (_: Throwable) {
        null
    }

    private val URL_REGEX = Regex("""\bhttps?://\S+""")
    private val PATH_REGEX = Regex("""\S*/(?:data|storage|system|proc|mnt|sdcard|cache|config|app_\w+|user)[/\w.\-]*""")
    private val IPV4_REGEX = Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")
    private val EMAIL_REGEX = Regex("""\b[\w.\-%+]+@[\w.\-]+\.\w{2,}\b""")
}
