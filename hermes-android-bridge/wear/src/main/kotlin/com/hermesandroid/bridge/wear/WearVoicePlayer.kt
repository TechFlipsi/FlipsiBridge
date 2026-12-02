package com.hermesandroid.bridge.wear

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/**
 * W30 M1 (Lane W): Uhr-Voice-Player (Brief Punkt 3) — 1. Tap = Abspielen,
 * 2. Tap = Stop (KEIN Player-Screen; Roadmap „EIN Screen“). Bytes kommen
 * über den Datei-Kanal (Spec §3) im RAM — Anzeige-Sitzung, KEINE Persistenz:
 * Quelle wird je Wiedergabe in eine Rotier-Temp-Datei im cacheDir geschrieben
 * (MediaPlayer braucht eine Datei/Uri), gelöscht nach Stop/Fehler (fail-soft).
 * Ausgabe Lautsprecher → USAGE_MEDIA (AudioAttributes statt
 * deprecated-Speaker-Streams).
 *
 * Eine Wiedergabe je Instanz; [play] während laufender Wiedergabe = Neustart
 * (Stop + neue Quelle — UI hält den Zustand: ▶/⏹ je [isPlaying]).
 *
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster): EIN Monitor über
 * player/tempFile/slot — die Play-Auslieferung kommt von ZWEI Fäden: der
 * Bein-Faden (Auto-Play aus dem Voice-Datei-Eingang über
 * [WearChatViewModel.onPlayBytes]) und der Main-Faden (2. Tap →
 * [WearChatViewModel.requestPlayback]-Cache-Pfad). Der Media-Completion-
 * Listener ruft [stop] auf dem Player-Faden. Ohne EINEN Monitor: Doppel-
 * Release-Verband, slot-Verlust (plain ++ über Fäden) und kollidierende
 * Temp-Slots.
 */
class WearVoicePlayer(context: Context) {

    companion object {
        /** Rotier-Temp-Dateien (2 Stück — Stop/Neustart ohne Kollision). */
        private const val TEMP_SLOTS = 2
    }

    private val tempDir = File(context.cacheDir, "voice_play").apply { mkdirs() }
    private val playLock = Any()
    private var player: MediaPlayer? = null
    private var tempFile: File? = null
    private var slot = 0

    /** Läuft gerade eine Wiedergabe? */
    val isPlaying: Boolean get() = synchronized(playLock) { player != null }

    /**
     * Bytes abspielen (Lautsprecher); laufende Wiedergabe wird vorweg
     * gestoppt. true = Wiedergabe läuft; false = Start fehlgeschlagen
     * (Datei/Decoder — fail-soft, UI zeigt Stop-Zustand). W31-R4: Monitor
     * über den ganzen Zug — prepare/start sind kurz und joinen nichts (kein
     * Deadlock-Fenster, D1-F2-Regel „Join außerhalb" betraf leg.stop-Joins).
     */
    fun play(bytes: ByteArray): Boolean = synchronized(playLock) {
        stop()
        val file = tempDir.resolve("voice-${++slot % TEMP_SLOTS}.m4a")
        try {
            file.writeBytes(bytes)
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                stop()
            }
            mp.prepare()
            mp.start()
            player = mp
            tempFile = file
            return true
        } catch (e: Exception) {
            runCatching { player?.release() }
            player = null
            file.delete()
            return false
        }
    }

    /** Stoppen: Release + Temp-Datei weg — ALLES fail-soft (kein Crash-Pfad). */
    fun stop() {
        synchronized(playLock) {
            val mp = player ?: run {
                tempFile?.delete()
                tempFile = null
                return
            }
            runCatching { mp.stop() }
            runCatching { mp.release() }
            player = null
            tempFile?.delete()
            tempFile = null
        }
    }
}
