package com.hermesandroid.bridge.client

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
 *   (RingtoneManager.getDefaultUri(TYPE_RINGTONE)); fehlt er, Rückfall
 *   `Settings.System.DEFAULT_RINGTONE_URI`. Beides null → ehrlich false
 *   (kein erfundener Ton), der Rückfall-Kanal mit Kanalton übernimmt
 *   (CallRingRules.kanalId(false)).
 * - Klang-Attribute USAGE_NOTIFICATION_RINGTONE + CONTENT_TYPE_SONIFICATION
 *   (Klingel-Verband, keine Medien-Route).
 * - Der Ton wiederholt sich (MediaPlayer.setLooping), bis [stop] ihn
 *   beendet (Annehmen, Ablehnen, Zeitablauf, Ende, Trennen — jeder dieser
 *   Wege läuft über stopCallRingNotification).
 * - Sicherheits-Stopp: Sollte keiner dieser Wege greifen, endet der Ton
 *   hinter dem Klingel-Fenster von selbst (siehe [SICHERHEITS_NACH_MS]).
 *
 * Threading: Start/Stop laufen aus RelayClient (IO-Verband) — die Instanz
 * lebt in [aktiv] und wird NUR von start/stop berührt.
 */
object CallRingtone {

    private const val TAG = "CallRingtone"

    /** Die LAUFENDE Player-Instanz (null = keine Schleife). */
    private var aktiv: MediaPlayer? = null

    /** Der zur laufenden Schleife gehörende Sicherheits-Stopp (null = keiner). */
    private var sicherheitsStopp: Runnable? = null

    /**
     * Klingel-Fenster der App (CallRules.RING_TIMEOUT_MS) plus Luft: Bis hierhin
     * muss ein Klingel-Endeweg den Ton beendet haben. Tut er es nicht, endet die
     * Schleife hier von selbst — ein Klingeln, das niemand beenden kann, darf
     * es nicht geben.
     */
    private val SICHERHEITS_NACH_MS = CallRules.RING_TIMEOUT_MS + 15_000L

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
            player.isLooping = true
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
        // Sicherheits-Stopp NUR für diese Instanz: ist inzwischen eine andere
        // Schleife gestartet, gehört der Ton ihr (aktiv !== player) und dieser
        // Lauf endet ohne Wirkung.
        val stopp = Runnable {
            if (aktiv === player) {
                Log.w(TAG, "ANRUF: Klingel-Schleife Sicherheits-Stopp — kein Klingel-Endeweg gegriffen")
                stop()
            }
        }
        sicherheitsStopp = stopp
        Handler(Looper.getMainLooper()).postDelayed(stopp, SICHERHEITS_NACH_MS)
        Log.i(TAG, "ANRUF: Klingelton-Schleife läuft (Loop)")
        return true
    }

    /**
     * Schleife beenden und die Instanz vergessen — auf JEDEM Klingel-Ende
     * (Annehmen, Ablehnen, Zeitablauf, Ende, Trennen). Ohne laufende
     * Schleife ein No-op (fail-soft).
     */
    fun stop() {
        sicherheitsStopp?.let { Handler(Looper.getMainLooper()).removeCallbacks(it) }
        sicherheitsStopp = null
        val player = aktiv
        aktiv = null
        if (player == null) return
        runCatching { if (player.isPlaying) player.stop() }
        runCatching { player.release() }
    }
}
