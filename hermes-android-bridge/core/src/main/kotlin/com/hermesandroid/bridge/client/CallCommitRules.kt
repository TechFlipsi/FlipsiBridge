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
 * W34 (Issue 9): Merkliste der bereits im Anruf-Verlauf eingetragenen Anrufe.
 * Das Ende eines Anrufs kann mehrfach ankommen (Zeitablauf und danach das
 * Signal des Agenten); jeder Anruf darf genau einen Eintrag erhalten. Die
 * Merkliste ist begrenzt — sie kennt nur die letzten Kennungen.
 */
class CallRecordLedger(private val cap: Int = 64) {

    private val ids = ArrayDeque<String>()

    /** true = diese Anruf-Kennung war noch nicht verzeichnet (und ist es jetzt). */
    @Synchronized
    fun neu(callId: String): Boolean {
        if (callId in ids) return false
        ids.addLast(callId)
        while (ids.size > cap) ids.removeFirst()
        return true
    }
}
