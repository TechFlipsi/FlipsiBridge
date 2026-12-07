package com.hermesandroid.bridge.security

/**
 * SE9 (07.12.2026): Prüffunktion für Bild-Links aus dem Chat — NUR
 * verschlüsselte Adressen (https) dürfen geladen werden, und GAR KEINE
 * Adressen des eigenen Geräts oder des lokalen Netzes (localhost, 127.,
 * ::1, 192.168., 10., 172.16–31, 169.254 link-local, fe80 — SSRF-Schutz:
 * ein Agent-Text soll nie den Heim-Router/Dashboard/lokalen Service
 * abfragen können). Reine Funktion, ohne Android-Deps → JVM-testbar.
 *
 * Befund-Lage (07.12.2026, grep nach http/ImageRequest/Coil/BitmapFactory/
 * URL/download in APP/): die App lädt HEUTE KEINE Bild-Links vom Netz —
 * Chat-Medien kommen als E2E-chunks über das Relay (mediaId, chat.media.enc),
 * Avatare/Wallpaper sind lokale Dateien. Diese Funktion steht bereit an
 * der Stelle, an der ein zukünftiger Bild-Link-Lader zuerst anläuft.
 */
object RemoteImageUrlPolicy {

    /** http(s) + nicht-privat → true. Undefinierbare Adressen = false (fail-closed). */
    fun isAllowed(url: String?): Boolean {
        val candidate = url?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        // Verschlüsselte Adresse erzwingen (http:// Klartext = abgelehnt).
        if (!candidate.startsWith("https://", ignoreCase = true)) return false
        val host = extractHost(candidate) ?: return false
        if (host.isEmpty()) return false
        return !isOwnDeviceOrLocalNetHost(host)
    }

    /** Host aus https-URL heraustrennen (Klammer-IPv6 mit Zone, Port abgetrennt). */
    private fun extractHost(url: String): String? {
        val lower = url.lowercase()
        val sans = lower.substringAfter("://", missingDelimiterValue = "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        if (sans.isEmpty()) return null
        // Klammer-IPv6 (inkl. %zone) VOR der Port-Trennung — sonst schneidet
        // substringBeforeLast(':') mitten im Host.
        return if (sans.startsWith("[")) {
            val inside = sans.substringAfter('[', missingDelimiterValue = "")
                .substringBefore(']')
            if (inside.isEmpty()) null else inside
        } else {
            sans.substringBefore(':') // Port-Teil abtrennen (IPv6 ohne Klammer = unzulässig)
        }
    }

    /** Eigene Kiste / Heim-LAN / Loopback / Link-local — inkl. IPv6-Formen. */
    private fun isOwnDeviceOrLocalNetHost(host: String): Boolean {
        val h = host.lowercase().removePrefix("[")
        if (h == "localhost" || h == "::1" || h == "0.0.0.0" || h.endsWith(".localhost")) return true
        if (h.startsWith("fe80:")) return true                      // Link-local IPv6 (auch mit %zone)
        if (h.startsWith("169.254.")) return true                   // Link-local IPv4
        // IPv4-Präfix-Verband (String-Präfix reicht: private Netze sind Byte-Achsen).
        listOf("127.", "192.168.", "10.").forEach { if (h.startsWith(it)) return true }
        // 172.16.0.0–172.31.255.255: nur über echte Zahlenprüfung sicher.
        if (h.startsWith("172.")) {
            val second = h.split('.').getOrNull(1)?.toIntOrNull() ?: -1
            if (second in 16..31) return true
        }
        // IPv6-Loopback-Parese des eigenen geräts in voller/zusammengezogener Notation.
        if (h.startsWith("::ffff:")) {
            val v4 = h.removePrefix("::ffff:")
            if (v4.startsWith("127.") || v4.startsWith("10.") || v4.startsWith("192.168.")) return true
            val second = v4.split('.').getOrNull(1)?.toIntOrNull() ?: -1
            if (second in 16..31) return true
        }
        return false
    }
}
