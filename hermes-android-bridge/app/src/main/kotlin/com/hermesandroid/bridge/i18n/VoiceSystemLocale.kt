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
 * — das Vorlesen, /speak und die Durchsage sollen sprechen, was das GERÄT
 * spricht. Alle Aufrufer ([ChatSpeechSpeaker], [ActionExecutor]) holen die
 * Ziel-Locale daher über [ziel] statt direkt Locale.getDefault().
 *
 * Alles fail-soft: ein Fehler beim Locale-Lesen darf TTS nie lahmlegen.
 */
object VoiceSystemLocale {

    /** Protokoll-Tag für die eine Beweis-Zeile am Emulator. */
    private const val TAG = "VoiceSystemLocale"

    /** App-Kontext (beim Prozess-Start gemerkt, siehe [merkeProzessStart]). */
    @Volatile
    private var appKontext: Context? = null

    /**
     * Voreinstellung zum Prozess-Start (bevor die App-Sprachwahl sie umstellt)
     * — [merkeProzessStart] setzt sie als ERSTE Zeile von BridgeApplication
     * .onCreate.
     */
    @Volatile
    private var prozessStartVoreinstellung: Locale? = null

    /**
     * App-Kontext und Prozess-Voreinstellung merken — Aufruf als ERSTE Zeile
     * von BridgeApplication.onCreate, BEVOR die App-Sprachwahl
     * (AppLanguage, AppLanguageGate) Locale.getDefault umstellt.
     */
    fun merkeProzessStart(context: Context) {
        appKontext = context.applicationContext
        prozessStartVoreinstellung = Locale.getDefault()
    }

    /**
     * Die Systemsprache ehrlich lesen (GitHub-Issue 9, Teil A):
     *
     * - API 33+: [LocaleManager.getSystemLocales] — laut Doku „current system
     *   locales, ignoring app-specific overrides“, also VOR app-spezifischer
     *   Überschreibung; erstes Element, leere Liste → kein Treffer.
     * - Ohne Plattform-Antwort (unter API 33, kein Kontext, leere Liste):
     *   Hat die App KEINE Oberflächen-Sprache gewählt ([AppLanguage] steht auf
     *   SYSTEM), IST [Locale.getDefault] die Systemsprache — die App hat sie
     *   nicht umgestellt. Hat die App WOHL eine Wahl, gilt die beim
     *   Prozess-Start gemerkte Voreinstellung.
     *
     * Leere/unbrauchbare Sprache („und“-Fallback, Blank) → null (der Aufrufer
     * fällt über [ziel] auf die Prozess-Voreinstellung zurück).
     */
    fun system(context: Context? = appKontext): Locale? {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                context?.getSystemService(LocaleManager::class.java)?.systemLocales?.get(0)
            }.getOrNull()?.let { valide(it) }?.let { return it }
        }
        return valide(voreinstellung())
    }

    /**
     * Sprech-Sprache als System-Wahl (Reihenfolge „System, sonst Prozess“,
     * rein in [VoiceLanguage.ziel]) — mit EINER Protokollzeile als Emulator-
     * Beweis (Issue 9), Beispiel: „TTS-Sprache it (System it-IT, Prozess en-US)“.
     */
    fun ziel(context: Context? = appKontext): Locale {
        val system = system(context)
        val ziel = VoiceLanguage.ziel(system, voreinstellung())
        Log.i(
            TAG,
            "TTS-Sprache ${ziel.toLanguageTag()} " +
                "(System ${system?.toLanguageTag() ?: "unbekannt"}, " +
                "Prozess ${voreinstellung().toLanguageTag()})",
        )
        return ziel
    }

    /**
     * Rückfall, wenn die Plattform keine Systemsprache hergibt: Hat die App
     * keine Oberflächen-Sprache gewählt, IST die Prozess-Voreinstellung die
     * Systemsprache; sonst der beim Prozess-Start gemerkte Wert.
     */
    private fun voreinstellung(): Locale =
        if (AppLanguage.current.value == AppLanguage.SYSTEM) Locale.getDefault()
        else prozessStartVoreinstellung ?: Locale.getDefault()

    /** „und“/leere Sprache gilt als unbrauchbar (gleiche Regel wie [VoiceLanguage]). */
    private fun valide(locale: Locale): Locale? =
        locale.language?.lowercase()
            ?.takeIf { it.isNotBlank() && it != "und" }
            ?.let { locale }
}
