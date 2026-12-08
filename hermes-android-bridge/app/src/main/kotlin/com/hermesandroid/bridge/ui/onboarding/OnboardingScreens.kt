package com.hermesandroid.bridge.ui.onboarding

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.hermesandroid.bridge.BuildConfig
import com.hermesandroid.bridge.R
import com.hermesandroid.bridge.auth.PairingManager
import com.hermesandroid.bridge.client.PairingHandshakePolicy
import com.hermesandroid.bridge.client.RelayClient
import com.hermesandroid.bridge.i18n.AppLanguage
import com.hermesandroid.bridge.legal.AgbAcceptanceRules
import com.hermesandroid.bridge.server.ServerProfiles
import com.hermesandroid.bridge.server.ServerProfileRules
import com.hermesandroid.bridge.ui.BridgeStatus
import com.hermesandroid.bridge.ui.FlipsiColors
import com.hermesandroid.bridge.ui.FlipsiType
import com.hermesandroid.bridge.ui.rules.LocalWindowSizeClass
import com.hermesandroid.bridge.ui.rules.WindowFoldRules
import com.hermesandroid.bridge.ui.settings.DeviceRules

/**
 * Welle 4 / App-Lane D — Onboarding-Assistent ERSTSTART; Welle 13 (P3/P4/P7)
 * auf die 6-Schritt-Reihenfolge erweitert (Besitzer-Abnahme 11.11.2026).
 *
 * SCHRITTREIHENFOLGE (UX-Begründung je Position — Fixplan P3/P4/P7 + qa-
 * Checkliste B/C/H):
 *
 *  0 SPRACHE        — ERSTER Schritt (Checkliste B: „Sprachauswahl = erster
 *                     Schritt, vor allem anderen“). DE/EN-Tiles setzen
 *                     [AppLanguage] — der AppLanguageGate (MainActivity)
 *                     re-wrappt den GESAMTEN Baum live, ohne Activity-
 *                     Recreate: alle Screens wechseln sofort die Sprache.
 *  1 RECHTLICHES    — Accept-Gate VOR der Kopplung, weil die Kopplung die
 *                     erste Datenübermittlung ist (Checkliste C: „Keine
 *                     Datenabfragen vor dem Rechtliches-Accept“). Impressum/
 *                     Datenschutz/Nutzung ausklappbar (legal_*-Keys, dieselbe
 *                     Quelle wie das About-Sheet). PH8-T6 (W22, Lane E):
 *                     Buttons „Akzeptieren“/„Ablehnen“ — Akzeptieren
 *                     persistiert SOFORT ([OnboardingLegalPrefs],
 *                     key «legal_accepted_v1») und schaltet weiter; Ablehnen
 *                     zeigt einen klaren Hinweis-Dialog und beendet die App
 *                     sauber (finishAffinity, [AgbAcceptanceRules]). Der
 *                     Fail-Safe ([AgbAcceptanceRules.mustAsk]): bereits
 *                     akzeptiertes Flag ODER bestehender Verlauf/Kopplung
 *                     (Upgrade-Installationen) → Schritt im Lese-Modus mit
 *                     „Weiter“ — die Frage kommt NIRGENDS wiederkehrend.
 *                     Entschluss (PH8-T6): der Schritt ist der EINGEBETTETE
 *                     Akzeptanz-Schritt (kein separater VOR-Schritt vor dem
 *                     Wizard — der Wizard existiert seit Welle 13 mit diesem
 *                     Schritt; ein Vorgänger wäre ein Doppel).
 *  2 RELAY_URL      — Kopplung Teil 1 (Adresse, NSC-Pin-Validierung via
 *                     [OnboardingRules]).
 *  3 BRIDGE_CODE    — Kopplung Teil 2 (Code, Fehlerhilfe 401/429/Timeout;
 *                     Automatik-Sprung zu FINGERPRINT bei CONNECTED).
 *  4 FINGERPRINT    — E2E-Bestätigung (Knopf nur mit stehender Session,
 *                     W4-FIX-JAG2 S8).
 *  5 GERAETENAME    — W23-9 (W23-9, TEIL b): FREIWILLIGE Geräte-Namen-
 *                     Abfrage NACH der ersten Kopplung (die Kopplung steht
 *                     spätestens bei FINGERPRINT). Vorschlagsfeld LEER +
 *                     „Überspringen“-Skip — NICHT blockierend: übersprungen
 *                     wird kein Frame gesendet (Anzeige fällt generisch auf
 *                     „Gerät N“ zurück); gespeichert sendet das
 *                     pairing.device_alias-Frame (VERTRAGS-KORREKTUR:
 *                     request_id-Handle = PRIMARY-Ziel, Maske nur Info —
 *                     DeviceRules.ownAliasTarget). Ohne eindeutige eigene
 *                     Kachel wird NICHT gesendet (never-wrong, fail-soft).
 *  6 BERECHTIGUNGEN — optionale Feature-Rechte (je Zeile Zweck + Status +
 *                     Sprung in die Systemeinstellungen, Checkliste D) und
 *                     „Fertigstellen“ = completeOnboarding + onComplete.
 *                     Bewusst LETZT: alle Rechte sind freiwillig, die App ist
 *                     ohne jedes Recht vollständig koppelbar (Degradation statt
 *                     Zwang — niemand soll Rechte erteilen müssen, um die
 *                     Kopplung überhaupt zu Ende zu bringen).
 *
 * DRY-Pflicht eingelöst: die Wizard-Schale nutzt die BESTEHENDE Kopplungs-
 * logik — der getippte Code wird in die PairingManager-SSOT übernommen
 * (adoptActiveCode über RelayClient.connect), URL+Code landen im Profil-Store
 * (ServerProfiles, den A7 weiterverwaltet), verbindet wird über RelayClient
 * (SSOT-Lese-Pfad doConnect, FGS-Kette unverändert). Keine Zweit-Implementierung
 * von Code-Generierung/Validierung.
 *
 * Komposition-Schranke: MainActivity komponiert diesen Wizard statt
 * BridgeScreen, solange ServerProfiles.onboardingDone=false (Er-Start-Detect:
 * kein Paarung → Onboarding-Screen). Der „Fertigstellen“-Knopf (Schritt 5)
 * ruft onComplete → Flag → App mit initialRoute=2 = direkt im Chat.
 *
 * W15 (Fixliste 8): „Setup überspringen“ ruft den EIGENEN [onSkip]-
 * Callback (nicht onComplete) → die App startet IMMER auf dem STATUS-
 * DASHBOARD (Route 0), nie im Chat. Nur der Wizard-Abschluss (Fingerprint-
 * Bestätigung + „Fertigstellen“) geht wie gehabt direkt in den Chat.
 *
 * REDUCED-PASS-FASER: der Code läuft in beiden Eingaben-Kontexten (Wizard +
 * Profil-Dialog) über [PassCodeField] — verborgen, mit Einblenden-Schalter.
 *
 * DRILL-ACKER (Emulator, `pm clear` zuerst):
 *  1. Kaltstart nach pm clear → Wizard bei Schritt 0 SPRACHE (kein anderer
 *     Screen davor).
 *  2. EN-Tile → kompletter Wizard sofort englisch (Live-Rewrap, kein
 *     Flash/Recreate); DE-Tile → zurück.
 *  3. Rechtliches (PH8-T6): ohne Accept nur „Ablehnen“/„Überspringen“ —
 *     „Akzeptieren“ persistiert sofort (Prefs legal_accepted_v1) und schaltet
 *     weiter; Neustart/Resume nach Accept zeigt den Schritt im Lese-Modus
 *     („Weiter“, keine erneute Frage). „Ablehnen“ → Hinweis-Dialog → Beenden
 *     = finishAffinity (App endet sauber). Upgrade-Verband (Profil/Kopplung
 *     vorhanden) → Lese-Modus statt Gate (Fail-Safe).
 *  4. Richtiger Code → CONNECTED → Sprung auf FINGERPRINT automatisch
 *     (logcat: `WebSocket connected` → Phase CONNECTED).
 *  5. Falscher Code → 401×3 → Phase PAIRING_BROKEN → rote Karte „Code ist
 *     falsch (401)“ (logcat: `Kopplungscode abgelehnt (HTTP 401)`).
 *  6. Fingerprint „Bestätigen“ → Schritt BERECHTIGUNGEN (NICHT direkt Chat).
 *  7. Berechtigungs-Zeilen zeigen Erteilt/Nicht erteilt korrekt; „System-
 *     einstellungen“-Knopf öffnet die App-Details; zurück im Wizard →
 *     Status neu bewertet (configVersion-Bump aus onResume).
 *  8. „Fertigstellen“ → sofort Chat (Route 2), kein Home-Stopp.
 *  9. Kaltstart nach Kopplung → App direkt, KEIN Wizard (Upgrade/Migration
 *     ebenso: bestehende Kopplung → kein Wizard, Profil #1 angelegt).
 */
