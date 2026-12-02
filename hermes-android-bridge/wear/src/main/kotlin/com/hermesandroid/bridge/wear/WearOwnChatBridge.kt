package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.client.ChatBackfillRules
import com.hermesandroid.bridge.client.WearRelayHost
import com.hermesandroid.bridge.client.WearRelayLeg
import com.hermesandroid.bridge.client.WearRelayPhase
import com.hermesandroid.bridge.client.WearRelayPlan
import com.hermesandroid.bridge.client.WearRelaySendOutcome

/**
 * W30 M2-L2 (S5b, Design-SSOT w30-m2-watch-pairing-design.md §5/§6 + §9):
 * Kettung der Uhr-Seite — die BRÜCKE zwischen der Pairing-Engine (Guide-Welt:
 * [WearPairingEngine.beginConnectWave]/notify*-Töne, §5-Steps) und dem
 * `:core`-Uhren-Relay-Client ([WearRelayLeg]) plus der Uhren-UI
 * ([WearOwnChatUi]).
 *
 * VERBAND:
 * - [WearOwnEngineDoor] = schmaler Seam zur Engine (JVM-Testband: Fake; Betrieb:
 *   ein Winz-Adapter auf WearPairingEngine im ViewModel). Der Adapter mappt
 *   ConnectPlan→WearRelayPlan — das ConnectPlan-Feldbild ist identisch (S1).
 * - Pläne: Runde 1 = door.beginConnectWave() (emittiert connect_try je Welle
 *   — [L5]-Caps der Engine lassen das nur EINMAL zu); WEITERE Runden (Tor-Deny
 *   / Netz-Brücke) = [freshPlan] FRISCH aus dem Vault (kein Event, kein
 *   Cap-Verbrauch, [L2]-Re-Provision zieht automatisch: neuer Code → neuer Plan).
 * - [L7]: notifySessionActive wird TOR-TON-mäßig je Welle einmal gemeldet; das
 *   echte Chat-Gate ist die CLIENT-Wahrheit [WearRelayLeg.chatReady] (VM fragt
 *   DIESE vor jedem Senden — nicht den Einmal-Ton der Engine).
 * - §6 Rückwechsel Mitgelt: door.setOnMirrorRequested Callback (P2WMode mirror
 *   am Handy) ODER [stopOwnMode] direkt → leg sauber schließen (kein Timeout-
 *   Rad), identity/Registry-Entry bleiben, UI räumt den RAM-Verlauf.
 *
 * [L4]: Log nur Kurzel/Längen; die Engine-Zeilen kommen über den eigenen
 * logSink-Umschlag des ViewModel-Adapters.
 */
