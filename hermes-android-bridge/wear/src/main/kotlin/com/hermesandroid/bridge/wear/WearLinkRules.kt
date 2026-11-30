package com.hermesandroid.bridge.wear

/**
 * W30 M0 (Lane 1): reine Zustandsmaschine der Wear-Verbindung — bewusst OHNE jede
 * Android-Klasse (pure Kotlin), damit sie JVM-testbar bleibt (wear/src/test/...).
 * [WearLinkManager] reduziert alle DataLayer-Ereignisse über [WearLinkRules.reduce];
 * die Uhr-UI liest ausschließlich den daraus entstehenden State. Der M1-Uhr-Chat
 * baut auf denselben Typen weiter auf.
 */
sealed interface WearLinkState {
    /** Anfang/leer: Handy-App nicht sichtbar — Statuszeile „Starte zuerst FlipsiBridge auf deinem Handy.“ */
    data object Disconnected : WearLinkState

    /** Capability „flipsibridge_phone“ gefunden: Handy-App sichtbar, Hello noch nicht bestätigt. */
    data object PhoneSeen : WearLinkState

    /** „/hello_reply“ vom Handy empfangen — DataLayer-Verbindung bewiesen (bestätigter Zustand). */
    data object HelloReply : WearLinkState
}

/**
 * Ereignisse der Uhr-Seite (aus Capability- und MessageClient-Callbacks gemappt von
 * [WearLinkManager]) — Namen 1:1 zur Brief-Vorgabe: PhoneSeen / HelloReply / Disconnected.
 */
sealed interface WearLinkEvent {
    /** Capability „flipsibridge_phone“ gefunden/aktualisiert (Handy-App sichtbar). */
    data object PhoneSeen : WearLinkEvent

    /** „/hello_reply“ vom Handy empfangen. */
    data object HelloReply : WearLinkEvent

    /** Capability verloren / Nodes leer / Query fehlgeschlagen. */
    data object Disconnected : WearLinkEvent
}

/** Zustands-Maschine (pure, ohne Seiteneffekte) — von [WearLinkManager] benutzt. */
object WearLinkRules {

    /** Anfangszustand der Maschine (leer → Disconnected). */
    fun initial(): WearLinkState = WearLinkState.Disconnected

    /**
     * Ereignis → nächster Zustand:
     * - PhoneSeen: hebt Disconnected an; verschlechtert einen bestätigten Zustand NICHT
     *   (CapabilityCallbacks hallen nach — eine bestätigte HelloReply geht beim
     *   Wieder-Sichtbar-Werden des Handy-Knotens keinen Schritt zurück).
     * - HelloReply: bestätigt die Verbindung aus JEDEM Zustand.
     * - Disconnected: vollständiger Reset (Handy außer Reichweite / Capability weg).
     */
    fun reduce(current: WearLinkState, event: WearLinkEvent): WearLinkState = when (event) {
        WearLinkEvent.PhoneSeen ->
            if (current == WearLinkState.HelloReply) current else WearLinkState.PhoneSeen
        WearLinkEvent.HelloReply -> WearLinkState.HelloReply
        WearLinkEvent.Disconnected -> WearLinkState.Disconnected
    }
}
