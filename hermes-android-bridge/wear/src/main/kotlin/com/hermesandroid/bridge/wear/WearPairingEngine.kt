package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.crypto.CryptoEngine
import com.hermesandroid.bridge.wearcontract.P2WMode
import com.hermesandroid.bridge.wearcontract.P2WPairConfig
import com.hermesandroid.bridge.wearcontract.W2PKeyPresent
import com.hermesandroid.bridge.wearcontract.W2PPairEvent
import com.hermesandroid.bridge.wearcontract.WearPairingRules
import com.hermesandroid.bridge.wearcontract.WearTransport

/**
 * W30 M2-L: Uhren-seitige Pairing-Engine (Design §4/§5/§6) — „Handy führt,
 * die Uhr tippt nie“ (§5: Schritte 3–10 vollautomatisch, kein Tap).
 *
 * VERBAND:
 * - onPairConfig (p2w_pair_cfg): [WearPairingRules.validate] → unbrauchbar =
 *   EINE cfg_invalid-Zeile (REASON-Kurzel; Welle zu Ende, kein Frame mehr);
 *   brauchbar = Konfig im Vault [L9], Identity (IK+SPK) AUF DER UHR erzeugt
 *   (/key_publish-Form, X25519 über :core [CryptoEngine.x25519Generate]),
 *   Events cfg_received → keys_generated → W2PKeyPresent (NUR pubs).
 * - key gen: einmal je Uhr (Vault-Norm); Re-Provision [L2] wiederverwendet
 *   die bestehende Identity und ersetzt NUR Code+relayUrl im Vault.
 * - [L5]: EIN [WearPairingRules.GuideWaveCaps]-Satz je Guide-Welle — je
 *   W2PPairEvent-Step max. 1, w2p_key_present max. 1; AUSSERHALB der
 *   Welle sendet die Engine KEINEN dieser Frames (Beweis über Tests).
 * - onMode (p2w_mode): MODE_OWN aktiviert den Eigenständig-Verbund; MODE_MIRROR
 *   schließt die Welle, räumt den RAM-Stand (Identity bleibt im Vault) und
 *   signalisiert [onMirrorRequested] — der Besitzer schließt den eigenen
 *   Relay-Bein sauber (Close, §6 kein Timeout-Rad) und die M1-Spiegel-Sitzung
 *   kehrt zurück. Kein Auto-Wechsel bei Link-Verlust [D6].
 * - [L7]: Chat-/Backfill-Verkehr ab [notifySessionActive] — die Relay-Beine
 *   des Uhren-Clients (PC-Welle) erhalten den Connect-Plan erst NACH
 *   cfg_received+keys; Fehlfälle bleiben ehrliche Zeilen, kein Repeat-Spam.
 *
 * Logcat [L4]: der [logSink] trägt NUR Typ-/Schritt-/Kurzel- und Längenwerte —
 * NIE Code-/Hex-/Konfig-Inhalt.
 *
 * KEIN android.util.Log im Verband — JVM-testbar am Fake-Transport.
 */
