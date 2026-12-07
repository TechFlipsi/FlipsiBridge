package com.hermesandroid.bridge.ui.chat

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech

/**
 * W33-L17 (Vorlesen-Sprache): das Sprachmodul darf onInit FEUERN, bevor sein
 * Holder-Feld gefüllt ist — das ist dokumentiertes Android-Verhalten (Javadoc
 * des 3-Arg-Konstruktors: „the listener may be called immediately, before
 * TextToSpeech instance is fully constructed“) und triff am Emulator auf:
 * ChatSpeechSpeaker überspringt im Listener sein setLanguage, der Zustand
 * steht trotzdem auf „bereit“, gesprochen wird in der Voreinstellung des
 * Sprachmoduls (am Emulator: Englisch statt Italienisch).
 *
 * Der Test erzwingt genau diese Ordnung: der Schatten feuert onInit SYNCHRONIS
 * noch im Konstruktor ([VorleseSpracheShadow.__constructor__], Shadow des
 * 2-Arg-Konstruktors) — engineRef ist dann noch leer. Danach muss enqueue() die Sprache SELBST unmittelbar vor dem
 * Sprechen setzen: vor jedem „speak“ MUSS „setLanguage(it-IT)“ liegen
 * (App-/Systemsprache Italienisch über Locale.getDefault → VoiceLanguage).
 *
 * Ohne die Korrektur rot: enqueue ruft NUR speak, kein setLanguage — der
 * Sprach-Index bleibt -1. (Der Listener selbst setzt nichts: sein
 * engineRef-Handle war null.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [VorleseSpracheShadow::class])
class ChatSpeechSpeakerVorleseSprachreihenfolgeTest {

    /** Ursprüngliche Default-Locale (nach dem Test zurückstellen). */
    private var urspruenglicheLocale: Locale = Locale.US

    @Before
    fun vorbereiten() {
        VorleseSpracheShadow.raeumen()
        ChatSpeechSpeaker.shutdown()
        urspruenglicheLocale = Locale.getDefault()
        // Italienische Systemsprache = der am Emulator beobachtete Fall.
        Locale.setDefault(Locale.ITALY)
    }

    @After
    fun aufräumen() {
        ChatSpeechSpeaker.shutdown()
        VorleseSpracheShadow.raeumen()
        Locale.setDefault(urspruenglicheLocale)
    }

    @Test
    fun `Sprachmodul feuert zuerst - vor dem Sprechen wird setLanguage(it-IT) gesetzt`() {
        val context = RuntimeEnvironment.getApplication()

        ChatSpeechSpeaker.ensure(context)

        // Befund-Nachweis: onInit lief IM Konstruktor, sein Holder-Feld
        // (engineRef) war noch nicht gesetzt → das Setzen im Listener wurde
        // übersprungen, und der Zustand steht trotzdem auf „bereit“.
        assertTrue(
            "onInit muss VOR dem Füllen des Feldes gelaufen sein (Zustand bereit)",
            ChatSpeechSpeaker.state.value is ChatSpeechState.Ready,
        )

        ChatSpeechSpeaker.enqueue(context, 42L, "Buongiorno")

        val reihenfolge = VorleseSpracheShadow.aufrufe
        val sprachIndex = reihenfolge.indexOfFirst { it.startsWith("setLanguage:") }
        val sprachIndexSicher = sprachIndex.coerceAtLeast(0)
        assertEquals(
            "Die Zielsprache muss it-IT sein; Aufrufe: $reihenfolge",
            "setLanguage:it-IT",
            reihenfolge.getOrNull(sprachIndexSicher),
        )
        val sprachStellen = reihenfolge.indexOf("speak:42")
        assertTrue(
            "setLanguage(it-IT) muss VOR dem Sprechen liegen; Aufrufe: $reihenfolge",
            sprachIndex >= 0 && sprachIndex < sprachStellen,
        )
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertEquals(
            "Die Bubble wurde vorgelesen (Fehler beim Setzen blockiert nichts)",
            "Buongiorno",
            Shadows.shadowOf(engine).lastSpokenText,
        )
    }
}

/**
 * Schatten um TextToSpeech, der die Aufruf-Reihenfolge aufschreibt und die
 * Race-Ordnung „onInit noch IM Konstruktor“ erzwingt. Erbt die normale
 * Führung von [ShadowTextToSpeech] (speak/Language-Register, Callback-Posts).
 */
@Implements(TextToSpeech::class)
class VorleseSpracheShadow : ShadowTextToSpeech() {

    companion object {
        /** Reihenfolge der Aufrufe: „setLanguage:<tag>“ / „speak:<utteranceId>“. */
        val aufrufe: MutableList<String> = mutableListOf()

        fun raeumen() {
            aufrufe.clear()
        }
    }

    /**
     * Robolectric 4.11.1: der initTts-Override allein kann den Listener NICHT
     * synchron feuern — die echte Konstruktorkette (2-Arg → 3-Arg → 5-Arg →
     * privater 7-Arg mit initTts) läuft über die Delegierungen des
     * instrumentierten <init> VOR dem Shadow-Dispatch des 5-Arg-Konstruktors,
     * in dem der Basis-Schatten sein listener-Feld setzt. Beim initTts-Aufruf
     * ist getOnInitListener() deshalb null.
     *
     * Der Shadow des 2-Arg-Konstruktors (genau der Konstruktor-Aufruf des
     * Produkts) feuert onInit(SUCCESS) daher SYNCHRONIS am ENDE des
     * Konstruktors: die echte Kette ist gelaufen, das Holder-Feld des
     * Produkts (engineRef/tts) ist noch leer — beobachtete und dokumentierte
     * Android-Ordnung (Javadoc des 2-Arg-Konstruktors).
     */
    @Implementation
    protected fun __constructor__(context: Context?, listener: TextToSpeech.OnInitListener?) {
        listener?.onInit(TextToSpeech.SUCCESS)
    }

    /**
     * Vor dem 2-Arg-Dispatch feuert der echte initTts-Aufruf beim
     * Basis-Schatten (Listener-Feld dort noch unverändert) — falls die
     * Shadow-Auswahl ihn je mit gesetztem Listener erreicht, feuert er
     * ebenfalls synchron; beides endet im Zustand Ready des Produkts.
     */
    @Implementation
    protected override fun initTts(): Int {
        getOnInitListener()?.onInit(TextToSpeech.SUCCESS)
        return super.initTts()
    }

    @Implementation
    override fun setLanguage(loc: Locale): Int {
        aufrufe.add("setLanguage:" + loc.toLanguageTag())
        return super.setLanguage(loc)
    }

    @Implementation
    override fun speak(
        text: CharSequence,
        queueMode: Int,
        params: Bundle?,
        utteranceId: String?,
    ): Int {
        aufrufe.add("speak:" + (utteranceId ?: ""))
        return super.speak(text, queueMode, params, utteranceId)
    }
}
