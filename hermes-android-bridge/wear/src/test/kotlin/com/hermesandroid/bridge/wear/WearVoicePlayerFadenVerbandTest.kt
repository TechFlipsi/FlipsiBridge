package com.hermesandroid.bridge.wear

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster-Hammer) — Player-Verband:
 * [WearVoicePlayer.play] läuft von ZWEI Fäden (Bein-Faden: Auto-Play aus dem
 * Voice-Datei-Eingang; Main-Faden: 2. Tap) und [stop] aus drei Richtungen
 * (Completion-Listener, Dispose, Play-Vorabstop). OHNE Monitor: plain
 * slot++-Verlust je Doppel-Zug, Doppel-Release-Verband am MediaPlayer.
 *
 * Hammer: 2 Fäden × 200 Züge (A nur play, B stop/play abwechselnd), je
 * play-Angriff wird die gesamt-Slot-Bilanz geprüft — unter dem Monitor ist
 * slot EXAKT die Summe der Züge (plain ++ verliert sonst Inkrementierungen),
 * Endzustand settle (stop) = isPlaying false; keine Exception.
 * JVM-Norm: android.media.MediaPlayer/AudioAttributes laufen als Subset-Stubs.
 */
class WearVoicePlayerFadenVerbandTest {

    private fun slotOf(player: WearVoicePlayer): Int =
        WearVoicePlayer::class.java.getDeclaredField("slot").let {
            it.isAccessible = true
            it.get(player) as Int
        }

    @Test
    fun `play über zwei fäden — keine exception, slot-bilanz je play-angriff`() {
        val player = WearVoicePlayer(Context())
        val playedByA = AtomicInteger(0)
        val playedByB = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val gate = CountDownLatch(2)
        val rounds = 200

        val a = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                try {
                    if (player.play(byteArrayOf(i.toByte(), 1, 2, 3))) playedByA.incrementAndGet()
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        val b = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                try {
                    player.stop()
                    if (player.play(byteArrayOf(i.toByte(), 4, 5, 6))) playedByB.incrementAndGet()
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        a.start()
        b.start()
        a.join(30_000)
        b.join(30_000)
        assertEquals("Hammer-Fäden ohne Exception", 0, failures.get().toLong())

        // AtomicInteger-Bilanz: beide Fäden haben ALLE Züge geschafft und JEDE
        // slot-Inkrementierung überlebt (kein plain-++-Verlust über die Fäden).
        assertEquals("beide Fäden haben alle Züge geschafft", 400, playedByA.get() + playedByB.get())
        assertEquals("slot == play-Angriffe gesamt (400, kein verlorener ++)",
            400.toLong(), slotOf(player).toLong())

        // Settle: letzter stop räumt die Wiedergabe-Welt ehrlich.
        player.stop()
        assertFalse("nach settle stop keine laufende Wiedergabe", player.isPlaying)
    }
}
