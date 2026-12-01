package com.hermesandroid.bridge.core

import okhttp3.OkHttpClient

/**
 * W30 M2 S5 (Lane M2-K): Ports des :core — die Seams des RelayClient-Monolithen
 * nach Design-SSOT docs/w30-m2-core-extraction-design.md §3 (3.2 mTLS/HTTP,
 * 3.3 Notifier/Alarm/Prefs/Speech, 3.4 Edition-Flags):
 *
 * - :core = ports-and-adapters (§2): ALLES, was Context/Notification/Alarm-
 *   Manager/SharedPreferences/TTS/BuildConfig braucht, ist ADAPTER im
 *   verbrauchenden App-Modul (:app implementiert die Ports).
 * - Die Android-Zweige von RelayClient (notify*, ReconnectAlarmReceiver, TTS,
 *   Prefs-Adapter, mTLS-decorate) verbleiben :app; die Engine sieht nur diese
 *   Interfaces (§5 S5: RelayClient-Objekt behält Objekt-API und delegiert).
 * - KEIN BuildConfig in :core (§3.4): Editions-/Debug-Zweige laufen als
 *   [RelayEngineConfig]-Flags beim Engine-Bau übergeben.
 *
 * PC-Bau-Welle (§9 offener Punkt): die SIGNATUREN werden beim tatsächlichen
 * Engine-Extraktions-Schritt an den echten Aufrufstellen des 6083-Zeilen-
 * RelayClient verfeinert — je Teil-Extraktion ein Commit mit Voll-Suite-Lauf
 * (dokumentiertes Risiko §7.4; am kibot ohne Gradle bewusst NUR die
 * Port-Interfaces, kein blindes Engine-Body-Verschieben).
 */

/**
 * 3.2 mTLS/HTTP-Port: die Engine sieht nur einen OkHttpClient.Builder→Builder-
 * Umbau; :app injiziert MtlsSupport.decorate (KeyChain/X509 bleibt :app).
 */
fun interface MtlsPort {
    fun decorate(builder: OkHttpClient.Builder): OkHttpClient.Builder
}

/**
 * 3.3 Notifier-Port (Chat/Agentenarbeit/Status): :app baut die Android-
 * Benachrichtigungskanäle (NotificationManager/Channel), die Engine ruft nur.
 */
interface NotifierPort {
    /** Kind des Notifs („chat“/„agent“/„status“), Titel, Body — Klartext. */
    fun notify(kind: String, title: String, body: String)
}

/**
 * 3.3 Alarm-Port (Doze-sicherer Reconnect-Alarm): setExactAndAllowWhileIdle +
 * ReconnectAlarmReceiver (BroadcastReceiver) bleiben :app-Adapter.
 */
interface AlarmPort {
    /** Plant den Reconnect-Alarm (ms ab nun; übersteht Doze). */
    fun scheduleReconnect(delayMs: Long)

    /** Nimmt einen geplanten Reconnect-Alarm zurück (Verbindung lebt). */
    fun cancelReconnect()
}

/**
 * 3.3 Prefs-Port: String-KV statt SharedPreferences (Adapter: PrefsIdentity-
 * Muster, :app bindet den SharedPreferences-Zugriff an).
 */
interface PrefsPort {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

/**
 * 3.3 Speech-Port (Call-TTS-Tor): ChatSpeechSpeaker bleibt :app; die Engine
 * fragt nur ab/startet/stoppt.
 */
interface SpeechPort {
    fun speak(text: String)
    fun stop()
    fun isEnabled(): Boolean
}

/**
 * 3.4 Edition-/Debug-Zweige als Konfig-Flags beim Engine-Bau (:core kennt KEIN
 * BuildConfig) — Werte kommen aus BuildConfig-Auswertung des App-Moduls.
 */
data class RelayEngineConfig(
    val flagFullEdition: Boolean,
    val editionGithub: Boolean,
    val editionPlay: Boolean,
    /** Debug-Färbung (OkHttp-Logs etc.) — nur aus dem debug buildType. */
    val debug: Boolean,
)
