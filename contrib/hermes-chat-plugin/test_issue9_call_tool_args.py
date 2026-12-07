#!/usr/bin/env python3
"""Issue 9 Punkt b — Anruf-Werkzeug-Aufrufdaten (P7 b).

Beweise (Meldereingang issuecomment-7455675051, am Code gegenlesen):
- Der Hermes-Registry-Dispatch (tools/registry.py, Registry.dispatch) ruft
  angemeldete Werkzeug-Funktionen als handler(args_BÜNDEL, **kontext_kwargs).
  Die keyword-signierten Funktionen banden das gesamte Bündel still in
  'reason' — say/expect_answer blieben leer (tts_chunks: 0, stummer Fehler),
  trotzdem klingelte der Anruf und das Werkzeug meldete 'accepted'.
- Test je ohne Fix rot (Bündel→reason verleimt say), mit Fix grün
  (Hülle _flipsi_call_tool_handler verteilt das Bündel, beide Kontrakte).
- Der stille Abbruch in _call_reserve_tts_seq (None → leeres Loop) meldet
  jetzt laut: logger.error + 'tts_error' im Werkzeug-Ergebnis.
"""

import asyncio
import json
import logging
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.modules.setdefault("gateway", None)

import adapter as adapter_mod  # noqa: E402

from test_adapter import (  # noqa: E402
    _establish_session,
    _make_crypto_adapter,
    _Msg,
    _p3_accept_call,
    _phone_frame,
)


# ── Kontrakt-Logik (ohne Adapter, ohne Netz) ─────────────────────────────────


@pytest.fixture()
def aufzeichner(monkeypatch):
    """_flipsi_call_tool_dispatch ersetzen → gemeldete (method, kwargs)."""
    gesehen: list = []

    def _aufzeichnen(method: str, kwargs: dict) -> str:
        gesehen.append((method, dict(kwargs)))
        return json.dumps({"ok": True})

    monkeypatch.setattr(adapter_mod, "_flipsi_call_tool_dispatch", _aufzeichnen)
    return gesehen


def test_call_user_dict_buendel_bindet_say_und_expect_answer(aufzeichner) -> None:
    """Registry-Kontrakt (dict-Bündel als Positional): say/expect_answer
    landen in den Parametern — OHNE Fix würde das Bündel ganz in 'reason'
    verschluckt (say=None, expect_answer=False)."""
    adapter_mod.flipsi_call_user(
        {"reason": "Kurzfrage", "say": "Bin gleich da.",
         "wait_seconds": 120, "expect_answer": True},
        task_id="t-1")  # Kontext-Kwarg fällt weg
    assert len(aufzeichner) == 1
    method, kwargs = aufzeichner[0]
    assert method == "call_user"
    assert kwargs["reason"] == "Kurzfrage"
    assert kwargs["say"] == "Bin gleich da.", \
        "say darf nicht im Bündel-'reason' versanden"
    assert kwargs["expect_answer"] is True


def test_call_user_keyword_kontrakt_unveraendert(aufzeichner) -> None:
    """Älterer Kontrakt handler(**args): Keyword-Aufruf bleibt gleich."""
    adapter_mod.flipsi_call_user(reason="Frage", say="Hallo")
    assert aufzeichner == [("call_user", {
        "reason": "Frage", "say": "Hallo", "chat_id": None,
        "wait_seconds": None, "expect_answer": False})]


def test_call_end_dict_buendel(aufzeichner) -> None:
    adapter_mod.flipsi_call_end({"call_id": "call-abc12345", "chat_id": "c-1"})
    assert aufzeichner == [("call_end",
                            {"call_id": "call-abc12345", "chat_id": "c-1"})]


def test_wrapper_lehnt_fremdes_positional_ab(aufzeichner) -> None:
    """Fehlerklärung statt Stillschweigen: ein Nicht-Dict-Positional wird
    mit klarer TypeError-Meldung abgelehnt (Registry fängt sie → tool_error)."""
    with pytest.raises(TypeError, match="Aufrufkontrakt verletzt"):
        adapter_mod.flipsi_call_user("nur ein string")


# ── Lauter Abbruch am TTS-Chunk-Loop (mit Adapter, Mock-WS) ─────────────────


@pytest.mark.asyncio
async def test_call_user_tts_abbruch_ist_laut(tmp_path, monkeypatch, caplog) -> None:
    """_call_reserve_tts_seq → None (Anrufzustand nicht 'accepted') darf den
    Chunk-Loop NICHT still verlassen: lauter logger.error + 'tts_error' im
    Werkzeug-Ergebnis."""
    a, ws = _make_crypto_adapter(tmp_path)
    await a.connect()
    peer = await _establish_session(a, ws, session_id="i9-tts-sess-0001")
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    # Zustand stirbt unter dem Call: Reserve liefert immer None.
    monkeypatch.setattr(a, "_call_reserve_tts_seq", lambda call_id: None)
    with caplog.at_level(logging.ERROR):
        task = asyncio.create_task(
            a.call_user("Frage", say="Bist du da?"))
        cid = await _p3_accept_call(a, ws, peer)
        result = await asyncio.wait_for(task, timeout=10)
    assert result["ok"] is True
    assert result["tts_chunks"] == 0
    assert "tts_error" in result, \
        "stummer Abbruch ist verboten — Werkzeug muss tts_error melden"
    assert "accepted" in result["tts_error"]
    assert any("TTS-Durchsage" in rec.getMessage() for rec in caplog.records), \
        "logger.error über den Abbruch fehlt"