enum class OnboardingSignal { NONE, WAITING, AUTH_STOPPED, FAILED, CONNECTED }

enum class OnboardingHelpKind { CODE_REJECTED, PASSWORD_REQUIRED, RELAY_BLOCKED, UNREACHABLE }

/**
 * Welle 13 (P7) — Rechtliches-Accept-Merker. Persistiert im gemeinsamen
 * Prefs-Haus („hermes_bridge_prefs“, dasselbe wie AppLanguage/Termux-Revival)
 * unter dem Key „legal_accepted_v1“ — bewusst versioniert: Ändern sich die
 * Dokumente wesentlich, setzt die nächste Welle einen v2-Key und das Gate
 * fragt erneut. Kein eigener Thread/Apparat: apply() reicht, der Wert wird
 * nur beim Wizard-Betreten gelesen.
 *
 * PH8-T6 (W22, Lane E): der Key bleibt UNVERÄNDERT weitergenutzt (einmal
 * akzeptiert = nie wiederkehrend; das Flag wird nie zurückgesetzt) — die
 * Gate-Entscheidung (ask vs. Lese-Modus, Upgrade-Fail-Safe) zog als reine
 * JVM-Regeln in [AgbAcceptanceRules] (legal/AgbAcceptanceRules.kt).
 */
object OnboardingLegalPrefs {

    private const val PREFS_NAME = "hermes_bridge_prefs"
    private const val KEY = "legal_accepted_v1"

    fun isAccepted(context: Context): Boolean = runCatching {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)
    }.getOrDefault(false)

    fun accept(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, true).apply()
        }
    }
}

/** Reine Regeln (JVM-testbar): Fehler-Taxonomie + Feldeingabe-Rechte. */
object OnboardingRules {

    /** 401/403 → Code falsch; 429 → Relay-Sperre; sonst → Timeout/Netz. */
    fun helpFor(signal: OnboardingSignal, lastHttpCode: Int): OnboardingHelpKind? =
        when (signal) {
            OnboardingSignal.NONE, OnboardingSignal.WAITING, OnboardingSignal.CONNECTED -> null
            OnboardingSignal.AUTH_STOPPED -> OnboardingHelpKind.CODE_REJECTED
            OnboardingSignal.FAILED -> when {
                lastHttpCode == 401 || lastHttpCode == 403 -> OnboardingHelpKind.CODE_REJECTED
                lastHttpCode == 429 -> OnboardingHelpKind.RELAY_BLOCKED
                else -> OnboardingHelpKind.UNREACHABLE
            }
        }

