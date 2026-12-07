# -*- coding: utf-8 -*-
"""W33 (S1 + M4): Senden an den Agenten braucht eine Send-Zeitgrenze.

Vorbild ist die W29-B1-Korrektur am Phone-Pfad: der UNGEBUNDENE
send_json-Await unter der gemeinsamen broker_lock blockiert bei einem
steckenden Agent-Socket den GANZEN Broker-Verband (Session-Broker,
Live-Delivery und Spool-Flush). Erwartung:

- _deliver_to_agent: steckender Send → Timeout (< 1 s), force_close,
  Nachricht bleibt in der Warteschlange (M4).
- _flush_agent_queue: steckender Send → Timeout (< 1 s), force_close,
  Rest inklusive des aktuellen Frames VORNE wieder in der Queue (M4).
- Happy-Path unverändert: Sends laufen, kein force_close.
"""
import asyncio
import os
import sys
import time
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools import android_relay as relay  # noqa: E402


def _state():
    state = relay._RelayState("W33CODE", 58901)
    state.broker_lock = asyncio.Lock()
    return state


def _message(chat_id: str = "testchat01") -> dict:
    return {"type": "chat.event", "chat_id": chat_id, "agent_id": "alpha",
            "ts": 0}


def _stuck_ws(delay: float = 5.0):
    ws = mock.Mock()
    ws.closed = False

    async def stuck_send(frame):
        await asyncio.sleep(delay)

    ws.send_json = stuck_send
    return ws


def test_live_delivery_an_steckendem_agent_socket_brechet_ab(monkeypatch):
    """S1: _deliver_to_agent mit steckendem Send liefert binnen Timeout ab
    (ohne wait_for hängt der Await fest und hält die broker_lock)."""
    monkeypatch.setattr(relay, "_AGENT_DELIVER_SEND_TIMEOUT_S", 0.05)
    state = _state()
    ws = _stuck_ws()
    state.agent_ws["alpha"] = ws
    msg = _message()

    async def run():
        started = time.monotonic()
        delivered = await asyncio.wait_for(
            relay._deliver_to_agent(state, "alpha", msg), 1.0)
        elapsed = time.monotonic() - started
        assert delivered is False  # nicht zugestellt …
        assert elapsed < 1.0, \
            f"steckender Agent-Socket blockiert den Verband: {elapsed:.2f}s"
        # … aber die Nachricht bleibt in der Warteschlange (M4):
        queue = state.chat_inbound["alpha"]
        assert [m for _ts, m in queue] == [msg]
        await asyncio.wait_for(state.broker_lock.acquire(), 1.0)
        state.broker_lock.release()
        assert ws.force_close.called, "steckender Agent-Socket blieb offen"

    asyncio.run(run())


def test_live_delivery_happy_path_unverändert():
    """Normaler Agent (send_json erfolgreich): Zustellung, Pop aus der
    Queue, kein force_close — kein Verhaltens-Drift durch die Bindung."""
    state = _state()
    ws = mock.Mock()
    ws.closed = False
    ws.send_json = mock.AsyncMock()
    state.agent_ws["alpha"] = ws
    msg = _message()

    async def run():
        assert await relay._deliver_to_agent(state, "alpha", msg) is True
        assert [m for _ts, m in state.chat_inbound["alpha"]] == []
        assert not ws.force_close.called

    asyncio.run(run())


def test_spool_flush_an_steckendem_agent_socket_brechet_ab(monkeypatch):
    """S1 + M4: Flush an die frische Agent-Verbindung bricht bei steckendem
    Send binnen Timeout ab — Rest inklusive des aktuellen Frames bleibt in
    der Warteschlange (VORNE, FIFO erhalten), force_close fail-secure."""
    monkeypatch.setattr(relay, "_AGENT_DELIVER_SEND_TIMEOUT_S", 0.05)
    state = _state()
    first = relay._refresh_enc_frame_ts(_message("testchat01"))
    second = _message("testchat02")
    queue = state.chat_inbound.setdefault(
        "alpha", relay._ByteBoundedDeque(maxlen=relay._CHAT_QUEUE_MAXLEN))
    queue.append((time.time(), first))
    queue.append((time.time(), second))
    ws = _stuck_ws()
    state.agent_ws["alpha"] = ws

    async def run():
        started = time.monotonic()
        await asyncio.wait_for(
            relay._flush_agent_queue(state, "alpha", ws), 1.0)
        elapsed = time.monotonic() - started
        assert elapsed < 1.0, \
            f"steckender Agent-Socket blockiert den Flush: {elapsed:.2f}s"
        rest = [m for _ts, m in state.chat_inbound["alpha"]]
        # Rest inklusive des ersten (abgebrochenen) Frames, VORNE:
        assert rest == [first, second], \
            f"Rest falsch wieder eingereiht: {rest!r}"
        assert rest[0] is first and rest[1] is second
        assert ws.force_close.called, "steckender Agent-Socket blieb offen"
        await asyncio.wait_for(state.broker_lock.acquire(), 1.0)
        state.broker_lock.release()

    asyncio.run(run())


def test_spool_flush_happy_path_unverändert():
    """Flush ohne steckenden Send: beide Frames laufen, keine Reihung."""
    state = _state()
    first = _message("testchat01")
    second = _message("testchat02")
    queue = state.chat_inbound.setdefault(
        "alpha", relay._ByteBoundedDeque(maxlen=relay._CHAT_QUEUE_MAXLEN))
    queue.append((time.time(), first))
    queue.append((time.time(), second))
    ws = mock.Mock()
    ws.closed = False
    ws.send_json = mock.AsyncMock()
    state.agent_ws["alpha"] = ws

    async def run():
        await relay._flush_agent_queue(state, "alpha", ws)
        assert [c[0][0] for c in ws.send_json.call_args_list] == [first, second]
        assert len(state.chat_inbound["alpha"]) == 0
        assert not ws.force_close.called

    asyncio.run(run())
