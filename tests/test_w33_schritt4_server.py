"""W33 Schritt 4 (Server): Korrekturen im Adapter (contrib/hermes-chat-plugin/adapter.py).

Befunde (w33-goal.md, am Code gegenlesen) je Fix mit Rot/Grün-Test:
- M1 call_end: „Aufgelegt" (Zustand + wartende Futures) wird ERST vermerkt,
  NACHDEM ein call_end-Frame ein Gerät wirklich erreicht hat; Fehlschlag
  kehrt mit ok:False zurück und der Anruf bleibt offen (das Handy klingelt
  weiter, ein Wiederversuch ist möglich).
- M10 emit_cron_status: nur wenn JEDES Fan-out-Frame (je Geräte-Session)
  durchging, gilt der Stand als gesendet (_cron_sent_fp) — Teil-Fehlschläge
  lässt der Refresh-Loop wiederaufholen.
- N1 _cancel_cron_side_tasks: Neben-Abläufe der Cron-Steuer (_cron_ctrl_tasks/
  _cron_remove_tasks) werden je Verbindungswechsel beendet (disconnect) statt
  als stale Tasks gegen die tote/weitere WS zu feuern; der Reconnect-Pfad im
  Frame-Loop hat dieselbe Räumung vor dem WS-Neuaufbau (am Code, nicht im Test).
- M3 _gateway_history_entries: der gecachte nur-lesende SessionDB-Zugriff wird
  nach einem Fehler verworfen (self._backfill_state_db = None) — der nächste
  Versuch öffnet die Datenbank neu, sonst bleibt der Verlauf leer bis Neustart.
- M2 _schedule: beendete Hintergrund-Tasks werden beim Scheduling geräumt —
  die Liste wächst nicht mehr ohne Ende (Parität zu den Cron-Steuer-Tasks).
- N2 (nur Vermutung, AM CODE GEPRÜFT — kein Befund): die Einladungs-Aushandlung
  ist BEWUSST ein Einmal-Code-Start (_invite_exchange verbraucht den Code mit
  „nie wiederverwendet" und sichert den dauerhaften Token); Reconnects laufen
  regulär mit dem Token (invite_mode = invite UND kein Token). Kein Fix.
"""

import asyncio
import json
import os
import sys

import pytest

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                     "..", "contrib", "hermes-chat-plugin")
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402
from test_adapter import (  # noqa: E402
    make_adapter,
    _establish_session,
    _Msg,
    _phone_frame,
)


def _msg(peer, frame_type, wire_chat, payload, clear=None, msg_id=None):
    return _Msg("TEXT", json.dumps(_phone_frame(
        peer, frame_type, wire_chat, payload, clear=clear, msg_id=msg_id)))


async def _establish_device_session(a, ws, session_id, device_id):
    """Handshake mit device_id-Stempel (B3) — je Gerät ein eigener Slot in
    der Session-MAP (2 Geräte-Frames für den M10-Fan-out-Test)."""
    from adapter import PhoneCryptoPeer
    identity = a._identity
    peer = PhoneCryptoPeer(a.agent_id, identity["identity_pub"],
                           identity["prekey_pub"])
    hello = peer.make_hello(session_id)
    hello["device_id"] = device_id
    a._dispatch_frame(hello)
    await a.drain_bg_tasks()
    ack = next(f for f in reversed(ws.sent)
               if f["type"] == "crypto.hello_ack" and f["session_id"] == session_id)
    peer.consume_ack(ack)
    return peer


class TestW33M1CallEndNachSenden:
    @pytest.mark.asyncio
    async def test_aufgelegt_erst_nach_erfolgreichem_senden(self, tmp_path):
        """M1: Scheitert das call_end-Send (WS tot), bleibt der Anruf offen
        (Ring-State + wartender call_user) und call_end meldet ok:False."""
        a, ws = make_adapter({
            "FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json"),
            "FLIPSI_CALL_RING_TIMEOUT": "10",
        })
        await a.connect()
        peer = await _establish_session(a, ws, session_id="w33-m1-sess")
        # Chat-Bindung (Parität der Call-Tests: call_user braucht den Ziel-Chat).
        ws.inbox.append(_msg(peer, "chat.send.enc", "device-1",
                             {"text": "hallo", "msg_id": "m-bind"},
                             msg_id="m-bind"))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user("Kurztest", say=None))
        await asyncio.sleep(0.2)
        invite = next(f for f in ws.sent if f["type"] == "call_invite.enc")
        cid = invite["call_id"]
        ws.inbox.append(_msg(peer, "call_ringing.enc", "device-1", {},
                             clear={"call_id": cid}))
        await asyncio.sleep(0.05)
        assert a._calls[cid]["state"] == "ringing"

        # Senden AN ans Handy scheitert → NICHT „Aufgelegt":
        ws.fail_types = {"call_end.enc"}
        res = await a.call_end(call_id=cid)
        assert res.get("ok") is False, "Fehlschlag wird zurückgemeldet"
        assert a._calls[cid]["state"] == "ringing", \
            "Anruf bleibt offen (Handy klingelt weiter)"
        assert not task.done(), "wartender Ring-Waiter wird NICHT als ended geweckt"
        assert not [f for f in ws.sent if f["type"] == "call_end.enc"]

        # Wiederholung (WS wieder lebendig) → jetzt vermerken + wecken.
        ws.fail_types.clear()
        res2 = await a.call_end(call_id=cid)
        assert res2.get("ok") is True and res2.get("status") == "ended"
        assert a._calls[cid]["state"] == "ended"
        result = await asyncio.wait_for(task, timeout=5)
        assert result["status"] == "ended", "Ring-Waiter wacht jetzt als ended auf"
        await a.disconnect()


