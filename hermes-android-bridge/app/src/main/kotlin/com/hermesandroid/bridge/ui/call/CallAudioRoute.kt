package com.hermesandroid.bridge.ui.call

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * W25 ANRUF-TONROUTE (Telefonat-Verband, Part A): Solange ein Anruf AKTIV
 * ist, laufen Ton-Ausgabe (TTS) und Mikrofon (Freihand-STT) über die
 * „Gesprächs-Route“ — WENN ein externes Gesprächsgerät vorhanden ist:
 * Bluetooth-Freisprechen (SCO) vor Kabel-Headset vor USB. Gibt es nur Hörer/
 * Lautsprecher, bleibt ALLES wie heute (Medien-Route) — bewusst KEINE
 * Umstellung auf den Ohrhörer.
 *
 * Entscheidungen liegen in [CallRules]/[CallAudioRules] (JVM-getestet); dieses
 * Objekt wendet sie NUR an (AudioManager, alles fail-soft `runCatching` —
 * ein Routing-Fehler darf den Anruf NIE abbrechen):
 * - API 31+: MODE_IN_COMMUNICATION + setCommunicationDevice (Auto-Bluetooth/
 *   Headset/USB als Gesprächsgerät).
 * - API < 31 (minSdk 26): MODE_IN_COMMUNICATION + startBluetoothSco (nur beim
 *   SCO-Freisprechen; Kabel-/USB-Bein braucht das SCO-Fenster nicht).
 * - [release] (Anruf-Ende/Tab-Verlassen): clearCommunicationDevice (API 31+),
 *   stopBluetoothSco (API<31) und MODE_NORMAL — über [CallAudioRules.
 *   resetPlan] mit dem TATSÄCHLICH angesetzten Wechsel (ohne angesetzten
 *   Wechsel räumt die Route bewusst nichts, kein Modus-Fingern in fremde
 *   Media-Apps).
 *
 * Threading: Aufrufe laufen aus der Compose-Bindung (ChatScreen-Phasen-Effekt/
 * DisposableEffect) über den Main-Looper — AudioManager-Takte brauchen keinen
 * eigenen Worker; der Stateflow-Spiegel ist Thread-sicher.
 */
object CallAudioRoute {

    /** TATSÄCHLICH umgeschaltete Route (TTS-/STT-Verband liest das). */
    private val routedFlow = MutableStateFlow(false)

    /** true = der laufende Anruf trägt Ton über ein externes Gesprächsgerät. */
    val routeActive: StateFlow<Boolean> get() = routedFlow

    /** Spiegel-Getter für TTS-/STT-Verpfänden (kein Flow-Sammeln nötig). */
    val isRouted: Boolean get() = routedFlow.value

    /**
     * Gesprächs-Route ansetzen (Anruf → ACTIVE, Main-Looper). false = kein
     * externes Gesprächsgerät ODER Fail-soft-Fehlschlag → Medien-Route bleibt
     * (wie bisher), der Anruf läuft weiter.
     */
    fun apply(context: Context): Boolean {
        val am = audioManager(context) ?: return false
        // API-31-Gate EXPLIZIT (Lint NewApi): unter Android 12 gibt es keine
        // Auswahlliste für Gesprächsgeräte → kein Wechsel (Medien-Route bleibt).
        val candidates: List<AudioDeviceInfo> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.getAvailableCommunicationDevices() }
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            }
        val decision = CallAudioRules.deviceDecision(candidates.map { it.type })
        if (!decision.switched) {
            release(context)  // fail-soft: nichts umschalten, Alt-Restände räumen
            return false
        }
        val device = candidates.first { it.type == decision.deviceType }
        val switched = runCatching {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.setCommunicationDevice(device)
            } else {
                if (decision.scoRequested) runCatching { am.startBluetoothSco() }
                true  // Kabel-/USB-Bein: MODE_IN_COMMUNICATION genügt
            }
        }.getOrDefault(false)
        if (!switched) {
            // Fail-soft: Modus ehrlich zurück (gerade angesetzt), Medien-Route.
            runCatching { am.mode = AudioManager.MODE_NORMAL }
            routedFlow.value = false
            return false
        }
        routedFlow.value = true
        return true
    }

    /**
     * ALLES zurücksetzen (Anruf-Ende/Phasenwechsel/Tab-Verlassen) — fail-soft,
     * idempotent; ohne je angesetzten Wechsel passiert bewusst NICHTS.
     */
    fun release(context: Context) {
        val wasRouted = routedFlow.value
        if (wasRouted) routedFlow.value = false
        val plan = CallAudioRules.resetPlan(wasRouted)
        if (!plan.modeNormal) return
        val am = audioManager(context) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                runCatching { am.stopBluetoothSco() }
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    /** AudioManager fail-soft (Gerät ohne Audio-Service = null, kein Crash). */
    private fun audioManager(context: Context): AudioManager? =
        runCatching {
            context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
}
