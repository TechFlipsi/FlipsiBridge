package com.hermesandroid.bridge.client

/**
 * W25 ANRUF-TONROUTE (Telefonat-Verband, Part A des Anruf-Konzept-Ausbau):
 * JVM-reine Regel — welches vorhandene Ausgabe-Gerät das GESPRÄCH trägt
 * (Auto-Bluetooth / Kabel-Headset / USB) und ob der Audio-Modus überhaupt
 * wechselt. Die Android-Seite (app/ui/call/CallAudioRoute.kt) wendet die
 * Entscheidung an (AudioManager MODE_IN_COMMUNICATION + setCommunicationDevice
 * bzw. startBluetoothSco); der Ohrhörer bleibt bewusst AUS — ohne externes
 * Gesprächsgerät läuft alles wie bisher über die Medien-Route.
 */
object CallAudioRules {

    /** AudioDeviceInfo-Typen als Int-Konstanten GEPINNT (JVM-testbar, Parität
     *  android.media.AudioDeviceInfo, API-33-Stand). */
    const val TYPE_WIRED_HEADSET = 3        // Kabel-Headset (mit Mikro)
    const val TYPE_WIRED_HEADPHONES = 4     // Kabel-Headphones (ohne Mikro)
    const val TYPE_BLUETOOTH_SCO = 7        // Bluetooth-Freisprechen/Headset (Telefonie-Profil)
    const val TYPE_BLUETOOTH_A2DP = 8       // Bluetooth-Musik (kein Telefonie-Bein nötig)
    const val TYPE_USB_HEADSET = 22         // USB-Headset (API 26+)

    /** Kennzeichnung „kein Gesprächsgerät“ (Medien-Route bleibt). */
    const val NO_DEVICE = 0

    /** Ergebnis der Geräte-Auswahl: Wechsel ja/nein + gewählter Typ + SCO-Bein. */
    data class RouteDecision(
        /** true = Ton-Route auf Gesprächsgerät wechseln (MODE_IN_COMMUNICATION). */
        val switched: Boolean,
        /** Gewählter AudioDeviceInfo-Typ ([NO_DEVICE] = keiner). */
        val deviceType: Int,
        /** true = Bluetooth-Freisprechen → API<31 SCO-Fenster starten. */
        val scoRequested: Boolean,
    )

    /**
     * Auswahl aus den VORHANDENEN Geräte-Typen (AudioDeviceInfo-Bein, das die
     * App am AudioManager sieht): Bluetooth-Freisprechen (SCO) vor Kabel-
     * Headset vor USB. A2DP OHNE SCO zählt bewusst NICHT (BT-Lautsprecher
     * ohne Mikro kann kein Telefonat tragen; ein echtes BT-Headset meldet
     * SCO) — kein Gesprächsgerät → switched = false (Medien-Route bleibt).
     */
    fun deviceDecision(presentTypes: Collection<Int>): RouteDecision {
        val present = presentTypes.toSet()
        val sco = TYPE_BLUETOOTH_SCO in present
        val wired = TYPE_WIRED_HEADSET in present || TYPE_WIRED_HEADPHONES in present
        val usb = TYPE_USB_HEADSET in present
        val type = when {
            sco -> TYPE_BLUETOOTH_SCO
            wired -> if (TYPE_WIRED_HEADSET in present) TYPE_WIRED_HEADSET else TYPE_WIRED_HEADPHONES
            usb -> TYPE_USB_HEADSET
            else -> NO_DEVICE
        }
        return RouteDecision(
            switched = type != NO_DEVICE,
            deviceType = type,
            scoRequested = type == TYPE_BLUETOOTH_SCO,
        )
    }

    /**
     * Rücksetzung am Anruf-Ende/Verlassen: alles zurück, was [deviceDecision]
     * angesteuert hat — Gerät (clearCommunicationDevice, API 31+),
     * SCO-Fenster (stopBluetoothSco, API<31) und MODE_NORMAL.
     * [callWasActive] = true nur, wenn die Gesprächs-Route (oder der Modus)
     * tatsächlich angesetzt war — ohne angesetzten Wechsel räumt die Regel
     * bewusst NICHT (kein Modus-Fingern in fremde Media-Apps hinein).
     */
    data class ResetPlan(
        val clearCommunicationDevice: Boolean,
        val modeNormal: Boolean,
        val stopSco: Boolean,
    )

    fun resetPlan(callWasActive: Boolean): ResetPlan = if (callWasActive) {
        ResetPlan(clearCommunicationDevice = true, modeNormal = true, stopSco = true)
    } else {
        ResetPlan(clearCommunicationDevice = false, modeNormal = false, stopSco = false)
    }
}
