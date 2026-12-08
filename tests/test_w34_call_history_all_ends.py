"""W34 (GitHub-Issue 9, Lauf 3 am Emulator): Der Eintrag eines Anrufs im Verlauf
entsteht am Anruf-ENDE in RelayClient — für ALLE Enden und unabhängig davon,
welches Register eingeblendet ist.

Befund am Emulator: Ein verpasster Anruf blieb ohne Eintrag, solange das
Chat-Register nicht eingeblendet war (seit Issue 9 liegt die Klingelkarte über
allen Registern; vorher schrieb nur der ChatScreen beim Ende). Die Funktion liegt
in der Android-Klasse RelayClient und ist hier nicht lauffähig prüfbar; dieser
Wächter hält die Verdrahtung fest, der funktionale Beweis kommt vom Emulator.
"""
import pathlib

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "hermes-android-bridge"
APP = BRIDGE / "app/src/main/kotlin/com/hermesandroid/bridge"
RELAY = APP / "client/RelayClient.kt"
CHAT = APP / "ui/chat/ChatScreen.kt"


def _function_body(src: str, signature: str) -> str:
    """Von der Signatur bis zur ersten Zeile, die nur die schließende Klammer
    der Funktion auf Funktionsebene trägt."""
    start = src.index(signature)
    end = src.index("\n    }\n", start) + len("\n    }\n")
    return src[start:end]


def test_end_of_call_writes_the_history_entry():
    body = _function_body(RELAY.read_text(encoding="utf-8"), "private fun endCallLocalState(")
    assert "ChatHistoryStore.appendAsync(" in body, (
        "endCallLocalState legt keinen Verlaufs-Eintrag an — Anrufe, die "
        "außerhalb des Chat-Registers enden, hinterließen nichts"
    )
    assert "CallRules.callRecordFor(" in body, (
        "Der Eintrag muss der Regel folgen (Schalter „Anruf-Verlauf aufzeichnen“)"
    )
    assert "callRecordedIds.neu(ended.callId)" in body, (
        "Ohne Merkliste entsteht bei einem doppelt ankommenden Ende ein "
        "zweiter Eintrag"
    )


def test_chat_screen_only_shows_the_end_live():
    src = CHAT.read_text(encoding="utf-8")
    start = src.index("val callRecordedIds: MutableSet<String> = rememberSaveable(")
    block = _function_body(src[start:], "LaunchedEffect(callSession?.phase, callSession?.callId)")
    assert "ChatHistoryStore.appendAsync(" not in block, (
        "Der ChatScreen schreibt den Eintrag noch selbst — Doppel-Schreiber "
        "neben RelayClient"
    )


def test_every_end_path_runs_through_end_call_local_state():
    src = RELAY.read_text(encoding="utf-8")
    assert src.count("endCallLocalState(") >= 7, "Enden fehlen der gemeinsamen Funktion"
    assert "missedCallNeedsTrace" not in src, (
        "Alt-Zweig für die Spur ohne Benachrichtigung bleibt stehen (Doppel)"
    )


def test_old_rule_is_gone_and_ledger_exists():
    for path in list((BRIDGE / "core/src").rglob("*.kt")) + list((BRIDGE / "app/src").rglob("*.kt")):
        assert "missedCallNeedsTrace" not in path.read_text(encoding="utf-8"), str(path)
    rules = (BRIDGE / "core/src/main/kotlin/com/hermesandroid/bridge/client/CallCommitRules.kt").read_text(
        encoding="utf-8"
    )
    assert "class CallRecordLedger" in rules
    assert "@Synchronized" in rules, "Merkliste muss gegen parallele Enden gesichert sein"
