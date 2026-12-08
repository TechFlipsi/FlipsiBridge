package com.hermesandroid.bridge

import android.app.Application
import com.hermesandroid.bridge.auth.PairingManager
import com.hermesandroid.bridge.crash.CrashReportStore
import com.hermesandroid.bridge.i18n.VoiceSystemLocale
import com.hermesandroid.bridge.client.RelayClient
import com.hermesandroid.bridge.model.DeviceCapabilities
import com.hermesandroid.bridge.power.WakeLockManager
import com.hermesandroid.bridge.server.BridgeServer
import com.hermesandroid.bridge.server.ServerProfiles
import com.hermesandroid.bridge.ui.assistant.AssistantBubbleService

class BridgeApplication : Application() {
    companion object {
        lateinit var instance: BridgeApplication
            private set
    }

    override fun onCreate() {
        // W34 (Issue 9, Teil A): Sprech-Sprache — die Voreinstellung zum
        // Prozess-Start SOFORT merken (BEVOR AppLanguage/AppLanguageGate
        // Locale.getDefault auf die App-Oberflächen-Sprache umrouten);
        // VoiceSystemLocale.system liest bei gewählter App-Sprache genau
        // dieses gemerkte Locale (AppLanguage.init-Korrektur ist Teil dieses
        // Commits).
        VoiceSystemLocale.merkeProzessStart(java.util.Locale.getDefault())
        // W33-P7e: Absturzfang SO FRÜH wie möglich — VOR allen eigenen
        // Initialisierungen, damit auch ein Absturz beim Start erfasst wird.
        // Der Fang darf nicht abstürzen (alle Schritte in try/catch), schreibt
        // schnell (eine geschwärzte Datei) und ändert das Systemverhalten
        // danach nicht (bisheriger Handler läuft wie bisher).
        try {
            CrashReportStore.install(this)
        } catch (_: Throwable) {
        }
        super.onCreate()
        instance = this
        PairingManager.init(applicationContext)
        DeviceCapabilities.init(applicationContext)
        WakeLockManager.init(applicationContext)
        // FlipsiBridge-Fix (v0.9.2): CapabilityGate initialisieren — ohne init() ist prefs null,
        // alle Schalter lesen/kein Speichern (Alles nach App-Neustart wieder AUS, Gate lahmgelegt).
        com.hermesandroid.bridge.security.MtlsSupport.init(applicationContext)
        com.hermesandroid.bridge.security.CapabilityGate.init(applicationContext)
        // Drill-Fund #2: Hartkodierter Port crash die zweite Edition mit
        // BindException, wenn beide parallel laufen (z. B. github + play am
        // selben Gerät). Play-Edition weicht daher um +1 aus.
        val bridgePort = if (BuildConfig.APPLICATION_ID.endsWith(".play")) 8766 else 8765
        try {
            BridgeServer.start(port = bridgePort)
        } catch (t: Throwable) {
            // Issue 8: ein Startfehler darf den App-Start nie killen (sonst
            // Absturz, bevor etwas erscheint). Protokollieren und weiter — der
            // lokale Dienst gilt als nicht verfügbar; BridgeServer.start hält
            // seinen server-Zustand je nach Stufe selbst konsistent.
            try {
                android.util.Log.w(
                    "BridgeApplication",
                    "BridgeServer-Start fehlgeschlagen (Port $bridgePort): ${t.message}",
                )
            } catch (_: Throwable) {
            }
        }

        // Initialize relay client and auto-connect if previously configured
        RelayClient.init(applicationContext)
        // W4-D (Lane D): Profil-Store NACH RelayClient.init (Migration liest
        // serverUrl) und VOR autoConnect (Letzt-Verbunden-Tracker braucht die
        // Anmeldung vor dem ersten onOpen) — A6 legt ihn an, A7 verwaltet.
        ServerProfiles.init(applicationContext)
        // v0.11.0: UI-Status-Quelle (StateFlows) nach RelayClient-Init anmelden;
        // hält KEINE Activity-Referenz (Leak-Fix R11).
        com.hermesandroid.bridge.ui.BridgeStatus.init()
        RelayClient.autoConnect()
        // W30 M1 (Lane P): Wear-Sync-Engine (Mitgelt-Modus) — Snapshot/Delta/
        // PIN-Spiegel + Transporte (DataLayer/Tcp-Drill). Fail-soft wie der
        // AssistantBubbleService-Zweig: ein Wear-Fehler hält den App-Start nie.
        runCatching { com.hermesandroid.bridge.wear.WearSyncEngine.start(applicationContext) }
        // W16 (Fixliste-Punkt 26): Update-Check beim App-Start (kein Download/
        // Install mehr — nur Info-Push; intern 24h-Fenster + Dedupe je Version).
        com.hermesandroid.bridge.files.UpdateCheck.afterAppStart(this)
        // W22 MERGE-2 (B-Hook 3): Blasen-Rückweg nach App-Start — der
        // persistierte Wunsch (isDesired) startet den Dienst sofort wieder,
        // fail-soft (runCatching; start() prüft die Overlay-Freigabe selbst
        // und fragt KEINE Permission automatisch an → der Nutzer-Weg bleibt
        // der Toggle/Permission-Flow in den Einstellungen).
        if (AssistantBubbleService.isDesired(this)) {
            runCatching { AssistantBubbleService.start(this) }
        }
    }
}
