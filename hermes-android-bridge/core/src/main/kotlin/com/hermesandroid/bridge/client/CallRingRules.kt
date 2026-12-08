package com.hermesandroid.bridge.client

/**
 * W34 (Issue 9, Teil B — Klingeln hörbar, spürbar, überall sichtbar):
 * JVM-reine Regeln des Klingel-Wegs. Der eingehende Anruf klingelte vorher
 * nur als stumme Karte (Kanal „fb_call" ohne Ton, keine App-Schleife) —
 * Issue 9 verlangt Ton + Vibration + Vollbild.
 *
 * WARUM ZWEI Kanal-Kennungen (Grund, aus dem Android-Verhalten GELESEN):
 * ein Benachrichtigungs-Kanal klingt nur EINMAL je Einblendung und lässt
 * sich nach dem ersten Anlegen nicht mehr ändern (setSound danach = No-op).
 * Darum eine NEUE Kennung statt „fb_call": die App spielt den Klingelton
 * selbst als Schleife (CallRingtone) — der Schleifen-Kanal „fb_call_v2"
 * bleibt absichtlich stumm (Ton und Vibrationsmuster enden synchron mit
 * stopCallRingNotification). Läuft die Schleife NICHT (z. B. Start fehl-
 * geschlagen, kein Klingelton-Ton-Verband), fällt der Rückfall-Kanal
 * „fb_call_beep" auf den KANALTON zurück (Standard-Klingelton mit
 * USAGE_NOTIFICATION_RINGTONE) — das Gerät klingelt so oder so.
 */
object CallRingRules {

    /** Schleifen-Kanal: OHNE Kanalton, die App (CallRingtone) spielt die Schleife. */
    const val KANAL_SCHLEIFE = "fb_call_v2"

    /** Rückfall-Kanal: MIT Kanalton (Standard-Klingelton), wenn die Schleife fehlt. */
    const val KANAL_RUCKFALL = "fb_call_beep"

    /**
     * Aktions-Zeichenketten der Klingel-Karte — EIN Ort für Sender
     * (RelayClient, PendingIntent.getBroadcast) und Empfänger
     * (CallActionReceiver, Manifest-Filter). Der Manifest-Eintrag hält dasselbe
     * Literal (Kommentar dort verweist hierher) — Abweichen würde die
     * Aktionen still legen, weil kein passender Filter sie annimmt.
     */
    const val AKTION_ANNEHMEN = "com.hermesandroid.bridge.CALL_ACTION_ACCEPT"
    const val AKTION_ABLEHNEN = "com.hermesandroid.bridge.CALL_ACTION_DECLINE"

    /**
     * Kanal je Klingel-Stand: [schleifeLaueft] = true → die App-Schleife
     * spielt den Ton (Kanal bleibt stumm); false → der Kanal selbst muss
     * klingeln (Rückfall mit Kanalton).
     */
    fun kanalId(schleifeLaueft: Boolean): String =
        if (schleifeLaueft) KANAL_SCHLEIFE else KANAL_RUCKFALL
}