    /** URL-Feld: nichtleer + Host erkennbar + Transport-Verband (S1). */
    fun relayUrlProblem(input: String, debugBuild: Boolean): Boolean {
        val t = input.trim().trimEnd('/')
        if (t.isBlank() || ServerProfileRules.hostOf(t).isBlank()) return true
        // W4-FIX-JAG2 (S1): dashboard.lan als Relay-URL umging den NSC-Pin
        // (Klartext-WS mit dem Bearer-Kopplungscode). Die Validierung spiegelt
        // jetzt die Plattform-Wahrheit: https für Nicht-Ausnahme-Hosts,
        // Klartext nur dashboard.lan im Dev-Kontext ([debugBuild]).
        return !ServerProfileRules.relayUrlValidForConnect(t, debugBuild)
    }

    /** Code-Feld: nichtleer (Form wird vom Relay bewertet, nicht hier geraten). */
    fun codeProblem(input: String): Boolean = input.trim().isBlank()

    /** Automatik-Sprung Code→Fingerprint nur von der Code-Eingabe (Schritt 3). */
    fun advancesOnConnected(stepIndex: Int): Boolean = stepIndex == OnboardingStep.BRIDGE_CODE.ordinal
}

/**
 * Schritt-Maschine des Assistenten (Welle 13: 6 Schritte, Reihenfolge siehe
 * File-KDoc oben — die Ordinals sind bewusst Vertrag: OnboardingRulesTest
 * pinnt sie fest).
 */
enum class OnboardingStep { SPRACHE, RECHTLICHES, RELAY_URL, BRIDGE_CODE, FINGERPRINT, GERAETENAME, BERECHTIGUNGEN }

/**
 * Berechtigungs-Katalog des Onboarding-Schritts 5 (Welle 13, P4): je Recht
 * ein Zweck-Text (Checkliste D). Nur LAUFZEIT-Rechte — Sonderrechte ohne
 * Dialog (Overlay, MANAGE_EXTERNAL_STORAGE, Akku) bleiben bewusst draußen:
 * Für die gibt es keinen System-Dialog am Wizard-Pfad, sie leben in den
 * Einstellungen (P4-Settings-Verband derselben Welle).
 */
private data class OnbPermissionInfo(
    val permission: String,
    val titleRes: Int,
    val purposeRes: Int,
)

private val ONB_PERMISSIONS = listOf(
    OnbPermissionInfo(
        Manifest.permission.RECORD_AUDIO,
        R.string.onb_perm_title_mic,
        R.string.onb_perm_purpose_mic,
    ),
    OnbPermissionInfo(
        Manifest.permission.POST_NOTIFICATIONS,
        R.string.onb_perm_title_notifications,
        R.string.onb_perm_purpose_notifications,
    ),
    OnbPermissionInfo(
        Manifest.permission.CAMERA,
        R.string.onb_perm_title_camera,
        R.string.onb_perm_purpose_camera,
    ),
    OnbPermissionInfo(
        Manifest.permission.ACCESS_FINE_LOCATION,
        R.string.onb_perm_title_location,
        R.string.onb_perm_purpose_location,
    ),
    OnbPermissionInfo(
        Manifest.permission.READ_CONTACTS,
        R.string.onb_perm_title_contacts,
        R.string.onb_perm_purpose_contacts,
    ),
)

/**
 * Wizard-Haupt-Composable — 6 Steps als einfache Int-Index-Maschine
 * (rememberSaveable überlebt Rotation/Prozess-Restore).
 */
