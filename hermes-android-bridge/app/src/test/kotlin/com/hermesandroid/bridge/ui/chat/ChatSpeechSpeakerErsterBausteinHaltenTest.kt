package com.hermesandroid.bridge.ui.chat

import android.content.Context
import android.os.Bundle
import android.os.Looper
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
 * W33 L20 (Kind 1, Befund: erster Sprachbaustein nach dem App-Start geht
 * verloren): [ChatSpeechSpeaker.enqueue] sprach im Zustand „Initializing"
 * DIREKT an den noch ungebundenen Motor — „not bound to TTS engine", ERROR
 * ungeprüft, Text verloren.
 *
 * Der Test erzwingt die betroffene Ordnung: der Schatten feuert onInit NICHT
 * beim Konstruktor ([ErsterBausteinShadow.__constructor__] hält den Listener
 * zurück), sondern erst auf Kommando ([ErsterBausteinShadow.initFeuern]) —
 * [enqueue] läuft damit zwangsläufig im Zustand „Initializing".
 *
 * OHNE die Korrektur rot: das alte enqueue rief engine.speak noch während
 * „Initializing" (es kehrte nur bei „Failed" zurück) → „speak:42" stand
 * VOR dem Init-Ruf in den Aufrufen. MIT der Korrektur grün: kein speak vor
 * „Ready", danach GENAU 1× (Anruf-Route-Variante eingeschlossen), nach
 * 8-s-Verwerf-Timer und nach [ChatSpeechSpeaker.stopAll] kein speak mehr.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ErsterBausteinShadow::class])
class ChatSpeechSpeakerErsterBausteinHaltenTest {

    /** Ursprüngliche Default-Locale (nach dem Test zurückstellen). */
    private var urspruenglicheLocale: Locale = Locale.US

    @Before
    fun vorbereiten() {
        ErsterBausteinShadow.raeumen()
        ChatSpeechSpeaker.shutdown()
        urspruenglicheLocale = Locale.getDefault()
        Locale.setDefault(Locale.ITALY)
    }

    @After
    fun aufräumen() {
        ChatSpeechSpeaker.shutdown()
        ErsterBausteinShadow.raeumen()
        Locale.setDefault(urspruenglicheLocale)
    }

    @Test
    fun `Baustein waehrend Initialisieren gehalten - dann bei Bereit genau einmal gesprochen`() {
        val context = RuntimeEnvironment.getApplication()

        ChatSpeechSpeaker.ensure(context)

        // Befund-Ordnung: onInit ist ZURÜCKGESTELLT — enqueue läuft jetzt im
        // Zustand „Initializing" (beim Emulator: erste Antwort kurz nach dem
        // App-Start, bevor das Sprachmodul geantwortet hat).
        assertTrue(
            "Der Motor muss im Zustand Initializing sein",
            ChatSpeechSpeaker.state.value is ChatSpeechState.Initializing,
        )

        ChatSpeechSpeaker.enqueue(context, 42L, "Erste Antwort")

        // Herzstück des Befunds: OHNE Korrektur rot — das alte enqueue schickte
        // engine.speak noch während „Initializing" an den ungebundenen Motor.
        assertEquals(
            "Kein speak vor der Bereit; Aufrufe: ${ErsterBausteinShadow.aufrufe}",
            emptyList<String>(),
            ErsterBausteinShadow.spreche(),
        )

        ErsterBausteinShadow.initFeuern(TextToSpeech.SUCCESS)

        assertTrue(
            "Nach dem Init-Ruf muss die Bereit da sein",
            ChatSpeechSpeaker.state.value is ChatSpeechState.Ready,
        )
        // Danach GENAU 1× — der gehaltene Baustein wurde nachgesprochen.
        assertEquals(
            "Der gehaltene Baustein spricht genau einmal; Aufrufe: ${ErsterBausteinShadow.aufrufe}",
            listOf("speak:42"),
            ErsterBausteinShadow.spreche(),
        )
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertEquals("Erste Antwort", Shadows.shadowOf(engine).lastSpokenText)
        // Sprache (vorleseSpracheSetzen) liegt VOR dem Sprechen.
        val sprachIndex = ErsterBausteinShadow.aufrufe.indexOfFirst { it.startsWith("setLanguage:") }
        val sprechIndex = ErsterBausteinShadow.aufrufe.indexOf("speak:42")
        assertTrue(
            "setLanguage(it-IT) muss vor dem Sprechen liegen; Aufrufe: ${ErsterBausteinShadow.aufrufe}",
            sprachIndex >= 0 && sprachIndex < sprechIndex,
        )
    }

    @Test
    fun `Nach dem 8-Sekunden-Verwerf-Timer wird nichts mehr gesprochen`() {
        val context = RuntimeEnvironment.getApplication()

        ChatSpeechSpeaker.ensure(context)
        ChatSpeechSpeaker.enqueue(context, 42L, "Zu spaet")

        // Verwerf-Timer (~8 s) ablaufen lassen — „Ready" kommt NICHT.
        Shadows.shadowOf(Looper.getMainLooper()).runToEndOfTasks()

        ErsterBausteinShadow.initFeuern(TextToSpeech.SUCCESS)

        assertTrue(
            "Nach dem Init-Ruf ist die Bereit da",
            ChatSpeechSpeaker.state.value is ChatSpeechState.Ready,
        )
        assertEquals(
            "Die verlorene Zeit hat den Baustein verworfen; Aufrufe: ${ErsterBausteinShadow.aufrufe}",
            emptyList<String>(),
            ErsterBausteinShadow.spreche(),
        )
    }