class WearOwnChatBridge(
    private val door: WearOwnEngineDoor,
    /** Frische Retry-Pläne je Runde (Vault-Norm, [L2]/[L9]). */
    private val freshPlan: () -> WearRelayPlan?,
    private val legFactory: (host: WearRelayHost, planProvider: () -> WearRelayPlan?) -> WearRelayLeg,
    private val logSink: (String) -> Unit = {},
) : WearRelayHost {

    /** UI-Sammelsy (ViewModel-Hooks); Reihenfolge der Aufrufe = Ereignis-Welt. */
    interface WearOwnChatUi {
        fun onOwnPhase(phase: WearRelayPhase) {}
        fun onAgentReply(text: String, msgId: String?, ts: Long) {}
        fun onChatHistory(entries: List<ChatBackfillRules.BackfillEntry>) {}

        fun onOwnSent(msgId: String, ok: Boolean) {}
        fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {}

        /** §6: own-Rückwechsel — RAM-Verlauf verwerfen, Statuszeile ruht. */
        fun onOwnReset() {}
    }

    /**
     * UI-Sammelsy (ViewModel-Hooks); Reihenfolge der Aufrufe = Ereignis-Welt.
     * @Volatile (D1-F2-Verband): der Relay-Loop-Faden liest, der VM-Faden
     * bindet/löst — kein Geister-Callback nach der stop-Räumung (W14).
     */
    @Volatile
    var ui: WearOwnChatUi? = null

    /**
     * W30-W14 (Jäger-Delta D1-F2): EIN Monitor über den Verband —
     * Warteschiene (`awaitingConfig`), Bein (`leg`), Plan-Merker und die
     * Start-/Stop-/Nachzieh-Züge. Der gms-Callback-Dispatch ist NICHT
     * serialisiert (Android-GMS garantiert keine overlapp-freie Listener-
     * Ausführung): ohne den Monitor interliert der cfg-Nachzieh mit dem
     * §6-Stop und re-armt die Schiene NACH dem Stop (Geister-Connect im
     * Spiegel-Welt-Verband). Alle Aufrufe hängen jetzt an `this`.
     */
    @Volatile private var leg: WearRelayLeg? = null
    private var enginePlan: WearRelayPlan? = null
    private var enginePlanUsed = false

    /**
     * H-2 (Welle 12): Warteschiene der Erst-Provision — das Modus-Wort kann
     * (link-abhängig) VOR der Konfig eintreffen; bei leerem Vault gibt es
     * dann keinen belastbaren Plan. Der Start-Verbot bleibt, WARTEN erfüllt
     * der [ownConfigArrived]-Nachzieh sobald die Konfig da ist (damit ist
     * die Frame-Reihenfolge auf beiden Seiten reihenfolge-unempfindlich).
     */
    private var awaitingConfig = false

    /** Läuft der Eigen-Bein aktuell? (VM-Route sendText.) */
    val active: Boolean @Synchronized get() = leg != null

    /** Start des Eigen-Beins (§5 Schritt 5): Plan aus der Guide-Welle. */
    @Synchronized
    fun startOwnMode() {
        if (leg != null) {
            logSink("own-bein läuft bereits (start doppelt verworfen)")
            return
        }
        val first = door.beginConnectWave()
        if (first == null) {
            logSink("kein connect-plan (keine welle/vault leer) — bein bleibt zu")
            return
        }
        beginWithPlan(first)
    }

    /**
     * H-2 (Welle 12): Start NUR wenn ein Plan belastbar ist — sonst WARTEN
     * (kein toter Start am leeren Vault). VM-Route-Einstieg (MODE_OWN im
     * [WearChatViewModel]); der cfg-Empfang zieht mit [ownConfigArrived] nach.
     */
    @Synchronized
    fun startOwnModeWhenReady() {
        if (leg != null) {
            awaitingConfig = false
            logSink("own-bein läuft bereits (start doppelt verworfen)")
            return
        }
        val first = door.beginConnectWave()
        if (first == null) {
            awaitingConfig = true
            logSink("own-bein wartet auf cfg (kein connect-plan)")
            return
        }
        beginWithPlan(first)
    }

    /**
     * H-2: cfg-Empfang im own-Bereitschaftszustand → Start-Nachzieh. Bleibt
     * weiter plan-los (Welle zu/vault noch unvollständig), bleibt WARTEN
     * scharf — kein verlorenes Ereignis.
     */
    @Synchronized
    fun ownConfigArrived() {
        // Check + Nachzieh-Zug unter EINEM Monitor-Hold — der §6-Stop kann
        // NICHT mehr zwischen Lesen (awaitingConfig) und Re-Arm interlieren.
        if (awaitingConfig) startOwnModeWhenReady()
    }

    private fun beginWithPlan(first: WearRelayPlan) {
        awaitingConfig = false
        enginePlan = first
        enginePlanUsed = false
        door.setOnMirrorRequested {
            logSink("p2w_mode mirror empfangen (§6) — bein zu, verlauf verworfen")
            stopOwnMode()
        }
        val created = legFactory(this, ::planForRound)
        leg = created
        created.start()
        logSink("own-bein start (plan von der guide-welle)")
    }

    /** §6 Rückwechsel / Stop: Bein sauber schließen, Identität bleibt. */
    @Synchronized
    fun stopOwnMode() {
        val wasLeg = leg
        leg = null
        enginePlan = null
        enginePlanUsed = false
        awaitingConfig = false
        door.setOnMirrorRequested(null)
        if (wasLeg != null) ui?.onOwnReset()
        logSink("own-bein gestoppt (identity bleibt im vault)")
        // Bein-Aufräumen AUSSERHALB des Monitors: leg.stop() joint den Relay-
        // Loop-Faden — der hält denselben Monitor in [planForRound] (Plan-
        // Lieferung je Runde). Join IM Monitor verklebt beide Züge (Stop
        // wartet auf den Loop, der Loop wartet auf den Monitor).
        wasLeg?.stop()
    }

    /** Sends durch das Bein (VM-Route); ohne Bein = REFUSED-artig null-Welt. */
    fun sendOwnText(text: String): WearRelaySendOutcome? =
        leg?.sendChatText(text)

    /** [L7]-Gate (CLIENT-Wahrheit) für die VM-Routing-Entscheidung. */
    fun chatReady(): Boolean = leg?.chatReady() ?: false

    /** Spool-Verband für die Status-Zeile („wartende Zeilen"). */
    fun pendingCount(): Int = leg?.pendingCount() ?: 0

    // ── Plan-Verband: Welle 1 = Engine-Ton, Retries = Vault frisch ───────────

    @Synchronized
    private fun planForRound(): WearRelayPlan? = if (!enginePlanUsed) {
        enginePlanUsed = true
        enginePlan
    } else {
        val fresh = freshPlan()
        if (fresh == null) logSink("retry-plan leer (vault) — runde bricht")
        fresh
    }

    // ── WearRelayHost-Verband (Client-Events → Ton + UI) ─────────────────────

    override fun onPhase(phase: WearRelayPhase) {
        ui?.onOwnPhase(phase)
    }

    override fun onConnectDenied(detail: String?) {
        // Tor-Ton je Welle EINMAL — die Engine-Caps filtern Wiederholungen.
        door.notifyConnectDenied(detail)
    }

    override fun onEnrolled() {
        door.notifyEnrolled()
    }

    override fun onSessionActive(agentId: String) {
        door.notifySessionActive()
    }

    override fun onChatReply(agentId: String, text: String, msgId: String?, ts: Long) {
        ui?.onAgentReply(text, msgId, ts)
    }

    override fun onChatHistory(agentId: String, entries: List<ChatBackfillRules.BackfillEntry>) {
        ui?.onChatHistory(entries)
    }

    override fun onOwnSent(msgId: String, ok: Boolean) {
        ui?.onOwnSent(msgId, ok)
    }

    override fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {
        ui?.onSpoolChanged(pendingCount, droppedTotal)
    }
}

/**
 * Schmaler Seam zur Pairing-Engine (Betrieb = Winz-Adapter im ViewModel auf
 * [WearPairingEngine]; Verband ConnectPlan→WearRelayPlan ist feldidentisch).
 */
interface WearOwnEngineDoor {
    /** §5 Schritt 5: connect_try-Ton + Plan — null = keine Welle/kein Stand. */
    fun beginConnectWave(): WearRelayPlan?
    fun notifyConnectDenied(detail: String?)
    fun notifyEnrolled()
    fun notifySessionActive()
    fun setOnMirrorRequested(callback: (() -> Unit)?)
}
