package com.hermesandroid.bridge.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * W34 (Issue 9, Teil B): Empfänger der Klingel-Karten-Aktionen —
 * „Annehmen"/„Ablehnen" der Vollbild-/Heads-up-Meldung. Der Sender
 * (RelayClient.startCallRingNotification) legt je Aktion EINEN
 * PendingIntent.getBroadcast an DIESEN nicht exportierten Empfänger; die
 * Aktions-Zeichenketten stammen beide aus EINEM Ort (CallRingRules.
 * AKTION_ANNEHMEN / AKTION_ABLEHNEN) — Sender- und Empfänger-Seite sind
 * darum identisch. Der Manifest-Eintrag (.client.CallActionReceiver,
 * exported=false, Intent-Filter mit denselben Literalen) macht die
 * Zustellung möglich.
 */
class CallActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
            CallRingRules.AKTION_ANNEHMEN -> RelayClient.acceptCall()
            CallRingRules.AKTION_ABLEHNEN -> RelayClient.declineCall()
        }
    }
}
