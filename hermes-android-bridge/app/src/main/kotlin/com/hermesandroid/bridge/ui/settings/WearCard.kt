package com.hermesandroid.bridge.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hermesandroid.bridge.R
import com.hermesandroid.bridge.ui.FlipsiColors
import com.hermesandroid.bridge.ui.FlipsiSpacing
import com.hermesandroid.bridge.wear.WearPairingGuideRules

/**
 * W30 M2-L (Design-SSOT §3, KEIN-DOPPEL-Verband): die „Uhr“-Karte in
 * SettingsHome direkt NACH der Geräte-Karte — Status-, Start- und Fortschritt-
 * Sicht des Uhr-Pairings „Eigenständig“.
 *
 * BEWUSST NICHT in dieser Karte (KEIN-DOPPEL, Design-SSOT §3): Approve/Deny,
 * Revoke, Rename, Alias — das bleibt exakt in DevicesCard/Anmelde-Tor
 * (bestehende Verdrahtung RelayClient.pairingFrame + approveFrame +
 * pairing.device_alias); diese Karte verlinkt nur („Freigabe unter Geräte“-
 * Zeile — das Panel steht unten am Screen-Rand).
 *
 * Fingerprint-Block (§5 Schritt 6): Uhr-FP in fingerprintDisplay-Form
 * (8 Gruppen à 8 Hex, Code-Schrift) — reine Ableitung der Handy-Engine
 * (Abgleich-Quelle 1); Quelle 2 ist der agentenseitige B2-Pin-Fluss
 * (bestehend, Beweis #8). RAM-only [D8]: deviceId/FP NIE persistiert.
 *
 * Verband-Argumente: [guide] = WearSyncEngine.pairGuide (companion-gesichert,
 * instance-fail-soft); [pendingRelease] = eine LEBENDE pairing.request —
 * der Fortschritt „Freigabe unter Geräte“ lebt aus dem bestehenden Tor.
 */
