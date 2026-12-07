# -*- coding: utf-8 -*-
"""W33-N5: Ersatz einer Geräte-Verbindung bricht nur DIESES Gerät ab.

Befund (am Code belegt): _fail_inflight leerte state.pending und
state.streams als Ganzes — der Ersatz-Handshake EINES Geräts
(„device connection replaced“, /ws-Handler) brach damit auch die offenen
Vorgänge aller anderen, weiterhin verbundenen Geräte ab. Die betroffenen
Geräte sehen „Phone disconnected“, obwohl ihre Verbindung intakt ist.

Erwartung:
- Registrierung markiert jeden offenen Vorgang mit dem Ziel-Gerät
  (future.device_id / queue.device_id im HTTP-Forward-Weg).
- Ersatz eines Slots: nur dessen Futures/Streams brechen ab.
- Ohne device_id (Rotation/Shutdown) bleibt das Gesamtverhalten: alles ab.
"""
import asyncio
import json
from unittest import mock

import aiohttp
import pytest

from tests.test_backend_b4_multigeraete import (
    _connect_devices,
    _start,
    DEVICE_A,
    DEVICE_B,
)
from tools import android_relay as relay
from tools.android_relay import stop_relay

CODE = "B4MULTI1"  # Code der b4-Registry-/Konfig-Helfer
PORT = 19983


def _state() -> relay._RelayState:
    state = relay._RelayState("W33CODE", 58903)
    state.pending_lock = asyncio.Lock()
    state.streams_lock = asyncio.Lock()
    return state


def _future(device: object = None, tagged: bool = True):
    fut = asyncio.get_event_loop().create_future()
    if tagged:
        fut.device_id = device
    return fut


def _queue(device: object = None, tagged: bool = True):
    q = asyncio.Queue()
    if tagged:
        q.device_id = device
    return q


def test_fail_inflight_gefiltert_nur_geraet():
    """Mit device_id: nur die offenen Vorgänge DIESES Geräts brechen ab."""
    async def run():
        state = _state()
        fut_a = _future(DEVICE_A)
        fut_b = _future(DEVICE_B)
        fut_u = _future(tagged=False)  # ohne Merker (Alt-Stand): unberührt
        state.pending |= {"r-a": fut_a, "r-b": fut_b, "r-u": fut_u}
        q_a = _queue(DEVICE_A)
        q_b = _queue(DEVICE_B)
        state.streams |= {"s-a": q_a, "s-b": q_b}

        await relay._fail_inflight(state, "device connection replaced",
                                   device_id=DEVICE_A)

        assert fut_a.done() and fut_a.exception() is not None
        assert "Phone disconnected" in str(fut_a.exception())
        assert not fut_b.done(), "Fremd-Gerät B wurde mit abgebrochen (N5)"
        assert not fut_u.done(), "Vorgang ohne Merker wurde mit abgebrochen"
        assert set(state.pending) == {"r-b", "r-u"}
        kind = await asyncio.wait_for(q_a.get(), 1)
        assert kind[0] == "error"
        assert list(state.streams.values()) == [q_b]

    asyncio.run(run())


def test_fail_inflight_ohne_filter_raeumt_alles():
    """Rotation/Shutdown (ohne device_id): Gesamtverhalten unverändert."""
    async def run():
        state = _state()
        fut_a = _future(DEVICE_A)
        fut_b = _future(DEVICE_B)
        state.pending |= {"r-a": fut_a, "r-b": fut_b}
        q_a = _queue(DEVICE_A)
        state.streams |= {"s-a": q_a}

        await relay._fail_inflight(state, "rotation")

        assert fut_a.done() and fut_b.done()
        assert state.pending == {}
        assert state.streams == {}

    asyncio.run(run())