@Composable
fun OnboardingScreens(
    onComplete: () -> Unit,
    // W15 (Fixliste 8): „Setup überspringen“ — eigener Callback; der
    // Aufrufer startet danach auf dem Dashboard (Route 0), nie im Chat.
    onSkip: () -> Unit = onComplete,
) {
    val context = LocalContext.current
    val status by BridgeStatus.state.collectAsState()
    val e2eSessions by RelayClient.e2eSessions.collectAsState()
    // W13-P2: Prekey-Fehlerzeile des Relays (null = keiner) — im Fingerprint-
    // Schritt STATT der stillen Warte-Box, wenn nach allen Retries kein
    // Agent-Prekey geliefert wird (Jäger-Befund 12.11.26).
    val prekeyError by RelayClient.prekeyError.collectAsState()
    var step by rememberSaveable { mutableStateOf(OnboardingStep.SPRACHE.ordinal) }
    var urlText by rememberSaveable { mutableStateOf("") }
    var codeText by rememberSaveable { mutableStateOf("") }
    var urlError by remember { mutableStateOf(false) }
    var codeError by remember { mutableStateOf(false) }
    // W17-F2: Kopplungs-Passwort des Wizards — erscheint NUR, wenn das Relay
    // den Connect mit 403 password-required/-invalid abgewiesen hat (Merker
    // = RelayClient.pairingPasswordNeeded). Sauber-Feld: sonst bleibt der
    // Schritt reiner Code-Eintrag.
    var pwText by rememberSaveable { mutableStateOf("") }
    // W23-9 (TEIL b): Geräte-Namens-Abfrage des Wizards — Vorschlagsfeld LEER
    // (kein generisches „Gerät N“ vorgetippt), Skip bleibt freigegeben.
    var nameText by rememberSaveable { mutableStateOf("") }
    // PH8-T6 (W22): der Accept-Zustand lebt NICHT mehr als Checkbox-State im
    // Composable — „Akzeptieren“ persistiert direkt ([OnboardingLegalPrefs]),
    // das Gate entscheidet je Schritt-Eintritt über [AgbAcceptanceRules].

    // Rücksprung je Wizard-Stufe (Abbrechen ab Schritt 1 = zurück, nie raus).
    BackHandler(enabled = step > OnboardingStep.SPRACHE.ordinal) { step = step - 1 }

    val signal: OnboardingSignal = when (val s = status) {
        is BridgeStatus.ConnectionState.CONNECTED -> OnboardingSignal.CONNECTED
        is BridgeStatus.ConnectionState.CONNECTING, is BridgeStatus.ConnectionState.RECONNECTING ->
            OnboardingSignal.WAITING
        is BridgeStatus.ConnectionState.PAIRING_BROKEN -> OnboardingSignal.AUTH_STOPPED
        is BridgeStatus.ConnectionState.FAILED -> OnboardingSignal.FAILED
        is BridgeStatus.ConnectionState.IDLE -> OnboardingSignal.NONE
    }

    // Automatik-Sprung: Connect steht (Schritt-3-Verband) → Fingerprint-Karte.
    LaunchedEffect(signal, step) {
        if (signal == OnboardingSignal.CONNECTED && OnboardingRules.advancesOnConnected(step)) {
            step = OnboardingStep.FINGERPRINT.ordinal
        }
    }

    fun connectCodeEntry() {
        if (OnboardingRules.codeProblem(codeText)) {
            codeError = true
            return
        }
        codeError = false
        // Wizard = neue Schale BESTEHENDER Logik: Profil upsert (URL+Code je
        // Vault) + bewusstes connect — SSOT folgt dem Profil automatisch.
        val p = ServerProfiles.upsertFromOnboarding(urlText, codeText.trim())
        ServerProfiles.connectViaProfile(context, p.id)
    }

    // W24b (Tablet-Befund 30.11.2026): der Wizard blieb in der Tablet-Welle
    // unbekappt — die fillMaxWidth-Knöpfe zogen auf die volle Tablet-Breite.
    // Gleiche Lane-C-Faltung wie Settings/Cron (EINE Breiten-Fibel): EIN
    // Content-Cap je EXPANDED über [WindowFoldRules.onboardingContentCapDp],
    // kompakt/medium (und fail-soft null) = offene Breite = Bestand exakt.
    // Die Steps bleiben einspaltig — Setup ist EINE lineare Bahn.
    val fold = LocalWindowSizeClass.current?.let {
        WindowFoldRules.compose(it.widthSizeClass, it.heightSizeClass)
    }
    val contentCapDp = fold?.let { WindowFoldRules.onboardingContentCapDp(it) }
    // W28 (Lane G, Jäger-F4 (MITTEL)): Inset-Schutz des Wizards — die
    // Vollbild-Fläche saß direkt am Fenster (kein Scaffold, keine
    // Leiste): auf Android 15+ (erzwungenes edge-to-edge) lag der
    // Titel UNTER dem Clock-Band, die Schritt-Knöpfe in der Gesture-
    // Säule. systemBarsPadding rückt Status-Zeile + Säule frei
    // (github-34: Insets ≡ 0 dp → 0-dp-Delta, Optik unverändert).
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(FlipsiColors.Void)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (contentCapDp != null) {
                        Modifier.widthIn(max = contentCapDp.dp)
                    } else {
                        Modifier
                    },
                )
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.onb_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            when (step) {
                // ── Schritt 0: SPRACHE (Welle 13, P3 — vor allem anderen) ────────
                OnboardingStep.SPRACHE.ordinal -> {
                    Text(
                        stringResource(R.string.onb_lang_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_lang_text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    // Live-Wert aus dem i18n-SSOT: AppLanguage.current ist eine
                    // Compose-State — set() re-wrappt den Baum sofort (kein
                    // Recreate), die Zeilen darunter lesen NEU, inkl. dieser.
                    val lang = AppLanguage.current.value
                    // W34: eine Kachel je Sprache, Sprachname in eigener Schreibweise
                    // (er wechselt nicht mit der Oberflächensprache), zwei je Zeile.
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppLanguage.SPRACHEN.chunked(2).forEach { zeile ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                zeile.forEach { tag ->
                                    OnbLanguageTile(
                                        label = stringResource(AppLanguage.labelRes(tag)),
                                        selected = lang == tag,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        AppLanguage.set(context, tag)
                                    }
                                }
                            }
                        }
                    }
                    TextButton(
                        onClick = { AppLanguage.set(context, AppLanguage.SYSTEM) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(R.string.onb_lang_system),
                            color = FlipsiColors.TextSecondary,
                        )
                    }
                    WizardButton(
                        label = stringResource(R.string.onb_next),
                        enabled = true,
                    ) {
                        step = OnboardingStep.RECHTLICHES.ordinal
                    }
                }

                // ── Schritt 1: RECHTLICHES (Welle 13, P7 — Accept-Gate) ──────────
                // PH8-T6 (W22, Lane E): EIN Gate-Knoten, zwei Modi.
                //  - GATE (echter Erststart: Flag nie gesetzt UND kein Verlauf/
                //    Kopplung): drei legal_*-Karten + Buttons „Akzeptieren“/
                //    „Ablehnen“ — Akzeptieren persistiert SOFORT (P7-Verband) und
                //    geht weiter; Ablehnen öffnet den klaren Hinweis-Dialog,
                //    Bestätigen beendet die App sauber (finishAffinity).
                //  - Lese-Modus (Flag akzeptiert ODER Fail-Safe-Verband, z. B.
                //    Upgrade oder Resume nach Akzeptieren): dieselben Karten +
                //    „Weiter“ — die Zustimmung wird NICHT erneut eingefordert
                //    („nie wiederkehrend“; [AgbAcceptanceRules.mustAsk] ist die
                //    eine Entschcheidungsstelle, JVM-getestet).
                OnboardingStep.RECHTLICHES.ordinal -> {
                    Text(
                        stringResource(R.string.onb_step_header_legal),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_legal),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    OnbLegalExpander(
                        title = stringResource(R.string.legal_imprint_title),
                        text = stringResource(R.string.legal_imprint_body),
                    )
                    OnbLegalExpander(
                        title = stringResource(R.string.legal_privacy_title),
                        text = stringResource(R.string.legal_privacy_body),
                    )
                    OnbLegalExpander(
                        title = stringResource(R.string.legal_terms_title),
                        text = stringResource(R.string.legal_terms_body),
                    )
                    // ORIGINAL Activity über den AppLanguageGate-Verband (der
                    // wrapped Context ist kein Activity-Context) — für das
                    // saubere Beenden bei „Ablehnen“. Compose-Zeit-Read, KEIN
                    // Click-Zeit-Read (CompositionLocal-Pflicht).
                    val activity = AppLanguage.LocalAppActivity.current
                    // mustAsk-Reads (Prefs/Profiles/Relay/Pairing) ein Mal je Step-
                    // Eintritt cachen — remember hält die Entscheidung stabil über
                    // Recompositions (funktional identisch: je Step-Eintritt neu).
                    val mustAsk = remember {
                        AgbAcceptanceRules.mustAsk(
                            storedFlag = OnboardingLegalPrefs.isAccepted(context),
                            hasProfiles = ServerProfiles.profiles.value.isNotEmpty(),
                            hasLegacyPairing = AgbAcceptanceRules.hasLegacyPairing(
                                RelayClient.serverUrl,
                                PairingManager.getCode(),
                            ),
                        )
                    }
                    if (mustAsk) {
                        var declineDialogOpen by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedButton(
                                onClick = { declineDialogOpen = true },
                                // Touch-Ziel ≥48dp (QA-Klasse), Wichtung: die
                                // Ablehnen-Fläche ist sichtbar, aber sekundär.
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) {
                                Text(stringResource(R.string.agb_decline_btn))
                            }
                            Button(
                                onClick = {
                                    // Persist SOFORT (P7-Verband: ein Absturz nach
                                    // dem Tipp verliert die Einlösung nicht) —
                                    // dann weiter zur Kopplung.
                                    OnboardingLegalPrefs.accept(context)
                                    step = OnboardingStep.RELAY_URL.ordinal
                                },
                                modifier = Modifier.weight(1f).height(48.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FlipsiColors.Ember,
                                    contentColor = FlipsiColors.OnEmber,
                                ),
                            ) {
                                Text(
                                    stringResource(R.string.agb_accept_btn),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        if (declineDialogOpen) {
                            AlertDialog(
                                onDismissRequest = { declineDialogOpen = false },
                                title = {
                                    Text(
                                        stringResource(R.string.agb_decline_title),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                },
                                text = {
                                    Text(
                                        stringResource(R.string.agb_decline_text),
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                },
                                confirmButton = {
                                    TextButton(
                                        onClick = {
                                            declineDialogOpen = false
                                            // AgbAcceptanceRules.declineEndsApp:
                                            // sauber beenden — alle Activities der
                                            // Task-Wurzel mit finishAffinity; ohne
                                            // Activity-Verband (nie im MainActivity-
                                            // Pfad) bleibt der Wizard offen statt
                                            // stillen Crash zu riskieren.
                                            activity?.let { a ->
                                                runCatching { a.finishAffinity() }
                                            }
                                        },
                                    ) {
                                        Text(
                                            stringResource(R.string.agb_decline_exit),
                                            color = FlipsiColors.SignalRedText,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { declineDialogOpen = false }) {
                                        Text(stringResource(R.string.agb_decline_stay))
                                    }
                                },
                            )
                        }
                    } else {
                        // Lese-Modus (bereits akzeptiert oder Upgrade-Fail-Safe).
                        WizardButton(
                            label = stringResource(R.string.onb_next),
                            enabled = true,
                        ) {
                            step = OnboardingStep.RELAY_URL.ordinal
                        }
                    }
                }

                OnboardingStep.RELAY_URL.ordinal -> {
                    Text(
                        stringResource(R.string.onb_step_header_url),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_url),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    OutlinedTextField(
                        value = urlText,
                        onValueChange = {
                            urlText = it
                            urlError = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = urlError,
                        label = { Text(stringResource(R.string.onb_url_label)) },
                        placeholder = { Text(stringResource(R.string.onb_url_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    if (urlError) {
                        Text(
                            stringResource(R.string.onb_url_blank_error),
                            style = MaterialTheme.typography.labelMedium,
                            color = FlipsiColors.SignalRedText,
                        )
                    }
                    WizardButton(
                        label = stringResource(R.string.onb_next),
                        enabled = true,
                    ) {
                        if (OnboardingRules.relayUrlProblem(urlText, BuildConfig.DEBUG)) {
                            urlError = true
                        } else {
                            urlText = urlText.trim().trimEnd('/')
                            urlError = false
                            step = OnboardingStep.BRIDGE_CODE.ordinal
                        }
                    }
                }

                OnboardingStep.BRIDGE_CODE.ordinal -> {
                    Text(
                        stringResource(R.string.onb_step_header_code),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_code),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    PassCodeField(
                        value = codeText,
                        onValueChange = {
                            codeText = it
                            codeError = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (codeError) {
                        Text(
                            stringResource(R.string.onb_code_blank_error),
                            style = MaterialTheme.typography.labelMedium,
                            color = FlipsiColors.SignalRedText,
                        )
                    }
                    // W17-F2: Passwortfeld NUR, wenn das Relay Code UND Passwort
                    // verlangt (403-Abweisung am Kopplungs-Handshake). Speichern
                    // geht in den Profil-Vault; der Connect trägt es als Header.
                    val pwNeeded by RelayClient.pairingPasswordNeeded.collectAsState()
                    if (pwNeeded) {
                        PassCodeField(
                            value = pwText,
                            onValueChange = { pwText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = stringResource(R.string.onb_pw_label),
                        )
                        Text(
                            stringResource(R.string.onb_pw_needed_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = FlipsiColors.TextSecondary,
                        )
                    }
                    val waiting = signal == OnboardingSignal.WAITING
                    val connected = signal == OnboardingSignal.CONNECTED
                    val helpKind = if (pwNeeded) {
                        // Passwort-Tor ≠ Code falsch: statt der 401-Hilfe („Code
                        // ist falsch“) DIESE Hilfe (der Code war korrekt).
                        OnboardingHelpKind.PASSWORD_REQUIRED
                    } else {
                        OnboardingRules.helpFor(signal, RelayClient.lastFailureHttpCode)
                    }
                    WizardButton(
                        label = stringResource(R.string.onb_connect),
                        enabled = !waiting && !connected,
                    ) {
                        if (pwNeeded
                            && pwText.isNotBlank()
                            && PairingHandshakePolicy.passwordAllowed(pwText)) {
                            // Profil upsert (URL+Code je Vault), Passwort in den
                            // JE-Profil-Vault, dann bewusstes connect (Bearer-Code
                            // + X-Pairing-Password im Handshake).
                            val p = ServerProfiles.upsertFromOnboarding(urlText, codeText.trim())
                            ServerProfiles.writePassword(p.id, pwText)
                            ServerProfiles.connectViaProfile(context, p.id)
                        } else {
                            connectCodeEntry()
                        }
                    }
                    if (waiting || connected) {
                        OnboardingInfoBox(stringResource(R.string.onb_connecting))
                    }
                    // Fehlerhilfe je Schritt (401 / Passwort-Tor / Timeout / Netz / Sperre).
                    when (helpKind) {
                        OnboardingHelpKind.CODE_REJECTED -> OnboardingHelpCard(
                            title = stringResource(R.string.onb_help_code_title),
                            text = stringResource(R.string.onb_help_code_text),
                        )
                        OnboardingHelpKind.PASSWORD_REQUIRED -> OnboardingHelpCard(
                            title = stringResource(R.string.onb_pw_needed_title),
                            text = stringResource(R.string.onb_pw_needed_text),
                        )
                        OnboardingHelpKind.UNREACHABLE -> OnboardingHelpCard(
                            title = stringResource(R.string.onb_help_unreachable_title),
                            text = stringResource(R.string.onb_help_unreachable_text),
                        )
                        OnboardingHelpKind.RELAY_BLOCKED -> OnboardingHelpCard(
                            title = stringResource(R.string.onb_help_blocked_title),
                            text = stringResource(R.string.onb_help_blocked_text),
                        )
                        null -> {}
                    }
                }

                OnboardingStep.FINGERPRINT.ordinal -> {
                    val session = e2eSessions.values.firstOrNull()
                    Text(
                        stringResource(R.string.onb_step_header_fp),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_fp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    Card(
                        colors = CardDefaults.cardColors(containerColor = FlipsiColors.Panel),
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            session?.let { s ->
                                Text(
                                    stringResource(R.string.onb_fp_phone_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = FlipsiColors.TextSecondary,
                                )
                                Text(s.fingerprintDisplay, style = FlipsiType.Code)
                                Text(
                                    stringResource(R.string.onb_fp_agent_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = FlipsiColors.TextSecondary,
                                )
                                Text(s.agentFingerprintDisplay, style = FlipsiType.Code)
                            }
                            if (session == null) {
                                // W13-P2 (Jäger-Befund): leeres spk_pub vom Relay NIE
                                // mehr still in der Warte-Box versinken — nach
                                // aufgebrauchtem Retry-Budget steht hier eine klare
                                // Fehlerzeile mit Handlungshinweis.
                                val prekeyText = prekeyError
                                if (prekeyText != null) {
                                    OnboardingHelpCard(
                                        title = stringResource(R.string.onb_help_prekey_title),
                                        text = prekeyText,
                                    )
                                } else {
                                    OnboardingInfoBox(stringResource(R.string.onb_fp_waiting))
                                }
                            }
                        }
                    }
                    OnboardingInfoBox(stringResource(R.string.onb_fp_hint))
                    WizardButton(
                        label = stringResource(R.string.onb_confirm),
                        // W4-FIX-JAG2 (S8): Bestätigen nur MIT bestehender E2E-
                        // Session — davor war der Knopf immer enabled und der
                        // Nutzer konnte den Abgleich ohne gelieferten Fingerprint
                        // „bestätigen“. Gate: session != null = beide
                        // Fingerprints liegen vor, der Nutzer kann abgleichen; ohne
                        // Session bleibt der Knopf deaktiviert (Warten-Box leitet).
                        // Rotation-bewusst KEIN extra saveable — session kommt ohnehin
                        // aus dem RelayClient-StateFlow.
                        // Welle 13: der Knopf schließt NICHT mehr den Erststart ab,
                        // sondern führt zum Schritt BERECHTIGUNGEN — komplettiert
                        // wird erst „Fertigstellen“ am letzten Schritt.
                        enabled = session != null,
                    ) {
                        // W23-9 (TEIL b): nach der E2E-Bestätigung die FREIWILLIGE
                        // Geräte-Namens-Abfrage (nicht blockierend, mit Skip).
                        step = OnboardingStep.GERAETENAME.ordinal
                    }
                }

                // ── Schritt 5: GERAETENAME (W23-9, TEIL b) — freiwillig ──────────
                // NACH der ersten Kopplung (Fingerprint steht) fragt der Wizard
                // NICHT-blockierend nach einem Geräte-Namen: Vorschlagsfeld LEER,
                // Skip-Button bleibt immer wirksam, „Speichern“ sendet das
                // pairing.device_alias-Frame (VERTRAGS-KORREKTUR: request_id-
                // Handle der EIGENEN relay.state-Kachel als PRIMARY-Ziel, Maske
                // nur Info). Ohne eindeutige eigene Kachel wird BEWUSST nicht
                // gesendet (never-wrong; fail-soft) — der Name lässt sich später
                // in Einstellungen › Geräte setzen; fehlgeschlagener WS-Send ist
                // ebenfalls fail-soft (kein Block, kein Loop).
                OnboardingStep.GERAETENAME.ordinal -> {
                    Text(
                        stringResource(R.string.onb_step_header_name),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    OutlinedTextField(
                        value = nameText,
                        onValueChange = { nameText = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.device_alias_label)) }, // reuse
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = { step = OnboardingStep.BERECHTIGUNGEN.ordinal },
                            // Touch-Ziel ≥48dp (QA-Klasse); Skip = nicht blockierend.
                            modifier = Modifier.weight(1f).height(48.dp),
                        ) {
                            Text(stringResource(R.string.onb_device_name_skip))
                        }
                        Button(
                            onClick = {
                                // Senden best-effort (fire-and-forget); die
                                // Antwort-Kette (device_alias_ok) läuft wie in
                                // Einstellungen über die Zustands-Flows — der
                                // Wizard wartet NICHT (nicht blockierend, kein
                                // Loop) und lässt den Schritt sauber hinter sich.
                                val target = DeviceRules.ownAliasTarget(
                                    RelayClient.devices.value,
                                    PairingManager.deviceId(),
                                )
                                if (target != null) {
                                    RelayClient.sendDeviceAlias(
                                        target.requestId,
                                        nameText,
                                        target.deviceIdMasked,
                                    )
                                }
                                step = OnboardingStep.BERECHTIGUNGEN.ordinal
                            },
                            enabled = nameText.isNotBlank(),
                            modifier = Modifier.weight(1f).height(48.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlipsiColors.Ember,
                                contentColor = FlipsiColors.OnEmber,
                            ),
                        ) {
                            Text(stringResource(R.string.device_alias_save)) // reuse
                        }
                    }
                }

                // ── Schritt 6: BERECHTIGUNGEN (Welle 13, P4) + Fertigstellen ─────
                OnboardingStep.BERECHTIGUNGEN.ordinal -> {
                    Text(
                        stringResource(R.string.onb_step_header_perm),
                        style = MaterialTheme.typography.labelLarge,
                        color = FlipsiColors.SignalAmber,
                    )
                    Text(
                        stringResource(R.string.onb_step_text_perm),
                        style = MaterialTheme.typography.bodyMedium,
                        color = FlipsiColors.TextSecondary,
                    )
                    ONB_PERMISSIONS.forEach { info ->
                        OnbPermissionRow(info)
                    }
                    WizardButton(
                        label = stringResource(R.string.onb_finish),
                        enabled = true,
                    ) {
                        // Erststart-Flag (A6-Verband): ab hier NIE wieder Wizard,
                        // außer alle Profile werden gelöscht (Er-Start-Detect).
                        // Welle 13: Abschluss bewusst hier (nicht mehr am Finger-
                        // print) — der Nutzer hat die Rechte-Zeilen gesehen, bevor
                        // die App zum Chat entlässt.
                        ServerProfiles.completeOnboarding()
                        onComplete()
                    }
                }
            }
            // Welle 12b: „Überspringen auf Wunsch" — der Assistent ist in
            // JEDEM Schritt abortierbar; die Entscheidung wird dauerhaft gemerkt
            // (kein Zwang-Neustart beim nächsten Kaltstart) und lässt sich über
            // die Server-Liste (Resume-Karte) rückgängig machen.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (step > OnboardingStep.SPRACHE.ordinal) {
                    TextButton(onClick = { step = step - 1 }) {
                        Text(stringResource(R.string.onb_back))
                    }
                } else {
                    Spacer(Modifier.size(1.dp))
                }
                TextButton(onClick = {
                    ServerProfiles.skipOnboarding()
                    // W15 (Fixliste 8): Skip ≠ Abschluss — der EIGENE onSkip-
                    // Callback startet auf dem STATUS-DASHBOARD (Route 0), nie
                    // im Chat; nur der Wizard-Abschluss geht über onComplete.
                    onSkip()
                }) {
                    Text(
                        stringResource(R.string.onb_skip),
                        color = FlipsiColors.TextSecondary,
                    )
                }
            }
        }
    }
}

/**
 * Welle 13 (P3) — DE/EN-Tile des Sprachschritts. Zustand nie nur über Farbe:
 * selektiert = Ember-Rand + EmberDim-Fläche (der Titel selbst bleibt
 * sprachneutral „Deutsch“/„English“ — kein Nutzer soll die eigene Sprache
 * übersetzt zurücklesen).
 */
@Composable
private fun OnbLanguageTile(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (selected) FlipsiColors.EmberDim else FlipsiColors.Panel,
        ),
        shape = MaterialTheme.shapes.large,
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.border(2.dp, FlipsiColors.Ember, MaterialTheme.shapes.large)
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onClick),
    ) {
        Box(
            // W15c-Folgefehler (Tablet-Befund 30.11.2026): heightIn(min) an
            // der Card + fillMaxSize-Inhalt bricht in der scrollbaren Wizard-
            // Spalte — unter unbeschränkter Höhe ist fillMaxHeight ein No-Op,
            // der Text umhüllte EINE Zeile und klebte OBEN in der 72-dp-
            // Kachel (Leerraum unten, auf JEDEM Gerät, nicht nur Tablet).
            // Die min-Höhe sitzt jetzt INNERHALB: die Box zentriert in ihrem
            // eigenen 72-dp-Körper und wächst weiter bei großer System-
            // schrift (W15c bleibt: Grundgröße als Minimum statt Nagel).
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) FlipsiColors.TextPrimary else FlipsiColors.TextSecondary,
            )
        }
    }
}

/**
 * Welle 13 (P7) — ausklappbare Rechtstext-Karte. Auf/Zu über die ganze Kopf-
 * zeile (48 dp+ Touchziel inkl. Text-Padding), Zustand je Karte als
 * rememberSaveable (Rotation/Prozess-Restore), Chevron ▸/▾ als Zustands-
 * Anzeige ZUSAMMEN mit der Flächenänderung (nicht nur Farbe — A11y).
 */
@Composable
private fun OnbLegalExpander(title: String, text: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = FlipsiColors.Panel),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = FlipsiColors.TextPrimary,
                )
                Text(
                    if (expanded) "▾" else "▸",
                    style = MaterialTheme.typography.titleSmall,
                    color = FlipsiColors.TextSecondary,
                )
            }
            if (expanded) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    color = FlipsiColors.TextSecondary,
                    modifier = Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = 16.dp,
                    ),
                )
            }
        }
    }
}

