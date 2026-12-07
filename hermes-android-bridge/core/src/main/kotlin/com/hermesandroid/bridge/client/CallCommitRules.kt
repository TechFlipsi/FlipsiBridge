package com.hermesandroid.bridge.client

/**
 * W33 Anruf-Regularien (M8/N3/M9) als reine, JVM-testbare Funktionen
 * (Muster HelloAckRouting, 58b5d84) — RelayClient wendet nur an.
 */

/**
 * M8: Abnehmen/Ablehnen/Auflegen gilt nur als erledigt, wenn das Call-Signal
 * ABGESENDET wurde (sendCallSignal ok=true). Sonst: lokal NICHT umschalten —
 * Klingeln/Timer bleiben stehen, der Nutzer kann es erneut versuchen, der
 * Klingel-Timeout räumt später.
 */
enum class CallActionResult { COMMITTED, KEEP_OPEN }

fun callActionCommit(signalSent: Boolean): CallActionResult =
    if (signalSent) CallActionResult.COMMITTED else CallActionResult.KEEP_OPEN

/**
 * N3: Die ENDED-Räumung nach der Anzeige-Weile darf NICHT an der Verbindung
 * hängen — sie hängt jetzt an einem anwendungslebzeitigen Ablauf und fragt
 * diese reine Regel: eine beendete Session wird geräumt, alles andere bleibt.
 */
fun clearEndedCall(session: CallRules.CallSession?): Boolean =
    session?.phase == CallRules.Phase.ENDED

/**
 * M9: Verpasster Anruf bekommt eine Platten-Spur im Chat-Verlauf, GENAU dann,
 * wenn keine Klingel-Benachrichtigung gezeigt wurde (Android 13+ ohne
 * POST_NOTIFICATIONS — der Besitzer sah sonst NICHTS) und der Verlauf-Eintrag
 * ansteht ([CallRules.callRecordFor], respektiert „Anruf-Verlauf aufzeichnen“).
 * Gezeigt (ChatScreen-Pfad zuständig) oder Schalter aus → KEINE Spur.
 */
fun missedCallNeedsTrace(
    ringNotificationShown: Boolean,
    record: CallRules.CallRecord?,
): Boolean = !ringNotificationShown && record != null
