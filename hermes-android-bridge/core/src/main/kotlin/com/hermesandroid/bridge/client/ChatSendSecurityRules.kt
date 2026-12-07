package com.hermesandroid.bridge.client

/**
 * W33-SE1/M7: Chat-Sende-Route OHNE stillen Klartext-Rückfall.
 *
 * Befund: sendChat fiel ohne aktive verschlüsselte E2E-Session still auf das
 * unverschlüsselte /chat-Senden zurück — Nachrichten verließen die App im
 * Klartext, ohne dass der Besitzer es sieht. Neuer Vertrag: mit aktiver
 * Session sende ich verschlüsselt; OHNE wird NICHT gesendet, sondern sichtbar
 * fehlgemeldet (Besitzer warten, bis der Handshake wieder steht).
 *
 * Bewusst seiteneffektfrei (Muster HelloAckRouting, 58b5d84) — JVM-testbar.
 */
enum class ChatSendRoute { ENCRYPTED, WAIT_VISIBLE }

fun chatSendRoute(hasActiveE2eSession: Boolean): ChatSendRoute =
    if (hasActiveE2eSession) ChatSendRoute.ENCRYPTED else ChatSendRoute.WAIT_VISIBLE

/** Fehler-Meldung des sichtbaren Verzichts (Klartext-Rückfall bleibt verboten). */
fun chatSendWaitError(): String =
    "Nicht gesendet: keine verschlüsselte Verbindung. Bitte kurz warten (neue Kopplung läuft) und erneut senden."