/**
 * Welle 13 (P4) — Berechtigungs-Zeile des Einrichtungsschritts: Zweck-Text +
 * Ist-Status (Erteilt/Nicht erteilt) + Knopf in die Systemeinstellungen.
 *
 * Status-Neubewertung OHNE Lifecycle-Import: MainActivity.onResume ruft
 * BridgeStatus.refreshConfig() → configVersion-Bump → diese Zeile re-
 * komponiert und liest checkSelfPermission NEU. Rückweg aus den System-
 * einstellungen zeigt also sofort den frischen Zustand.
 */
@Composable
private fun OnbPermissionRow(info: OnbPermissionInfo) {
    val context = LocalContext.current
    // Der wrapped Context ist KEIN Activity-Context — für startActivity hängt
    // das Gate die ORIGINAL Activity durch (AppLanguage.LocalAppActivity).
    val activity = AppLanguage.LocalAppActivity.current
    val configVersion by BridgeStatus.configVersion.collectAsState()
    val granted = remember(configVersion, info.permission) {
        ContextCompat.checkSelfPermission(context, info.permission) ==
            PackageManager.PERMISSION_GRANTED
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = FlipsiColors.Panel),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(info.titleRes),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = FlipsiColors.TextPrimary,
                )
                Text(
                    stringResource(
                        if (granted) {
                            R.string.onb_perm_status_granted
                        } else {
                            R.string.onb_perm_status_denied
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    // Zustand nie nur über Farbe: Text Erteilt/Nicht erteilt
                    // trägt die Aussage, Grün/Bernstein führt das Auge.
                    color = if (granted) {
                        FlipsiColors.SignalGreen
                    } else {
                        FlipsiColors.SignalAmber
                    },
                )
            }
            Text(
                stringResource(info.purposeRes),
                style = MaterialTheme.typography.bodySmall,
                color = FlipsiColors.TextSecondary,
            )
            TextButton(onClick = { openAppDetailsSettings(activity, context) }) {
                Text(stringResource(R.string.onb_perm_settings))
            }
        }
    }
}

