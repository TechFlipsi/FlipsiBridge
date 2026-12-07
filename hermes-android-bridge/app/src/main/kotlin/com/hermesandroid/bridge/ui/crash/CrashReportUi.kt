package com.hermesandroid.bridge.ui.crash

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.hermesandroid.bridge.R
import com.hermesandroid.bridge.crash.CrashReportRules
import com.hermesandroid.bridge.crash.CrashReportStore

/**
 * W33-P7e: Zustand des Absturzbericht-Hinweises und -Dialogs — nach dem
 * Muster der AboutState/About-Zusammensetzung: die MainActivity prüft beim
 * Start (probe) und mountet [CrashReportHost]; der Eintrag im „Über“-Sheet
 * (AboutSheetHost) öffnet denselben Dialog, falls der Hinweis weggeklickt
 * wurde. Der Bericht liegt NUR lokal und geschwärzt vor.
 */
object CrashReportState {

    /** „Die App wurde am … unerwartet beendet“-Hinweis; null = kein Hinweis. */
    var hint: String? by mutableStateOf<String?>(null)
        private set

    /** Geschwärzter Berichttext; null = kein Bericht abgelegt. */
    var reportText: String? by mutableStateOf<String?>(null)
        private set

    /** Vollansicht-Dialog offen (Hinweis-Knopf oder „Über“-Eintrag). */
    var dialogOpen by mutableStateOf(false)
        private set

    private var noneReportText: String = ""

    /**
     * Einmalig in MainActivity.onCreate AUFRUFEN (nach AppLanguage.init, damit
     * der Hinweis in der Nutzereinstell-Sprache erscheint). Erstellt aus der
     * Bericht-Datei den Hinweis mit Datum; ohne Bericht bleibt alles null.
     */
    fun probe(context: Context, hintTemplate: String, noneReportText: String) {
        this.noneReportText = noneReportText
        if (!CrashReportStore.hasReport(context)) return
        val rawReport = CrashReportStore.readReport(context) ?: ""
        // W33-L15: der Hinweis erscheint je Bericht GENAU EINMAL — die
        // Kennung des Berichts wird mit dem Merker „zuletzt gezeigt“
        // verglichen; ein neuer Absturz (andere Kennung) zeigt ihn wieder.
        val reportId = CrashReportRules.reportId(rawReport)
        val date = CrashReportStore.dateLabel(context)
        if (CrashReportRules.shouldShowHint(
                hasReport = true,
                reportId = reportId,
                shownReportId = CrashReportStore.shownReportId(context),
            ) &&
            date != null
        ) {
            hint = String.format(hintTemplate, date)
            // Merker erst ablegen, wenn der Hinweis wirklich gezeigt wird.
            CrashReportStore.markReportShown(context, reportId)
        }
        reportText = CrashReportRules.redact(
            rawReport,
            // Zeig-Pfad: alte Berichte (abgelegt, BEVOR die Adresse als Muster
            // bekannt war) beim Zeigen NACHschwärzen — die Quelle ist dieselbe
            // wie beim Erzeugen (RelayClient: Prefs/Vault).
            CrashReportStore.knownServerAddresses(),
        )
    }

    fun openDialog() {
        dialogOpen = true
    }

    fun dismissDialog() {
        dialogOpen = false
    }

    /** Hinweis weggeklickt — der Bericht bleibt abgelegt („Über“-Eintrag bleibt). */
    fun dismissHint() {
        hint = null
    }

    /** Für den festen „Über“-Eintrag: liegt überhaupt ein Bericht vor? */
    fun hasAny(): Boolean = reportText != null
}

/**
 * Einmalig in MainActivity.setContent gerendert: der Start-Hinweis nach einem
 * Absturz und (darauf) die Vollansicht mit Weiterschicken über das normale
 * Teilen-Menü von Android — der Nutzer wählt selbst, wohin. Muster für das
 * Teilen-Intent: executor/ActionExecutor.kt.
 */
@Composable
fun CrashReportHost() {
    val context = LocalContext.current
    CrashReportState.hint?.let { hint ->
        AlertDialog(
            onDismissRequest = { CrashReportState.dismissHint() },
            title = { Text(stringResource(R.string.crash_hint_title)) },
            text = { Text(hint) },
            confirmButton = {
                TextButton(
                    onClick = {
                        CrashReportState.dismissHint()
                        CrashReportState.openDialog()
                    },
                ) { Text(stringResource(R.string.crash_hint_show)) }
            },
            dismissButton = {
                TextButton(onClick = { CrashReportState.dismissHint() }) {
                    Text(stringResource(R.string.crash_hint_later))
                }
            },
        )
    }
    if (CrashReportState.dialogOpen) {
        AlertDialog(
            onDismissRequest = { CrashReportState.dismissDialog() },
            title = { Text(stringResource(R.string.crash_dialog_title)) },
            text = {
                // Auf dem Bildschirm steht, was der Bericht enthält (Punkt 4).
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        CrashReportState.reportText
                            ?: stringResource(R.string.crash_dialog_none),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        stringResource(R.string.crash_dialog_privacy),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        CrashReportState.reportText?.let { shareReport(context, it) }
                        CrashReportState.dismissDialog()
                    },
                ) { Text(stringResource(R.string.crash_dialog_send)) }
            },
            dismissButton = {
                TextButton(onClick = { CrashReportState.dismissDialog() }) {
                    Text(stringResource(R.string.crash_dialog_close))
                }
            },
        )
    }
}

/** Weiterschicken über das normale Teilen-Menü (Nutzer wählt Ziel selbst). */
private fun shareReport(context: Context, text: String) {
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.crash_report_subject))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, null))
    } catch (_: Throwable) {
        // Teilen-Verband nicht verfügbar — Bericht bleibt lokal abgelegt.
    }
}
