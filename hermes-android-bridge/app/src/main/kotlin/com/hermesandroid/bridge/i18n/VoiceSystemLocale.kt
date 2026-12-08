package com.hermesandroid.bridge.i18n

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * W34 (GitHub-Issue 9, Teil A): Quelle der Sprech-Sprache auf der ANDROID-
 * Seite. Die App-Oberflächen-Sprache ([AppLanguage], AppLanguageGate richtet
 * Locale.getDefault per App-Wahl) darf die Sprech-Sprache NICHT mehr steuern
 * — das Vorlesen/Versenden von /speak/Durchsage soll sprechen, was das GERÄT
 * spricht. Alle Aufrufer ([ChatSpeechSpeaker], [ActionExecutor]) holen die
 * Ziel-Locale daher über [ziel] statt direkt Locale.getDefault().
 *
 * Alles fail-soft: ein Fehler beim Locale-Lesen darf TTS nie lahmlegen.
 */
object VoiceSystemLocale {

    /** Protokoll-Tag für die eine Beweis-Zeile am Emulator. */
    private const val TAG = "VoiceSystemLocale"

    /**
     * Voreinstellung zum Prozess-Start (bevor AppLanguage umroutet) —
     * [merkeProzessStart] setzt sie als ERSTE Zeile von BridgeApplication
     * .onCreate; ohne Merkung (Null) gilt Locale.getDefault().
     */
    @Volatile
    private var prozessStartVoreinstellung: Locale? = null

    /**
     * Die beim Prozess-Start geltende Voreinstellung merken — Aufruf als ERSTE
     * Zeile von BridgeApplication.onCreate (siehe oben), BEVOR irgendwelche
     * Locale-Verbiegungen passieren.
     */
    fun merkeProzessStart(locale: Locale) {
        runCatching {
            prozessStartVoreinstellung = locale
        }
    }

    /**
     * Die Systemsprache ehrlich lesen (GitHub-Issue 9, Teil A):
     *
     * - API 33+: [LocaleManager.getSystemLocales] — laut Doku „current system
     *   locales, ignoring app-specific overrides“, also VOR app-spezifischer
     *   Überschreibung; erstes Element, leere Liste → null.
     * - API < 33: hat die App KEINE Oberflächen-Sprache gewählt ([AppLanguage]
     *   steht auf SYSTEM), richtet AppLanguage.wrap Locale.getDefault NICHT
     *   um → [Locale.getDefault] IST die Systemsprache. Hat die App WOHL eine
     *   Wahl, gilt die beim Prozess-Start gemerkte Voreinstellung.
     *
     * Leere/unbrauchbare Sprache („und“-Fallback, Blank) → null (der Aufrufer
     * fällt über [ziel] auf die Prozess-Voreinstellung zurück).
     */
    fun system(context: Context?): Locale? {
        if (Build.VERSION.SDK_INT >= 33) {
            return runCatching {
                context?.getSystemService(LocaleManager::class.java)
                    ?.systemLocales
                    ?.get(0)
                    ?.let { valide(it) }
            }.getOrNull()
        }
        val kandidat = if (AppLanguage.current.value == AppLanguage.SYSTEM) {
            Locale.getDefault()
        } else {
            prozessStartVoreinstellung
        }
        return runCatching { kandidat?.let { valide(it) } }.getOrNull()
    }

    /**
     * Sprech-Sprache als System-Wahl (Reihenfolge „System, sonst Prozess“,
     * rein in [VoiceLanguage.ziel]) — mit EINER Protokollzeile als Emulator-
     * Beweis (Issue 9): Beispiel „TTS-Sprache it (System it-IT, Prozess de-DE)“.
     * Null-Kontext (Aufrufer ohne Context in Reichweite) = kein LocaleManager —
     * fail-soft zurück auf die Prozess-Voreinstellung.
     */
    fun ziel(context: Context?): Locale {
        val system = runCatching { system(context) }.getOrNull()
        val prozess = runCatching { Locale.getDefault() }.getOrDefault(Locale.US)
        val ziel = runCatching { VoiceLanguage.ziel(system, prozess) }
            .getOrDefault(prozess)
        runCatching {
            Log.i(
                TAG,
                "TTS-Sprache ${ziel.toLanguageTag()} " +
                    "(System ${system?.toLanguageTag() ?: "unbekannt"}, " +
                    "Prozess ${prozess.toLanguageTag()})",
            )
        }
        return ziel
    }

    /** „und“/leere Sprache gilt als unbrauchbar (gleiche Regel wie [VoiceLanguage]). */
    private fun valide(locale: Locale): Locale? =
        locale.language?.lowercase()
            ?.takeIf { it.isNotBlank() && it != "und" }
            ?.let { locale }
}
