"""W34: Sprachen der App-Oberfläche.

Seit dem 08.12.2026 ist die Standard-Fassung (res/values) Englisch; Deutsch liegt
in values-de, weitere Sprachen in values-<Kürzel>. Die wählbaren Sprachen stehen in
AppLanguage.OPTIONS. Dieser Wächter hält fest:
- jede Sprachfassung führt genau die übersetzbaren Namen der Standard-Fassung
  (App: strings.xml und onboarding_multi_server.xml; Uhr: strings.xml),
- je Name stehen dieselben Platzhalter (%1$s …) wie in der Standard-Fassung,
- eine Sprachfassung führt keine als nicht übersetzbar markierten Namen,
- für jede wählbare Sprache (außer Englisch = Standard) gibt es die Fassungen.
"""
import pathlib
import re

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "hermes-android-bridge"
APP = BRIDGE / "app/src/main/res"
WEAR = BRIDGE / "wear/src/main/res"
APP_LANGUAGE = BRIDGE / "app/src/main/kotlin/com/hermesandroid/bridge/i18n/AppLanguage.kt"
STRING = re.compile(r'<string\s([^>]*)name="([^"]+)"([^>]*)>(.*?)</string>', re.S)
PLATZ = re.compile(r"%(?:\d+\$)?[sdf.0-9]*[sdf]")


def _fassung(pfad: pathlib.Path):
    text = pfad.read_text(encoding="utf-8")
    alle, uebersetzbar = {}, {}
    for m in STRING.finditer(text):
        name = m.group(2)
        if name in alle:
            raise AssertionError(f"{pfad}: Name doppelt ({name})")
        alle[name] = m.group(4)
        if 'translatable="false"' not in (m.group(1) + m.group(3)):
            uebersetzbar[name] = m.group(4)
    return alle, uebersetzbar


def _sprachen():
    """Kürzel der wählbaren Sprachen aus AppLanguage.OPTIONS."""
    text = APP_LANGUAGE.read_text(encoding="utf-8")
    consts = dict(re.findall(r'const val (\w+) = "([^"]*)"', text))
    optionen = re.search(r"val OPTIONS = listOf\(([^)]*)\)", text)
    assert optionen is not None, "AppLanguage.OPTIONS nicht gefunden"
    return [consts[n.strip()] for n in optionen.group(1).split(",")], consts


def _pruefe_fassung(standard: pathlib.Path, fassung: pathlib.Path):
    _, soll = _fassung(standard)
    alle, ist = _fassung(fassung)
    assert "translatable=\"false\"" not in fassung.read_text(encoding="utf-8"), (
        f"{fassung}: als nicht übersetzbar markierte Namen gehören nur in die Standard-Fassung"
    )
    fehlt = sorted(set(soll) - set(ist))
    zuviel = sorted(set(ist) - set(soll))
    assert not fehlt, f"{fassung}: fehlen {fehlt[:8]} ({len(fehlt)} Namen)"
    assert not zuviel, f"{fassung}: zu viel {zuviel[:8]}"
    falsch = [n for n in soll if sorted(PLATZ.findall(soll[n])) != sorted(PLATZ.findall(ist[n]))]
    assert not falsch, f"{fassung}: Platzhalter weichen ab bei {falsch[:8]}"


def test_standardfassung_ist_englisch_und_es_gibt_values_en_nicht_mehr():
    alle, _ = _fassung(APP / "values/strings.xml")
    assert alle["language_option_system"] == "System default"
    assert alle["call_action_accept"] == "Accept"
    assert not (APP / "values-en").exists()
    assert not (WEAR / "values-en").exists()


def test_jede_sprachfassung_ist_vollstaendig():
    kuerzel, _ = _sprachen()
    for k in kuerzel:
        if k in ("", "en"):
            continue
        for name in ("strings.xml", "onboarding_multi_server.xml"):
            _pruefe_fassung(APP / "values" / name, APP / f"values-{k}" / name)
        _pruefe_fassung(WEAR / "values/strings.xml", WEAR / f"values-{k}/strings.xml")


def test_jede_waehlbare_sprache_hat_einen_namen_in_eigener_schreibweise():
    alle, _ = _fassung(APP / "values/strings.xml")
    kuerzel, consts = _sprachen()
    for name in ("DE", "EN", "IT", "FR", "ES", "PT", "NL", "PL"):
        assert name in consts, f"Sprache {name} fehlt in AppLanguage"
        assert f"language_option_{consts[name].lower()}" in alle, f"Name für {name} fehlt"
    # Sprachnamen stehen in eigener Schreibweise und wechseln nicht mit der Fassung.
    text = APP / "values/strings.xml"
    for name in ("de", "en", "it", "fr", "es", "pt", "nl", "pl"):
        zeile = re.search(rf'<string [^>]*name="language_option_{name}"[^>]*>', text.read_text(encoding="utf-8"))
        assert zeile and 'translatable="false"' in zeile.group(0), f"Sprachname {name} ist übersetzbar"
    text = APP_LANGUAGE.read_text(encoding="utf-8")
    for name in ("DE", "EN", "IT", "FR", "ES", "PT", "NL", "PL"):
        assert f"{name} -> R.string.language_option_{consts[name].lower()}" in text, (
            f"labelRes führt {name} nicht"
        )


def test_sprachwahl_zeigt_alle_optionen_ueber_labelres():
    karte = (BRIDGE / "app/src/main/kotlin/com/hermesandroid/bridge/ui/components/"
             "LanguageSettingsCard.kt").read_text(encoding="utf-8")
    assert "AppLanguage.labelRes(tag)" in karte
    # Die alte Drei-Wege-Weiche hätte jede neue Sprache als „English“ beschriftet.
    assert "else -> stringResource(R.string.language_option_en)" not in karte
    onboarding = (BRIDGE / "app/src/main/kotlin/com/hermesandroid/bridge/ui/onboarding/"
                  "OnboardingScreens.kt").read_text(encoding="utf-8")
    assert "AppLanguage.SPRACHEN" in onboarding and "AppLanguage.labelRes(tag)" in onboarding
    assert "onb_lang_de" not in onboarding and "onb_lang_en" not in onboarding
