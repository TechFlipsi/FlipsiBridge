"""W33-L14: AUTO-END wartet auf das vermutete Ende der Durchsage (adapter.py).

Befund: call_user mit Ansagetext OHNE Antwort-Erwartung schickte die
TTS-Bausteine und legte SOFORT auf (call_end) — die App stoppt die
Sprachausgabe beim Auflegen, die Durchsage wurde vermutlich abgeschnitten.

Fix (diese Tests belegen Rot vor / Grün nach der Korrektur):
- (a) call_end geht erst NACH der geschätzten Sprechwartzeit (Zeichen pro
  Sekunde + Anlaufzeit je Baustein) raus.
- (b) die Wartezeit wächst mit der Textlänge und ist oben begrenzt
  (_CALL_SPEECH_WAIT_MAX_S); env FLIPSI_CALL_SPEECH_CHARS_PER_S übersteuert.
- (c) bricht der Anruf unter der Wartezeit ab (nicht mehr „accepted"),
  ist die Wartezeit sofort zu Ende und es geht KEIN call_end mehr raus.
- (d) ohne Ansagetext und mit Antwort-Erwartung bleibt das Verhalten
  unverändert (kein Warten, kein AUTO-END).
Ohne echte Zeit: call_speech_sleep ist austauschbar.
"""

import asyncio
import json
import os
import sys

import pytest

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)))
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)
import adapter as _adapter  # noqa: E402
from test_adapter import (  # noqa: E402
    _establish_session, _make_crypto_adapter, _phone_frame, _p3_accept_call,
    _Msg)


class _FalscherSchlaf:
    """Kein echtes Warten — Dauer aufzeichnen; optional Zustand drehen."""

    def __init__(self, zustand_drehen=None):
        self.wartezeiten: list[float] = []
        self._zustand_drehen = zustand_drehen  # (adapter, call_id)

    def __call__(self, dauer, *args, **kwargs):
        self.wartezeiten.append(float(dauer))
        if self._zustand_drehen is not None:
            a, cid = self._zustand_drehen
            with a._calls_lock:
                if a._calls.get(cid):
                    a._calls[cid]["state"] = "ended"
        return asyncio.sleep(0)


async def _annahme_mit_durchsage(a, ws, *, expect_answer=False,
                                 say="Der Heizkreis wird geprüft. Bitte warten."):
    """Session + Anruf annehmen + Chunks versenden; call_user-Task + call_id."""
    peer = await _establish_session(a, ws, session_id="w33-l14-sess")
    # Phone-Konversation binden (fail-closed: sonst keine call_invite-Fanouts).
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    task = asyncio.create_task(a.call_user(
        "Durchsage", say=say, expect_answer=expect_answer))
    cid = await _p3_accept_call(a, ws, peer)
    await asyncio.sleep(0.1)  # receive-Loop pumpt (echte Zeit)
    # Chunk-Verarbeitung der Task laufen lassen (ohne echte Zeit).
    for _ in range(30):
        await asyncio.sleep(0)
    await a.drain_bg_tasks()
    return task, peer, cid


def n_call_end(ws):
    return len([f for f in ws.sent if f["type"] == "call_end.enc"])


def n_tts(ws):
    return len([f for f in ws.sent if f["type"] == "chat.reply.enc"])


