package com.hermesandroid.bridge.wear

/**
 * W30 M1 (Lane W): reine Ableitung der UX-Zeilen (Brief Punkt 5, Spec §5 —
 * wörtliche Zeilen, Strings ×3 Locales): Transport weg NACH einer gesehenen
 * Handy-Session → „Handy nicht verbunden …“ (Mitgelt-Zeile); ohne Handy-
 * Session (nie gesehen ODER verbunden, aber noch kein Snapshot) → „Starte
 * zuerst FlipsiBridge auf deinem Handy.“; sonst KEINE Zeile (normaler Chat).
 */
object WearUiRules {

    enum class Hint {
        /** Kein Hinweis (verbundene Session mit gespiegeltem Chat). */
        NONE,

        /** Zeile 1 (Spec §5): „Starte zuerst FlipsiBridge auf deinem Handy.“ */
        NO_SESSION,

        /** Zeile 2 (Spec §5): „Handy nicht verbunden — Agent nicht erreichbar. …“ */
        PHONE_AWAY,
    }

    /**
     * [connected] = Transport-Verbindung; [everConnected] = mindestens EIN
     * Verbunden-Übergang in dieser App-Session; [snapshotSeen] = Handy hat
     * bereits P2WChatSnapshot gespiegelt. Reine Funktion (kein Zustand).
     */
    fun hint(connected: Boolean, everConnected: Boolean, snapshotSeen: Boolean): Hint {
        return when {
            connected && !snapshotSeen -> Hint.NO_SESSION
            !connected && everConnected -> Hint.PHONE_AWAY
            !connected && !everConnected -> Hint.NO_SESSION
            else -> Hint.NONE
        }
    }
}