def test_forward_weg_markiert_offene_vorgaenge_mit_geraet():
    """Der HTTP-Forward-Weg registriert Future/Queue mit Geräte-Merker."""
    async def run():
        state = _RelayState_mit_locks()
        state.loop = asyncio.get_event_loop()
        ws = mock.Mock()
        ws.closed = False
        ws.send_json = mock.AsyncMock()
        state.devices["device-m1"] = relay._PhoneSlot(
            ws, device_id="device-m1", alias="", admin=False)

        request = mock.Mock()
        request.method = "GET"
        request.headers = {
            "Authorization": "Bearer W33CODE", "X-Device-Id": "device-m1"}
        request.query = {}
        request.remote = "127.0.0.1"
        task = asyncio.ensure_future(
            relay._handle_http(request, state, "/screen"))
        await asyncio.sleep(0.2)
        assert len(state.pending) == 1, "Future nicht registriert"
        future = next(iter(state.pending.values()))
        assert getattr(future, "device_id", None) == "device-m1", \
            "offener Vorgang trägt keinen Geräte-Merker (W33-N5)"
        future.set_result({"status": 200, "result": {"ok": True}})
        resp = await asyncio.wait_for(task, 2)
        assert resp.status == 200

    asyncio.run(run())


def _RelayState_mit_locks() -> relay._RelayState:
    state = _state()
    state.devices_lock = asyncio.Lock()
    return state


@pytest.fixture(autouse=True)
def _n5_reset():
    yield
    stop_relay()


class TestN5ErsatzBrichtNurDasGerätAb:
    def test_ersatz_einer_verbindung_laesst_fremde_offen(
            self, tmp_path, monkeypatch):
        return asyncio.run(self._test(tmp_path, monkeypatch))

    async def _test(self, tmp_path, monkeypatch):
        base = _start(tmp_path, monkeypatch, port=PORT)
        async with aiohttp.ClientSession() as http:
            phone_a, phone_b, _agent_ws = await _connect_devices(http, base,
                                                                 port=PORT)

            # Zwei offene Vorgänge über den echten HTTP-Forward-Weg:
            t_a = asyncio.ensure_future(http.get(
                f"{base}/screen", params={"device_id": DEVICE_A},
                headers={"Authorization": f"Bearer {CODE}"}))
            t_b = asyncio.ensure_future(http.get(
                f"{base}/screen", params={"device_id": DEVICE_B},
                headers={"Authorization": f"Bearer {CODE}"}))
            for _ in range(40):
                await asyncio.sleep(0.05)
                if relay._relay_instance is not None \
                        and len(relay._relay_instance.pending) >= 2:
                    break
            assert len(relay._relay_instance.pending) >= 2, \
                "beide Vorgänge nicht im pending registriert"
            for future in relay._relay_instance.pending.values():
                assert getattr(future, "device_id", None) in (DEVICE_A, DEVICE_B)

            # Ersatzhandshake von Gerät A: neue WS mit gleichem X-Device-Id.
            phone_a2 = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": f"Bearer {CODE}",
                         "X-Device-Id": DEVICE_A})
            frame = None
            for _ in range(10):
                raw = await asyncio.wait_for(phone_a2.receive(), 6)
                if raw.type == aiohttp.WSMsgType.TEXT:
                    frame = json.loads(raw.data)
                    break
            assert frame is not None, "Ersatz-Handshake lief nicht durch"

            # Gerät A: der HTTP-Aufruf bricht mit Verbindungsfehler ab …
            resp_a = await asyncio.wait_for(t_a, 6)
            body_a = await resp_a.json()
            assert resp_a.status == 502
            assert "Phone disconnected" in str(body_a.get("error"))

            # … GERÄT B bleibt offen und antwortet normal:
            for future in relay._relay_instance.pending.values():
                if getattr(future, "device_id", None) == DEVICE_B:
                    assert not future.done()
            cmd_b = None
            while True:
                raw = await asyncio.wait_for(phone_b.receive(), 6)
                if raw.type == aiohttp.WSMsgType.TEXT:
                    msg = json.loads(raw.data)
                    if msg.get("request_id") and msg.get("method"):
                        cmd_b = msg
                        break
            await phone_b.send_json({
                "request_id": cmd_b["request_id"],
                "result": {"screen": "ok"},
                "status": 200,
            })
            resp_b = await asyncio.wait_for(t_b, 6)
            assert resp_b.status == 200
            assert await resp_b.json() == {"screen": "ok"}
            phone_a.close()
            phone_a2.close()
            phone_b.close()
