package com.hermesandroid.bridge.chat

/**
 * W30-W10 (Lane P, H4-Fund c/V-Karte §1.6): Soll-Faser des Chat-Restore-
 * Gatters — wann darf/wird der Disk-Restore (ChatHistoryStore.loadAll/
 * loadStatuses) wirklich laufen? Vorher keyt der Screen-Effekt NUR auf den
 * saveable `historyRestored`-Flag (ChatScreen:362-363) mit unbedingtem
 * Early-Return: kann der Flag TRUE restaurieren (Prozesstod-Hintergrund-
 * Bundle), während `messages` LEER restauriert (Saver-/Alt-Bundle-Form oder
 * jede zukünftige Gruppen-Form-Abweichung des ChatMessageListSaver), ver-
 * hungert der VOLL-Store DAUERHAFT — der einzige Disk-Load der Screen-
 * Lebenszeit wird geblockt, exakt die H4-Befund-Klasse „leer trotz VOLL-
 * Store“ (RAM-Kette lebt, Platte voll, UI zeigt nichts).
 *
 * Verband dieser Faser (alle Pfade außer 3 bleiben byte-identisch):
 *  - Frischer Mount (Gatter FALSE): Load läuft — unverändert.
 *  - Zufrieden (Gatter TRUE + Verlauf da, z. B. Rotation/Prozesstod-Restore
 *    mit vollständigem Bundle): KEIN IO — unverändert.
 *  - NEU — Heil-Shape (Gatter TRUE + leerer Verlauf + dieser Effekt hatte
 *    für den Gatter-Stand NOCH NIE einen Load-Versuch): GENAU EIN Load darf
 *    laufen. Danach ist der Versuch konsumiert (Tried) — auch bei leerer
 *    Platte läuft KEIN Reload-Loop (ehrlicher Leerzustand, wie heute).
 *
 * JVM-rein: der Aufrufer (ChatScreen) hält Gatter-Flag, Tried-Merker und
 * den Verlauf-Stand und liest nur diese Entscheidung (Call-Site
 * ChatScreen, Restore-Effekt). Die Semantik „Genau EIN Disk-Load je
 * Gatter-Stand der Screen-Lebenszeit“ bleibt gewahrt; der Heil-Load ist
 * die EINE Ausnahme, die den Zombie-Verband (Flag TRUE, Verlauf leer)
 * schließt statt die Screen-Lebenszeit zu verhungern.
 */
object ChatRestoreGateRules {

    /**
     * TRUE = der Restore-Load darf laufen.
     *
     * @param gateRestored  Stand des saveable `historyRestored`-Flags.
     * @param gateTried     TRUE, wenn dieser Effekt für den GLEICHEN
     *                      Gatter-Stand schon einen Load-Versuch gemacht hat
     *                      (Screen-Lebenszeit, bewusst NICHT saveable — nach
     *                      Prozess-Tod zählt der Load wieder als frisch).
     * @param messagesEmpty TRUE, wenn der Verlauf (saveable) LEER restauriert
     *                      wurde bzw. leer ist.
     */
    fun shouldLoad(gateRestored: Boolean, gateTried: Boolean, messagesEmpty: Boolean): Boolean =
        !gateRestored || (!gateTried && messagesEmpty)
}