/**
 * Sprung in die App-Details der Systemeinstellungen (je Berechtigungs-Zeile,
 * Checkliste D). Activity-Context wenn vorhanden (kein NEW_TASK-Zwang),
 * sonst Fallback mit Flag — der Aufruf darf nie still scheitern.
 */
private fun openAppDetailsSettings(activity: Activity?, context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
    runCatching {
        if (activity != null) {
            activity.startActivity(intent)
        } else {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

@Composable
private fun WizardButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = FlipsiColors.Ember,
            contentColor = FlipsiColors.OnEmber,
            disabledContainerColor = FlipsiColors.PanelElev,
            disabledContentColor = FlipsiColors.TextSecondary,
        ),
    ) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun OnboardingInfoBox(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = FlipsiColors.TextSecondary,
        modifier = Modifier
            .fillMaxWidth()
            .background(FlipsiColors.PanelElev, RoundedCornerShape(8.dp))
            .padding(12.dp),
    )
}

@Composable
private fun OnboardingHelpCard(title: String, text: String) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = FlipsiColors.SignalRed.copy(alpha = 0.14f),
        ),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = FlipsiColors.SignalRedText,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = FlipsiColors.TextSecondary,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/**
 * REDUCED-PASS-FASER: Code-Feld verborgen (PasswordVisualTransformation),
 * Einblenden nur per bewusstem Tipp auf den Auge-Schalter. Genutzt vom
 * Wizard-Schritt 3 UND dem Multi-Server-Dialog (eine Faser, kein Duplikat).
 * Kein Icon-Set-Extra: der Schalter ist ein Text-Knopf im trailingIcon-Slot
 * (material-icons-extended bleibt bewusst aus dem Haus).
 */
@Composable
fun PassCodeField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String = stringResource(R.string.onb_code_label),
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = true,
        label = { Text(label) },
        visualTransformation = if (revealed) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(
                onClick = { revealed = !revealed },
                modifier = Modifier.padding(end = 4.dp),
            ) {
                Text(
                    stringResource(if (revealed) R.string.onb_hide else R.string.onb_reveal),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        },
    )
}