@Composable
fun WearCard(
    guide: WearPairingGuideRules.GuideState,
    pendingRelease: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onStartPairing: () -> Unit,
    onReProvision: () -> Unit,
    onBackToMirror: () -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = FlipsiColors.Panel),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = FlipsiSpacing.RowMin)
                    .toggleable(
                        value = expanded,
                        role = Role.Button,
                        onValueChange = onExpandedChange,
                    )
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.wear_card_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    statusLine(guide)?.let { res ->
                        Text(
                            stringResource(res),
                            style = MaterialTheme.typography.bodySmall,
                            color = FlipsiColors.TextSecondary,
                        )
                    }
                }
            }
            if (expanded) {
                HorizontalDivider(color = FlipsiColors.LineStrong)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val inFlow = guide.stage != WearPairingGuideRules.Stage.IDLE &&
                        guide.stage != WearPairingGuideRules.Stage.ABORTED &&
                        guide.stage != WearPairingGuideRules.Stage.ACTIVE
                    val doneOnce = guide.stage == WearPairingGuideRules.Stage.ACTIVE
                    if (!inFlow && !doneOnce) {
                        OutlinedButton(
                            onClick = onStartPairing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = FlipsiSpacing.RowMin),
                        ) {
                            Text(stringResource(R.string.wear_start_button))
                        }
                    }
                    if (inFlow) {
                        WearGuideSteps(guide, pendingRelease)
                        guide.watchFingerprintDisplay?.let { fp -> WearFingerprintBlock(fp) }
                    }
                    when {
                        guide.stage == WearPairingGuideRules.Stage.ABORTED ->
                            WearAbortLine(guide.detail)
                        doneOnce -> {
                            Text(
                                stringResource(R.string.wear_status_active),
                                style = MaterialTheme.typography.bodyMedium,
                                color = FlipsiColors.SignalGreen,
                            )
                            // [L2] Re-Provision-Weg — LOUD (Code-Rotation/Epoche):
                            Text(
                                stringResource(R.string.wear_reprovision_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = FlipsiColors.TextSecondary,
                            )
                            TextButton(
                                onClick = onReProvision,
                                modifier = Modifier.heightIn(min = FlipsiSpacing.RowMin),
                            ) {
                                Text(
                                    stringResource(R.string.wear_reprovision_button),
                                    color = FlipsiColors.SignalAmber,
                                )
                            }
                            TextButton(
                                onClick = onBackToMirror,
                                modifier = Modifier.heightIn(min = FlipsiSpacing.RowMin),
                            ) {
                                Text(stringResource(R.string.wear_back_mirror_button))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Status-Zeile (Design §3): none / (im Fluss: kein Extra-Wort — Schritte zeigen es) / Eigenständig. */
private fun statusLine(guide: WearPairingGuideRules.GuideState): Int? =
    when (guide.stage) {
        WearPairingGuideRules.Stage.ACTIVE -> R.string.wear_status_active
        WearPairingGuideRules.Stage.IDLE,
        WearPairingGuideRules.Stage.ABORTED,
        -> R.string.wear_status_none
        else -> null
    }

/** Schritte-Liste (§5-Schritte als UI-Zeilen, Design §3). */
@Composable
private fun WearGuideSteps(
    guide: WearPairingGuideRules.GuideState,
    pendingRelease: Boolean,
) {
    val s = guide.stage
    val ord = s.ordinal
    StepRow(stringResource(R.string.wear_step_config), ord >= WearPairingGuideRules.Stage.CFG_DELIVERED.ordinal)
    StepRow(stringResource(R.string.wear_step_keys), ord >= WearPairingGuideRules.Stage.KEYS_CREATED.ordinal)
    val releaseDone = ord >= WearPairingGuideRules.Stage.ENROLLED.ordinal
    val releasePending = ord >= WearPairingGuideRules.Stage.CONNECTING.ordinal && !releaseDone
    StepRow(
        stringResource(R.string.wear_step_release),
        releaseDone,
        // KEIN zweiter Approve-Weg (KEIN-DOPPEL): die Zeile verlinkt nur das
        // bestehende Anmelde-Tor-Panel (Design §3).
        hint = if (releasePending && pendingRelease) stringResource(R.string.wear_release_hint) else null,
    )
    StepRow(stringResource(R.string.wear_step_slot), releaseDone)
    StepRow(stringResource(R.string.wear_step_e2e), s == WearPairingGuideRules.Stage.ACTIVE)
}

@Composable
private fun StepRow(label: String, done: Boolean, hint: String? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FlipsiSpacing.S),
    ) {
        // Zustand nie NUR über Farbe (Kontrast-Verband der Settings-Karten):
        Text(
            if (done) "✓" else "•",
            color = if (done) FlipsiColors.SignalGreen else FlipsiColors.TextSecondary,
        )
        Column {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (hint != null) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = FlipsiColors.SignalAmber)
            }
        }
    }
}

/**
 * Uhr-Fingerprint groß in Code-Schrift (§8-Entwurf „Uhr-Fingerprint (+ Code-
 * Wert)“) — fingerprintDisplay-Form.
 */
@Composable
private fun WearFingerprintBlock(display: String) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(FlipsiColors.PanelElev, RoundedCornerShape(10.dp))
            .padding(FlipsiSpacing.M),
    ) {
        Text(
            stringResource(R.string.wear_fingerprint_label),
            style = MaterialTheme.typography.labelMedium,
            color = FlipsiColors.TextSecondary,
        )
        Text(
            display,
            style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
            fontWeight = FontWeight.SemiBold,
            color = FlipsiColors.TextPrimary,
        )
    }
}

/** Ehrliche Abbruch-Zeilen je Kurzel (Design §8). */
@Composable
private fun WearAbortLine(detail: String?) {
    val text = when (detail) {
        "no_link" -> stringResource(R.string.wear_abort_no_link)
        "cfg_incomplete" -> stringResource(R.string.wear_abort_cfg, detail ?: "")
        "password-required" -> stringResource(R.string.wear_denied_password)
        "code-in-use", "device-cap", "password-invalid" ->
            stringResource(R.string.wear_denied_generic, detail ?: "")
        else ->
            // cfg_invalid-Reason (REASON-Form) oder unbekannte Kurzel — ehrlich
            // mit der Kurzel selbst (kein Fake-Wort, nie Code-Material im Detail).
            stringResource(R.string.wear_abort_link_later, detail ?: "")
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = FlipsiColors.SignalRedText)
}
