"""W34 (GitHub-Issue 9, Teil A): Sprech-Sprache folgt der SYSTEMSPRACHE.

Code-Wächter ohne Bau (Bau/Emulator folgen am Stand-PC):
(a) die vier TTS-Stellen (ChatSpeechSpeaker Init-Callback + vorleseSpracheSetzen,
    ActionExecutor ensureTts-Callback + speak) lesen die Ziel-Locale über
    VoiceSystemLocale.ziel(context) und enthalten KEIN sprechSprache(
    Locale.getDefault()) bzw. sprechSprache(java.util.Locale.getDefault())
    mehr — die App-Oberflächen-Sprache (AppLanguage/AppLanguageGate verbiegen
    Locale.getDefault per App-Wahl DE/EN) steuert die Sprech-Sprache nicht mehr;
(b) BridgeApplication.onCreate merkt die Prozess-Voreinstellung als ERSTE
    Zeile über VoiceSystemLocale.merkeProzessStart;
(c) AppLanguage.init zieht im Plattform-DE/EN-Zweig die lokale Variable „tag“
    der umgeschriebenen Ablage nach (Anzeige ≠ Ablage war der Zusatzfehler).
"""

import os
import re

_TESTORDNER = os.path.dirname(os.path.abspath(__file__))
_B = os.path.join(
    _TESTORDNER,
    "..",
    "hermes-android-bridge",
    "app",
    "src",
    "main",
    "kotlin",
    "com",
    "hermesandroid",
    "bridge",
)

# Die vier TTS-Stellen, verteilt auf zwei Dateien (je zwei Aufrufe).
_TTS_DATEIEN = (
    ("ui", "chat", "ChatSpeechSpeaker.kt"),
    ("executor", "ActionExecutor.kt"),
)

_ALTES_MUSTER = re.compile(
    r"sprechSprache\(\s*(java\.util\.)?Locale\.getDefault\(\)\s*\)"
)


def _lese(*teile):
    pfad = os.path.join(_B, *teile)
    with open(pfad, encoding="utf-8") as datei:
        return datei.read()


def test_vier_tts_stellen_lesen_noch_die_prozess_voreinstellung_nicht_mehr():
    for teile in _TTS_DATEIEN:
        text = _lese(*teile)
        name = teile[-1]
        assert not _ALTES_MUSTER.search(text), (
            f"{name}: sprechSprache(Locale.getDefault()) ist noch drin"
        )
        assert "VoiceLanguage.sprechSprache(" not in text, (
            f"{name}: direkter VoiceLanguage-Aufruf ist noch drin"
        )


def test_vier_tts_stellen_rufen_voice_system_locale_ziel_auf():
    for teile in _TTS_DATEIEN:
        text = _lese(*teile)
        name = teile[-1]
        anzahl = text.count("VoiceSystemLocale.ziel(")
        assert anzahl == 2, f"{name}: 2 ziel()-Aufrufe erwartet, gefunden {anzahl}"
        assert(
            "import com.hermesandroid.bridge.i18n.VoiceSystemLocale" in text
        ), f"{name}: Import für VoiceSystemLocale fehlt"


def test_bridgeapplication_oncreate_merkt_prozess_start_erst():
    text = _lese("BridgeApplication.kt")
    anfang = text.index("override fun onCreate")
    merker = text.find("merkeProzessStart(", anfang)
    assert merker >= 0, "BridgeApplication.onCreate: merkeProzessStart fehlt"
    # ERSTE Zeile des onCreate-Rumpfs: vor dem Absturzfang (CrashReportStore).
    sturzfang = text.index("CrashReportStore.install")
    assert merker < sturzfang, (
        "BridgeApplication.onCreate: merkeProzessStart muss VOR "
        "CrashReportStore.install stehen (erste Zeile)"
    )


def test_app_language_init_zieht_tag_im_plattform_zweig_nach():
    text = _lese("i18n", "AppLanguage.kt")
    anfang = text.index("fun init(context: Context)")
    ende = text.index("fun set(context: Context, tag: String)")
    init_rumpf = text[anfang:ende]
    assert re.search(r"\btag = lmTag\b", init_rumpf), (
        "AppLanguage.init: im Plattform-DE/EN-Zweig fehlt die Nachziehung "
        "der lokalen Variable tag (= lmTag)"
    )


def test_voice_system_locale_zieldatei_existiert_mit_vereinbarung():
    text = _lese("i18n", "VoiceSystemLocale.kt")
    assert "fun system(context" in text
    assert "fun ziel(context" in text
    assert "fun merkeProzessStart(context: Context)" in text, (
        "merkeProzessStart muss den App-Kontext entgegennehmen — die vier "
        "Sprech-Stellen rufen ziel() ohne eigenen Kontext auf"
    )
    assert "context.applicationContext" in text
    assert "systemLocales" in text
    assert 'TAG = "VoiceSystemLocale"' in text

    voice_language = _lese("i18n", "VoiceLanguage.kt")
    assert(
        "fun ziel(system: Locale?, prozessVoreinstellung: Locale): Locale"
        in voice_language
    ), "VoiceLanguage.ziel(system, prozessVoreinstellung) fehlt"


def test_einheitstest_praeft_ziel_reihenfolge():
    pfad = os.path.join(
        _B, "..", "..", "..", "..", "..", "test", "kotlin", "com",
        "hermesandroid", "bridge", "i18n", "ChatSpeechLanguageTest.kt",
    )
    with open(pfad, encoding="utf-8") as datei:
        text = datei.read()
    assert "VoiceLanguage.ziel(Locale.ITALY, Locale.GERMANY)" in text
    assert "VoiceLanguage.ziel(null, Locale.GERMANY)" in text
    assert "VoiceLanguage.ziel(Locale.US, Locale.GERMANY)" in text