    @Test
    fun `Anruf-Baustein wird bei Bereit nachgesprochen - Tonroute-Ruf bricht nichts`() {
        val context = RuntimeEnvironment.getApplication()

        ChatSpeechSpeaker.ensure(context)
        // W25: speakInCall-Chunks halten WÄHREND der Initialisierung.
        ChatSpeechSpeaker.enqueue(context, 7L, "Anruf-Antwort", speakInCall = true)

        assertEquals(emptyList<String>(), ErsterBausteinShadow.spreche())

        ErsterBausteinShadow.initFeuern(TextToSpeech.SUCCESS)

        assertEquals(
            "Der Anruf-Baustein spricht genau einmal nach der Bereit",
            listOf("speak:7"),
            ErsterBausteinShadow.spreche(),
        )
    }

    @Test
    fun `stopAll waehrend Initialisieren verwirft haltende Bausteine`() {
        val context = RuntimeEnvironment.getApplication()

        ChatSpeechSpeaker.ensure(context)
        ChatSpeechSpeaker.enqueue(context, 42L, "Wird gestoppt")

        // Je-Bubble-Stopp (Speaking-Chip-Tap) — darf beim Halten nicht brechen
        // und verwerft den haltenden Baustein (nichts spricht später nach).
        ChatSpeechSpeaker.stopAll()

        ErsterBausteinShadow.initFeuern(TextToSpeech.SUCCESS)

        assertTrue(ChatSpeechSpeaker.state.value is ChatSpeechState.Ready)
        assertEquals(
            "Nach stopAll spricht der Gehaltene nicht; Aufrufe: ${ErsterBausteinShadow.aufrufe}",
            emptyList<String>(),
            ErsterBausteinShadow.spreche(),
        )
    }
}

/**
 * Schatten um TextToSpeech, der die Aufruf-Reihenfolge aufschreibt und onInit
 * ZURÜCKSTELLT (nicht synchron im Konstruktor, nicht in initTts — der Basis-
 * Schatten feuert nie): der Test ruft [initFeuern], wenn er die Betroffene
 * Ordnung (enqueue während „Initializing") erzwingt will. Erbt die normale
 * Führung von [ShadowTextToSpeech] (speak-/Language-Register, Callback-Posts).
 */
@Implements(TextToSpeech::class)
class ErsterBausteinShadow : ShadowTextToSpeech() {

    companion object {
        /** Zurückgestellter Init-Listener (vom Schatten-Konstruktor gehalten). */
        private var listener: TextToSpeech.OnInitListener? = null

        /** Reihenfolge der Aufrufe: „setLanguage:<tag>" / „speak:<utteranceId>". */
        val aufrufe: MutableList<String> = mutableListOf()

        /** Nur die speak-Aufrufe („speak:<utteranceId>") in Reihenfolge. */
        fun spreche(): List<String> = aufrufe.filter { it.startsWith("speak:") }

        /** onInit NACHTRÄGLICH feuern (Befund-Ordnung: ungebunden einreihen). */
        fun initFeuern(status: Int) {
            listener?.onInit(status)
        }

        fun raeumen() {
            listener = null
            aufrufe.clear()
        }
    }

    /**
     * Shadow des 2-Arg-Konstruktors (genau der Konstruktor-Aufruf des
     * Produkts) — hält den Listener ZURÜCK, feuert ihn NICHT (Gegenteil des
     * VorleseSpracheShadow-Musters: hier MUSS „Initializing" bestehen
     * bleiben, bis der Test selbst feuert).
     */
    @Implementation
    protected fun __constructor__(context: Context?, listener: TextToSpeech.OnInitListener?) {
        // Berichtigt (W33 L21 Kind 3): `this.listener` löste auf das private
        // Java-Feld des Basis-Schattens (KT-56386-Konflikt mit der gleich-
        // lautenden Eigenschaft im companion object) — Kompilierfehler.
        // Bewusste Zielwahl: die Eigenschaft DIESES companion object.
        ErsterBausteinShadow.listener = listener
    }

    @Implementation
    override fun setLanguage(loc: Locale): Int {
        aufrufe.add("setLanguage:" + loc.toLanguageTag())
        super.setLanguage(loc)
        // Berichtigt (W33 L21 Kind 3): der Basis-Schatten meldet setLanguage
        // ständig LANG_MISSING_DATA — der Init-Ruf lief dann in den
        // Fehltext-Zweig (fehltextSprachdaten), der in diesem Projekt ohne
        // includeAndroidResources nie auflösen kann
        // (Resources$NotFoundException). Der Test will die Betroffene Ordnung
        // „halten → genau 1× sprechen nach der Bereit" — der Schatten meldet
        // deshalb verfügbare Sprachdaten (LANG_COUNTRY_AVAILABLE).
        return TextToSpeech.LANG_COUNTRY_AVAILABLE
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