class TestW33L14CallSpeechWait:

    @pytest.mark.asyncio
    async def test_a_call_end_erst_nach_wartezeit(self, tmp_path) -> None:
        """(a) Auflegen erst NACH geschätzter Sprechdauer (Rot: sofort)."""
        a, ws = _make_crypto_adapter(tmp_path)
        await a.connect()
        schlaf = _FalscherSchlaf()
        a.call_speech_sleep = schlaf
        task, _peer, cid = await _annahme_mit_durchsage(a, ws)
        ergebnis = await asyncio.wait_for(task, timeout=5)
        assert ergebnis["status"] == "ended"
        assert n_tts(ws) >= 1, "Durchsage wurde gesendet"
        assert n_call_end(ws) == 1, "genau ein AUTO-END"
        assert sum(schlaf.wartezeiten) > 0, \
            "AUTO-END ohne jede Sprechwartzeit (abgeschnittene Durchsage)"
        soll = a._call_speech_wait_s(
            "Der Heizkreis wird geprüft. Bitte warten.")
        assert soll > 0
        assert abs(sum(schlaf.wartezeiten) - soll) < 0.1, \
            "gewartet wurde die kalkulierte Dauer, nicht mehr, nicht weniger"
        # Reihenfolge: sämtliche Warte-Schritte VOR dem einzelnen call_end
        # (Schritte auf/unter der Schrittweite, Rest-Schritt am Ende).
        assert max(schlaf.wartezeiten) <= _adapter._CALL_SPEECH_WAIT_STEP_S + 1e-9
        assert a._calls[cid]["state"] == "ended"
        await a.disconnect()

    @pytest.mark.asyncio
    async def test_b_wartezeit_waechst_und_bleibt_grenzt(self, tmp_path) -> None:
        """(b) Wartezeit wächst mit der Textlänge, Obergrenze + env-Klemme.
        (Rot: Berechnung fehlte komplett.)"""
        a, ws = _make_crypto_adapter(tmp_path)
        await a.connect()
        kurz = a._call_speech_wait_s("Erster Satz. Zweiter Satz.")
        lang = a._call_speech_wait_s(
            ("Sehr viel laengere Durchsage mit vielen Saetzen. " * 40))
        assert kurz > 0
        assert lang > kurz, "Wartezeit wächst mit der Textlänge"
        assert lang <= _adapter._CALL_SPEECH_WAIT_MAX_S, \
            "Wartezeit ist oben begrenzt"
        # Ohne Durchsage: kein Warten.
        assert a._call_speech_wait_s(None) == 0.0
        assert a._call_speech_wait_s("") == 0.0
        await a.disconnect()
        # env-Übersteuerung (Muster FLIPSI_CALL_AUTO_END), geklemmt (5..40).
        a2, _ = _make_crypto_adapter(
            tmp_path, {"FLIPSI_CALL_SPEECH_CHARS_PER_S": "5"})
        assert a2.call_speech_chars_per_s == 5.0
        a3, _ = _make_crypto_adapter(
            tmp_path, {"FLIPSI_CALL_SPEECH_CHARS_PER_S": "999"})
        assert a3.call_speech_chars_per_s == _adapter._CALL_SPEECH_CHARS_PER_S_MAX
        a4, _ = _make_crypto_adapter(
            tmp_path, {"FLIPSI_CALL_SPEECH_CHARS_PER_S": "muell"})
        assert a4.call_speech_chars_per_s == \
            _adapter._CALL_SPEECH_CHARS_PER_S_DEFAULT

    @pytest.mark.asyncio
    async def test_c_abbruch_bei_nicht_mehr_accepted(self, tmp_path) -> None:
        """(c) Anruf stirbt unter der Wartezeit → sofortiges Ende, KEIN
        call_end mehr (Rot: call_end ging trotzdem raus)."""
        a, ws = _make_crypto_adapter(tmp_path)
        await a.connect()
        schlaf = _FalscherSchlaf(zustand_drehen=(a, "L14-ABBRUCH"))
        task, _peer, cid = await _annahme_mit_durchsage(a, ws)
        schlaf._zustand_drehen = (a, cid)
        a.call_speech_sleep = schlaf
        ergebnis = await asyncio.wait_for(task, timeout=5)
        assert ergebnis["status"] == "accepted", \
            "abgebrochenes Warten endet NICHT als agentenseitiges 'ended'"
        assert n_call_end(ws) == 0, \
            "nach dem Abbruch kein AUTO-END mehr aufs sterbende Telefon"
        assert a._calls[cid]["state"] == "ended"  # Signal der App
        await a.disconnect()

    @pytest.mark.asyncio
    async def test_d_ohne_say_unverändert(self, tmp_path) -> None:
        """(d) ohne Durchsage: kein Warten, kein AUTO-END — Gesprächsanruf
        bleibt offen, wie bisher."""
        a, ws = _make_crypto_adapter(tmp_path)
        await a.connect()
        schlaf = _FalscherSchlaf()
        a.call_speech_sleep = schlaf
        peer = await _establish_session(a, ws, session_id="w33-l14-sess")
        # Phone-Konversation binden (fail-closed: sonst keine call_invite-Fanouts).
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user("Gespräch", say=None))
        cid = await _p3_accept_call(a, ws, peer)
        # W33-L15: auf das EREIGNIS warten (Annahme vom receive-Loop ver-
        # arbeitet), begrenzt auf 5 s in kleinen Schritten — die feste Zahl
        # von Loop-Takten war zeitweise zu kurz bzw. zu lang.
        frist = asyncio.get_running_loop().time() + 5.0
        while True:
            with a._calls_lock:
                zustand = a._calls[cid]["state"]
            if zustand == "accepted":
                break
            assert asyncio.get_running_loop().time() <= frist, \
                "Anrufannahme wurde nicht innerhalb von 5 s verarbeitet"
            await asyncio.sleep(0.01)
        await a.drain_bg_tasks()
        assert a._calls[cid]["state"] == "accepted", \
            "Anruf ohne say läuft weiter offen"
        assert schlaf.wartezeiten == [], \
            "ohne Durchsage gibt es keine Sprechwartzeit"
        assert n_call_end(ws) == 0, "ohne say nie AUTO-END"
        if task.done():
            assert task.result()["status"] == "accepted", \
                "ohne say endet der Werkzeug-Aufruf (fern) mit 'accepted' – " \
                "kein AUTO-END, der Anruf selbst bleibt offen"
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass
        await a.disconnect()

    @pytest.mark.asyncio
    async def test_d2_expect_answer_unverändert(self, tmp_path) -> None:
        """(d) mit Antwort-Erwartung: Antwort-Pfad wartet auf die App-Sprache
        (answer_wait), NICHT auf die Sprechwartzeit; kein AUTO-END."""
        a, ws = _make_crypto_adapter(tmp_path)
        await a.connect()
        schlaf = _FalscherSchlaf()
        a.call_speech_sleep = schlaf
        peer = await _establish_session(a, ws, session_id="w33-l14-sess")
        # Phone-Konversation binden (fail-closed: sonst keine call_invite-Fanouts).
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say="Erste Frage. Zweite Frage.", expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        await asyncio.sleep(0.1)  # receive-Loop pumpt (echte Zeit)
        for _ in range(30):
            await asyncio.sleep(0)
        await a.drain_bg_tasks()
        with a._calls_lock:
            wert = a._calls[cid].get("answer_fut")
        assert wert is not None, "expect_answer registriert das Antworte-Fenster"
        # App-Sprache IM Anruf → Werkzeug wird als answered aufgelöst.
        fr = _phone_frame(peer, "chat.send.enc", "device-1",
                          {"text": "Alles gut.", "msg_id": "m-antw",
                           "call_id": cid, "spoken": True}, msg_id="m-antw")
        ws.inbox.append(_Msg("TEXT", json.dumps(fr)))
        ergebnis = await asyncio.wait_for(task, timeout=10)
        assert ergebnis["status"] == "answered"
        assert ergebnis["answer"] == "Alles gut."
        assert schlaf.wartezeiten == [], \
            "expect_answer-Pfad bleibt ohne Sprechwartzeit"
        assert n_call_end(ws) == 0, "expect_answer-Pfad: kein AUTO-END"
        await a.call_end(call_id=cid)
        await a.disconnect()
