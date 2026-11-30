package com.hermesandroid.bridge.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * W30 M0 (Lane 1): EIN Compose-Screen — Uhr-UI-Regel aus Roadmap-WEAROS-v3 §3/§5
 * (kein Setup, keine Menüs, keine Unterseiten):
 * - Titel „FlipsiBridge“
 * - Statuszeile (verbunden / mit Handy-Wartung)
 * - Debug-Zeile letzter Hello-Ping (Richtung + Zeit; erst nach dem ersten Ping)
 * State kommt ausschließlich aus [WearLinkManager] (state + lastPing); der eigentliche
 * Uhr-Chat folgt in M1 auf diesem Gerüst.
 */
class MainActivity : ComponentActivity() {

    private lateinit var wearLink: WearLinkManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wearLink = WearLinkManager(this)
        // Hello-Handshake beim App-Start: sendet „/hello“ an alle gefundenen
        // Handy-Knoten (und erneut, sobald die Handy-Capability frisch auftaucht).
        wearLink.start()

        setContent {
            MaterialTheme {
                val state by wearLink.state.collectAsState()
                val ping by wearLink.lastPing.collectAsState()
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(text = stringResource(R.string.app_name))
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(
                                if (state == WearLinkState.Disconnected) {
                                    R.string.wear_status_waiting
                                } else {
                                    R.string.wear_status_connected
                                }
                            ),
                            textAlign = TextAlign.Center,
                        )
                        ping?.let { entry ->
                            // let/forEach sind inline → Composable-Aufrufe bleiben hier zulässig.
                            Spacer(modifier = Modifier.height(8.dp))
                            val direction = stringResource(
                                if (entry.direction == WearLinkManager.PingDirection.SENT) {
                                    R.string.wear_ping_sent
                                } else {
                                    R.string.wear_ping_received
                                }
                            )
                            val stamp = if (entry.atMs > 0) {
                                SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(entry.atMs))
                            } else {
                                "–"
                            }
                            Text(
                                text = stringResource(
                                    R.string.wear_debug_last_ping,
                                    "$direction $stamp",
                                ),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Listener + Probe-Koroutine sauber abklemmen (Activity kann neu entstehen).
        wearLink.stop()
    }
}
