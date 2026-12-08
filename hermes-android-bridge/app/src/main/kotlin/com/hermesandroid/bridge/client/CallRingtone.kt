package com.hermesandroid.bridge.client

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * W34 (Issue 9, Teil B — Klingeln hörbar, spürbar, überall sichtbar):
 * wiederholter Klingelton in der APP (Schleife), weil ein
 * Benachrichtigungs-Kanal nur EINMAL je Einblendung klingelt und sich nach
 * dem ersten Anlegen nicht mehr ändern lässt (siehe CallRingRules-KDoc).
 *
 * Aufbau (Stil-Vorlage CallAudioRoute — alles fail-soft `runCatching`):
 * - Tonquelle: Standard-Klingelton des Geräts
 *   (RingtoneManager.getDefaultUri(TYPE_RINGTONE)); fehlt/leert er, Rückfall
 *   `Settings.System.DEFAULT_RINGTONE_URI`. Beides null → ehrlich false
 *   (kein erfundener Ton), der Rückfall-Kanal mit Kanalton übernimmt
 *   (CallRingRules.kanalId(false)).
 * - Klang-Attribute USAGE_NOTIFICATION_RINGTONE +
 *   CONTENT_TYPE_SONIFICATION (Klingel-Verband, keine Medien-Route).
 * - ab API 28 isLooping = true — danach wiederholt sich der Ton, bis
 *   [stop] ihn beendet (Annahme, Ablehnen, Zeitablauf, Ende, Trennen —
 *   ein Weg geht immer über stopCallRingNotification).
 *
 * Threading: Start/Stop laufen aus RelayClient (Main-Looper-Verband) —
 * MediaPlayer-Takte brauchen keinen eigenen Worker; die Instanz lebt in
 * [aktiv] und wird NUR von start/stop berührt.
 */
object CallRingtone {

    private const val TAG = "CallRingtone"

    /** Die LAUFENDE Player-Instanz (null = keine Schleife). */
    private var aktiv: MediaPlayer? = null

    /**
     * Klingelton-Schleife starten. true = Ton läuft (auch wiederholt);
     * false = nichts läuft (kein Klingelton-Ton-Verband oder Start-Fehl-
     * schlag — der Aufrufer fällt auf den Rückfall-Kanal zurück). Ein
     * zweiter Start beendet den ersten Ton zuerst (keine Doppel-Schleife).
     */
    fun start(context: Context): Boolean {
        stop()
        val uri: Uri? = runCatching {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        }.getOrNull() ?: runCatching {
            Settings.System.DEFAULT_RINGTONE_URI
        }.getOrNull()
        if (uri == null) {
            Log.w(TAG, "ANRUF: kein Klingelton-Ton-Verband — Rückfall-Kanalton")
            return false
        }
        val player = MediaPlayer()
        val gestartet = runCatching {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(context, uri)
            // isLooping gibt es erst ab API 28 (Lint NewApi-Gate): darunter
            // läuft der Ton einmal — der Kanal-Klang ist dort der Rückfall.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                player.isLooping = true
            }
            player.prepare()
            player.start()
            true
        }.getOrDefault(false)
        if (!gestartet) {
            // Fail-soft: halb aufgesetzten Player räumen, kein Ton.
            runCatching { player.release() }
            Log.w(TAG, "ANRUF: Klingelton-Schleife fehlgeschlagen — Rückfall-Kanalton")
            return false
        }
        aktiv = player
        Log.i(TAG, "ANRUF: Klingelton-Schleife läuft (Loop)")
        return true
    }

    /**
     * Schleife beenden und die Instanz vergessen — auf JEDEM Klingel-Ende
     * (Annahme, Ablehnen, Zeitablauf, Ende, Trennen). Ohne laufende
     * Schleife ein No-op (fail-soft).
     */
    fun stop() {
        val player = aktiv
        aktiv = null
        if (player == null) return
        runCatching { if (player.isPlaying) player.stop() }
        runCatching { player.release() }
    }
}