class TestW33M10CronStatus:
    @pytest.mark.asyncio
    async def test_teilfehler_gilt_nicht_als_gesendet(self, tmp_path):
        """M10: Zwei Geräte-Sessions, Frame 2 scheitert → Return False und
        _cron_sent_fp bleibt auf dem Alt-Stand (Refresh holt nach)."""
        a, ws = make_adapter({
            "FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json"),
        })
        await a.connect()
        await _establish_device_session(a, ws, "w33-m10-a", "device-a")
        await _establish_device_session(a, ws, "w33-m10-b", "device-b")
        assert len(a._device_sessions()) == 2
        marker = {"jobs": [], "w33": True}
        a._cron_status_payload = lambda: dict(marker)
        real_send = a._send_json
        state = {"n": 0}

        async def flaky(env):
            state["n"] += 1
            if state["n"] == 2:
                raise RuntimeError("teilausfall")
            return await real_send(env)

        a._send_json = flaky
        ok = await a.emit_cron_status()
        assert state["n"] == 2, "Fan-out versuchte BEIDE Geräte-Frames"
        assert ok is False, "Teil-Fehlschlag zählt nicht als gesendet"
        fp = a._cron_fingerprint(marker)
        assert a._cron_sent_fp != fp, "Change-Detect-Band bleibt stehen"

        ok2 = await a.emit_cron_status()
        assert ok2 is True, "Volldurchgang gilt als gesendet"
        assert a._cron_sent_fp == fp
        await a.disconnect()


class TestW33N1CronNebenlaeufe:
    @pytest.mark.asyncio
    async def test_disconnect_beendet_cron_nebenlaeufe(self, tmp_path):
        """N1: disconnect räumt die Cron-Steuer-Tasks (remove/ctrl) ab —
        dieselbe Räumung läuft am Reconnect-Pfad im Frame-Loop vor dem
        WS-Neuaufbau."""
        a, ws = make_adapter({})
        started = asyncio.Event()

        async def laeuft():
            started.set()
            await asyncio.sleep(30)

        loop = asyncio.get_running_loop()
        t_ctrl = loop.create_task(laeuft())
        t_remove = loop.create_task(laeuft())
        a._cron_ctrl_tasks.append(t_ctrl)
        a._cron_remove_tasks.append(t_remove)
        await started.wait()
        await a.disconnect()
        assert t_ctrl.cancelled(), "Ctrl-Nebenlauf beim Verbindungswechsel beendet"
        assert t_remove.cancelled(), "Remove-Nebenlauf beim Verbindungswechsel beendet"
        assert a._cron_ctrl_tasks == [] and a._cron_remove_tasks == []

    @pytest.mark.asyncio
    async def test_raeumung_traegert_beendete(self, tmp_path):
        """N1: beendete Tasks stören die Räumung nicht (fail-soft)."""
        a, ws = make_adapter({})

        async def schnell():
            await asyncio.sleep(0.01)

        fertig = asyncio.get_running_loop().create_task(schnell())
        a._cron_ctrl_tasks.append(fertig)
        await asyncio.sleep(0.05)
        await a._cancel_cron_side_tasks()
        assert fertig.done() and not fertig.cancelled()
        assert a._cron_ctrl_tasks == []


class TestW33M3VerlaufsCache:
    def test_cache_nach_fehler_erneuert(self, monkeypatch):
        """M3: Fehler am gecachten DB-Zugriff → Cache verworfen, nächster
        Versuch öffiert frisch und liefert den Verlauf."""
        class GoodDB:
            def __init__(self, path, read_only=False):
                assert read_only is True

            def find_session_by_origin(self, *, platform, chat_id):
                return "sess-1"

            def get_messages(self, session_id, latest=True, limit=200):
                return [{"role": "user", "content": "Hallo Agent",
                         "timestamp": 1700.5}]

        class StaleDB:
            def find_session_by_origin(self, *a, **k):
                raise RuntimeError("veralteter/gebrochener Zugriff")

        fake = type(sys)("hermes_state")
        fake.SessionDB = GoodDB
        fake._default_db_path = lambda: "/tmp/w33-m3-does-not-matter.db"
        monkeypatch.setitem(sys.modules, "hermes_state", fake)
        a, ws = make_adapter({"FLIPSI_PHONE_PIN_FILE": "/tmp/w33m3pins.json"})
        a._backfill_state_db = StaleDB()
        assert a._gateway_history_entries("flipsi-phone-1a2b3c4d", 10) is None
        assert a._backfill_state_db is None, \
            "Cache nach Fehler erneuert (nicht eingefroren bis Neustart)"
        rows = a._gateway_history_entries("flipsi-phone-1a2b3c4d", 10)
        assert rows is not None and [r["text"] for r in rows] == ["Hallo Agent"]
        assert a._backfill_state_db is not None


class TestW33M2HintergrundRaumung:
    @pytest.mark.asyncio
    async def test_beendete_tasks_fliegen_beim_scheduling(self, tmp_path):
        """M2: die Hintergrund-Liste wächst nicht ohne Ende — beendete Tasks
        sind beim nächsten _schedule weg."""
        a, ws = make_adapter({})

        async def schnell():
            await asyncio.sleep(0.01)

        fertig = asyncio.get_running_loop().create_task(schnell())
        a._bg_tasks = [fertig]
        await asyncio.sleep(0.05)
        assert fertig.done()
        a._schedule(schnell())
        assert len(a._bg_tasks) == 1, "beendeter Task wurde geräumt"
        assert fertig not in a._bg_tasks
        await a.drain_bg_tasks()
        assert a._bg_tasks == []
