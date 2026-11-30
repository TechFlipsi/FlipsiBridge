package com.hermesandroid.bridge.wear

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

/**
 * W30 M1 (Lane W): Uhr-Voice-Recorder (Brief Punkt 3) — MIT GLEICH wie die
 * Handy-Seite (app VoiceMemoRecorder): AAC im M4A-Container (OutputFormat
 * MPEG_4 / Encoder AAC), 96 kbps, 44,1 kHz — der Frame trägt die MIME
 * „audio/mp4“ (exakt Lane P-Konvention; KDoc dort gleich). Eine Aufnahme je
 * Instanz; `stop()` liefert die fertige Datei (null = zu kurz/kein Recorder).
 * Ausgabe: cacheDir/voice_memos (app-privat) — die Datei wird NACH dem Upload
 * gelöscht (Aufrufer-Verantwortung, VM sendVoice-Callback).
 *
 * Bewusst KEIN Streaming auf der Uhr (M1): fertig aufnehmen → W2PVoiceSend +
 * Datei-Kanal (Spec §3).
 */
class WearVoiceRecorder(private val context: Context, private val minDurationMs: Long = MIN_DURATION_MS) {

    companion object {
        /** Mindestlänge (Parität Handy-VoiceMemoRecorder: unter 800 ms = Verwurf). */
        const val MIN_DURATION_MS = 800L

        /** Deckel (kein Endlos-Diktat — Parität Handy: 10 min). */
        const val MAX_DURATION_MS = 10 * 60_000L

        /** KDoc-MIME im W2PVoiceSend-Frame (audio/mp4 — AAC/M4A). */
        const val VOICE_MIME = "audio/mp4"
    }

    private val recordDir = File(context.cacheDir, "voice_memos")

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAtMs: Long = 0

    /** Läuft gerade eine Aufnahme? */
    val isRecording: Boolean get() = recorder != null

    /** Aufnahme starten (IllegalStateException, wenn schon läuft). */
    fun start() {
        check(recorder == null) { "Aufnahme läuft bereits" }
        recordDir.mkdirs()
        val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        val file = File(recordDir, "voice-${System.currentTimeMillis()}.m4a")
        try {
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            // GLEICHE Recorder-Config wie Handy-VoiceMemoRecorder (96 kbps · 44,1 kHz).
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mediaRecorder.setAudioEncodingBitRate(96_000)
            mediaRecorder.setAudioSamplingRate(44_100)
            mediaRecorder.setOutputFile(file.absolutePath)
            mediaRecorder.prepare()
            mediaRecorder.start()
        } catch (e: Exception) {
            runCatching { mediaRecorder.release() }
            file.delete()
            throw e
        }
        recorder = mediaRecorder
        outputFile = file
        startedAtMs = System.currentTimeMillis()
    }

    /**
     * Aufnahme beenden: Rückgabe = fertige AAC/M4A-Datei (null = zu kurz oder
     * kein aktiver Recorder); der Recorder wird IMMER freigegeben (finally).
     */
    fun stop(): File? {
        val mediaRecorder = recorder ?: return null
        val file = outputFile
        val elapsed = System.currentTimeMillis() - startedAtMs
        var failed = false
        try {
            mediaRecorder.stop()
        } catch (e: Exception) {
            failed = true // stop() vor start() oder 0 Bytes → Datei unbrauchbar
        } finally {
            runCatching { mediaRecorder.release() }
            recorder = null
            outputFile = null
        }
        if (failed || file == null || !file.exists() || elapsed < minDurationMs) {
            file?.delete()
            return null
        }
        return file
    }

    /** Verwerfen: Recorder frei + Datei weg. */
    fun cancel() {
        val mediaRecorder = recorder ?: return
        runCatching { mediaRecorder.stop() }
        runCatching { mediaRecorder.release() }
        recorder = null
        outputFile?.delete()
        outputFile = null
    }
}