class WearPairingEngine(
    private val transport: WearTransport,
    private val vault: WearPairingVault,
    private val keySource: WearPairingKeySource = WearCryptoKeySource(),
    /** [L4]: Nur Kurzel/Längen in die Zeile — Aufrufer ist Logcat-Umschlag. */
    private val logSink: (String) -> Unit = {},
) {

    /** X25519-Quelle der Identity — Seam für Fake-Generierung im JVM-Test. */
    interface WearPairingKeySource {
        fun generate(): WearIdentityKeys
    }

    /** :core-Quelle (JDK/Conscrypt XDH, Raw-Wire RFC 7748). */
    class WearCryptoKeySource : WearPairingKeySource {
        override fun generate(): WearIdentityKeys {
            val ik = CryptoEngine.x25519Generate()
            val spk = CryptoEngine.x25519Generate()
            return WearIdentityKeys(
                idPrivRaw = ik.priv,
                idPubHex = CryptoEngine.hex(ik.pub),
                spkPrivRaw = spk.priv,
                spkPubHex = CryptoEngine.hex(spk.pub),
            )
        }
    }

    /** Connect-Plan für das Uhren-Relay-Bein (PC-Welle-Verband, §5 Schritt 5). */
    data class ConnectPlan(
        val deviceId: String,
        val relayUrl: String,
        val pairingCodeB64: String,
        val idPubHex: String,
        val spkPubHex: String,
    )

    /** §6: Besitzer schließt den OWN-Relay-Bein bei Rückwechsel (keine Autokette).
     * @Volatile (W31-R4): Setter laufen unter dem Brücken-Monitor (VM/Bein-
     * Räumung), der Lesende+Aufrufenden läuft auf dem gms-Bein-Faden
     * ([onMode]) — leg-Zustand nach D1-F2-Muster. */
    @Volatile
    var onMirrorRequested: (() -> Unit)? = null

    private val caps = WearPairingRules.GuideWaveCaps()

    /**
     * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster): EIN Monitor über die
     * Engine-Züge. D1-F1 verbandt die Caps-Instanz (Sichtbarkeit/Integrität je
     * Zug) und bewahrte den Rest auf: „das may→mark-Zwei-Zug-Muster bleibt je
     * SCHRITT an EINEN Faden gebunden“ — genau dieses Reststück schließt der
     * waveLock: der gms-Callback-Dispatch ist NICHT serialisiert, zwei
     * Bein-Fäden können [onPairConfig]/[onMode]/[beginConnectWave]/notify*
     * ÜBERLAPPEND rufen und dasselbe Step-Fenster doppelt senden ([L5]-Bruch)
     * bzw. den cfg-Invalid-Merker ([lastInvalidCfgKey]) teilen. Alle Zugriffe
     * auf Welle/Merker hängen jetzt an [waveLock].
     * DEADLOCK-REGEL (Muster „Stop/Join außerhalb des Monitors“): das
     * [onMirrorRequested]-Callback läuft bewusst AUSSERHALB — die Brücke ruft
     * die Engine unter IHREM Monitor ([WearOwnChatBridge] @Synchronized), die
     * Engine-Callback→Brücke-Richtung im waveLock würde die Überkreuz-Reihen-
     * folge Brücke→Engine ⊔ Engine→Brücke verkleben. [sendEventOnce]-sendFrame
     * ist Fire-and-forget (kein Task-Join im Monitor).
     */
    private val waveLock = Any()

    /** Merker der ZULETZT abgewiesenen Konfig (Ehrliche Einmal-Zeile je Inhalt). */
    private var lastInvalidCfgKey: String? = null

    @Volatile
    private var currentMode: String = P2WMode.MODE_MIRROR

    /** Aktueller Modus (Roadmap §5 Kopfzeile „Eigenständig (eigenes Netz)“-Welt). */
    val mode: String get() = currentMode

    // ── Konfig (Guide-Schritt 2 → 3) ─────────────────────────────────────────

    fun onPairConfig(cfg: P2WPairConfig) = synchronized(waveLock) {
        val check = WearPairingRules.validate(cfg)
        val codePresent = !cfg.pairingCodeB64.isNullOrBlank()
        if (!check.ok || !codePresent) {
            val reason = if (!check.ok) check.reason else WearPairingRules.REASON_CODE_NOT_BASE64
            val key = "${cfg.relayUrl}|${cfg.pairingCodeB64}|${cfg.agentId}|${cfg.alias}|$reason"
            // Telefon-Retry derselben unlesbaren Konfig: EINE ehrliche Zeile je
            // Inhalt (KEIN cfg_invalid-Spam); ein ANDERER Inhalt = neue Antwort.
            if (key == lastInvalidCfgKey) {
                logSink("p2w_pair_cfg verworfen (bereits geantwortet)")
                return@synchronized
            }
            lastInvalidCfgKey = key
            if (!caps.waveActive) caps.beginWave()
            logSink("p2w_pair_cfg verworfen: reason=$reason")
            sendEventOnce(WearPairingRules.STEP_CFG_INVALID, ok = false, detail = reason)
            caps.endWave()
            return@synchronized
        }
        lastInvalidCfgKey = null
        val codeB64 = cfg.pairingCodeB64!!
        // Wellen-Modell (§4/§6): frischer Konfig-Inhalt (Code/Rotations-Verband
        // [L2]) eröffnet die NEUE Welle; Wiederholung derselben Konfig bleibt
        // WELLEN-LOKAL idempotent ([L5] — keine Re-Sendungen derselben Station).
        // W31-R4: das PAAR als EIN Lese-Zug (kein gerissener Vergleich je
        // Rotation — siehe [WearPairingVault.savedPairConfig]).
        val (storedUrl, storedCode) = vault.savedPairConfig()
        val isNewConfig = storedUrl != cfg.relayUrl || storedCode != codeB64
        if (isNewConfig || !caps.waveActive) caps.beginWave()
        val alreadyAnnounced = !isNewConfig && caps.maySendStep(WearPairingRules.STEP_CFG_RECEIVED).not()
        vault.savePairConfig(cfg.relayUrl, codeB64)
        logSink("p2w_pair_cfg angenommen: url_len=${cfg.relayUrl.length} code_len=${codeB64.length}")
        if (alreadyAnnounced) return@synchronized
        if (!sendEventOnce(WearPairingRules.STEP_CFG_RECEIVED, ok = true, detail = null)) return@synchronized

        // Uhren-seitige Key-Erzeugung (§5 Schritt 3): bestehende Identity
        // wiederverwenden (Re-Provision), sonst NEU erzeugen + versiegeln.
        val identity = vault.savedIdentity() ?: generateAndStoreIdentity()
        if (identity == null) {
            logSink("keys_generation fehlgeschlagen (fail-closed)")
            caps.endWave()
            return@synchronized
        }
        if (!sendEventOnce(WearPairingRules.STEP_KEYS_GENERATED, ok = true, detail = null)) return@synchronized

        // §5 Schritt 4: W2PKeyPresent — NUR pubs (private Keys bleiben im Vault).
        if (!sendKeyPresentOnce(vault.deviceId(), identity.idPubHex, identity.spkPubHex)) {
            caps.endWave()
            return@synchronized
        }
        logSink("keys präsentiert: dev_len=${vault.deviceId().length}")
    }

    private fun generateAndStoreIdentity(): WearIdentityKeys? = runCatching {
        val keys = keySource.generate()
        vault.saveIdentity(keys)
        keys
    }.getOrNull()

    // ── Modus (§6) ───────────────────────────────────────────────────────────

    fun onMode(frame: P2WMode) {
        if (!WearPairingRules.isValidMode(frame.mode)) {
            logSink("p2w_mode verworfen (unbekannt mod)")
            return
        }
        val mirrorRequested: Boolean
        synchronized(waveLock) {
            currentMode = frame.mode
            if (frame.mode == P2WMode.MODE_MIRROR) {
                // Rückwechsel: Welle zu Ende, RAM leer (Vault bleibt), Besitzer
                // schließt den eigenen Bein — Identity/Registry-Entry bleiben.
                caps.endWave()
                logSink("p2w_mode mirror (own-Bein schließen)")
            } else {
                logSink("p2w_mode own (Eigenständig)")
            }
            mirrorRequested = frame.mode == P2WMode.MODE_MIRROR
        }
        // §6-Callback AUSSERHALB des Monitors (W31-R4 Deadlock-Regel, KDoc
        // [waveLock]): die Brücke hält ihren Monitor und holt dann den Engine-
        // Monitor (beginConnectWave) — die Engine im Monitor → Brücke würde
        // die Überkreuz-Reihenfolge verkleben.
        if (mirrorRequested) onMirrorRequested?.invoke()
    }

    // ── Connect/Enroll/Session (§5 Schritt 5–9, Verband des Uhren-Clients) ──

    /**
     * Connect-Welle eröffnen (Schritt 5): EINE connect_try-Ansage je Welle +
     * der Plan für das Uhren-Relay-Bein. Ohne lebende Welle/vollständigem
     * Stand: null und KEIN Frame (außerhalb der Welle sendet die Uhr nichts).
     */
    fun beginConnectWave(): ConnectPlan? = synchronized(waveLock) {
        val (pairUrl, pairCodeB64) = vault.savedPairConfig() // W31-R4: Paar als EIN Zug
        val url = pairUrl ?: return@synchronized null
        val codeB64 = pairCodeB64 ?: return@synchronized null
        val identity = vault.savedIdentity() ?: return@synchronized null
        if (!caps.waveActive) return@synchronized null
        if (!sendEventOnce(WearPairingRules.STEP_CONNECT_TRY, ok = true, detail = null)) {
            return@synchronized null
        }
        ConnectPlan(vault.deviceId(), url, codeB64, identity.idPubHex, identity.spkPubHex)
    }

    /** Relay-Tor-Ton (X-Bridge-Error-Familie) → ehrliche Ablehnungs-Zeile. */
    fun notifyConnectDenied(detail: String?) {
        synchronized(waveLock) {
            if (!caps.waveActive) return
            if (!WearPairingRules.isValidDetail(detail) || detail == null) {
                logSink("connect_denied mit illegalem detail verworfen")
                return
            }
            sendEventOnce(WearPairingRules.STEP_CONNECT_DENIED, ok = false, detail = detail)
        }
    }

    /** Registry-Entry v2 (eigener Slot) → enrolled (einmal je Welle). */
    fun notifyEnrolled() {
        synchronized(waveLock) {
            if (!caps.waveActive) return
            sendEventOnce(WearPairingRules.STEP_ENROLLED, ok = true, detail = null)
        }
    }

    /**
     * E2E je Agent steht (hello_ack-Verband) → session_active. [L7]: Erst AB
     * DIESER Zeile darf das Uhren-Bein Chat-/Backfill-Verkehr senden — der
     * Rückgabe-Wert (true = gesendet) ist das [L7]-Gate-Signal des
     * Uhren-Relay-Beins (PC-Welle): false = kein Chat-Verkehr.
     *
     * Welle 12 (Jäger2 NIEDRIG→MITTEL, Re-Provision-Fall): die Welle endet
     * nach dem ERFOLG hier — die Kette Provision→Keys→Connect→Session ist
     * vollzogen. Ohne endWave blieb [GuideWaveCaps.sentSteps] gebucht und
     * EINE Re-Provision mit UNVERÄANDERTEM Code hing am
     * `alreadyAnnounced`-Tor tot (keine cfg_received-Zeilen mehr, Handy-Guide
     * ohne ehrliche Zeile). Mit dem Abschluss eröffnet die frische Konfig
     * (auch dieselbe) in [onPairConfig] die NEUE Welle — [L5]-Caps bleiben
     * wellen-lokal (beginWave leert sie), außerhalb einer Welle sendet die
     * Uhr weiterhin keinen Paar-Frame (Re-Connects laufen plan-fresh ohne
     * Engine-Töne).
     */
    fun notifySessionActive(): Boolean {
        synchronized(waveLock) {
            if (!caps.waveActive) return false
            val sent = sendEventOnce(WearPairingRules.STEP_SESSION_ACTIVE, ok = true, detail = null)
            if (sent) {
                caps.endWave()
                logSink("welle endet nach vertrag (session_active) — re-provision eröffnet frisch")
            }
            return sent
        }
    }

    // ── Sende-Verband mit [L5]-Caps ──────────────────────────────────────────

    private fun sendEventOnce(step: String, ok: Boolean, detail: String?): Boolean {
        if (!caps.maySendStep(step)) {
            logSink("w2p_pair_event gesperrt (cap/keine welle): step=$step")
            return false
        }
        transport.sendFrame(
            WireJson.write(
                WireJson.obj(
                    "type" to W2PPairEvent.TYPE,
                    "step" to step,
                    "ok" to ok,
                    "detail" to detail, // null → Feld weggelassen (Gson-Parität)
                ),
            ),
        )
        caps.markStepSent(step)
        return true
    }

    private fun sendKeyPresentOnce(deviceId: String, idPubHex: String, spkPubHex: String): Boolean {
        if (!caps.maySendKeyPresent()) {
            logSink("w2p_key_present gesperrt (cap/keine welle)")
            return false
        }
        transport.sendFrame(
            WireJson.write(
                WireJson.obj(
                    "type" to W2PKeyPresent.TYPE,
                    "deviceId" to deviceId,
                    "ikPubHex" to idPubHex,
                    "spkPubHex" to spkPubHex,
                ),
            ),
        )
        caps.markKeyPresentSent()
        return true
    }
}
