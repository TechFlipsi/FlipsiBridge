"""W33 (M8, Fund des Gegen-Lesers 07.12.): Annehmen sendet das Anruf-Signal
genau einmal.

Regressionswächter über den Quelltext: acceptCall() trägt das Absenden in die
Senden-Prüfung (callActionCommit) und darf danach NICHT noch einmal senden —
sonst bekommt der Agent call_accepted.enc doppelt. Die Funktion liegt in der
Android-Klasse RelayClient und ist hier nicht lauffähig prüfbar; der
funktionale Beweis (Annehmen am Emulator, eine Anruf-Annahme im
Adapter-Protokoll) steht auf der Stand-PC-Sammelliste.
"""
import pathlib
import re

RELAY = pathlib.Path(__file__).resolve().parents[1] / (
    "hermes-android-bridge/app/src/main/kotlin/com/hermesandroid/bridge/"
    "client/RelayClient.kt")


def _body(src: str, name: str) -> str:
    """Funktionsrumpf von `fun name(` bis zur nächsten Funktion gleicher Ebene."""
    start = src.index(f"    fun {name}(")
    rest = src[start + 1:]
    nxt = re.search(r"\n    fun \w+\(", rest)
    if nxt is None:
        raise AssertionError(f"keine folgende Funktion nach {name}")
    return src[start:start + 1 + nxt.start()]


def _code(body: str) -> str:
    """Nur Code, ohne Zeilenkommentare."""
    return "\n".join(line.split("//", 1)[0] for line in body.splitlines())


def test_acceptcall_sends_accepted_exactly_once():
    src = RELAY.read_text(encoding="utf-8")
    code = _code(_body(src, "acceptCall"))
    assert "callActionCommit(" in code, "Abnehmen ohne Senden-Prüfung (M8)"
    n = code.count("sendCallSignal(CallRules.FRAME_ACCEPTED")
    assert n == 1, (
        f"acceptCall() sendet call_accepted {n}x statt 1x — doppeltes "
        "Anruf-Signal an den Agenten")


def test_decline_and_hangup_send_exactly_once():
    src = RELAY.read_text(encoding="utf-8")
    for name, frame in (("declineCall", "FRAME_DECLINED"),
                        ("hangUpCall", "FRAME_ENDED")):
        code = _code(_body(src, name))
        assert "callActionCommit(" in code, f"{name} ohne Senden-Prüfung (M8)"
        n = code.count(f"sendCallSignal(CallRules.{frame}")
        assert n == 1, f"{name}() sendet {frame} {n}x statt 1x"
