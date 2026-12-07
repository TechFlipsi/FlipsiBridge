#!/usr/bin/env python3
"""P1 b — Vermittlungsdienst reicht chat_id aus dem Handshake an den Agenten.

Beweis am Code (07.12.2026): tools/android_relay.py, _handle_crypto_hello
baute den Agenten-Frame nur aus festen Feldern (type, v, session_id,
agent_id, device_id, pubs, ts) — die `chat_id` aus dem HTTP-Body der App
(Klartext-Part des crypto.hello) wurde still verworfen. Der Agent kannte die
Kennung erst mit der ersten verschlüsselten Nachricht; der Anruf blieb
fail-closed (adapter.py, _call_fanout_frames ohne chat_id → None).

Fix: die Kennung wird (8–128, UTF-8-Form) mit `_enc_frame_valid_chat_id`
geprüft, ungültige Form → fail-closed 400 (Parität device_id-Gate), gültige
Form läuft als Feld `chat_id` im Agenten-Frame durch.
"""

import asyncio
import json
import os
import sys
import time

import aiohttp
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from tools.android_relay import (  # noqa: E402
    start_relay,
    stop_relay,
)

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "..", "contrib", "hermes-chat-plugin"))
sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402


PORT = 19983
CODE = "P1CHATIDCODE"
TOKEN = "p1-agent-token"
SESSION_ID = "p1-chatid-handshake-0001"

# Fixe Agent-Identity (RFC-7748-Bob; identisch zu test_sirs_fixes.py).
IK_A_PRIV = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
IK_A_PUB = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
SPK_A_PRIV = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0"
SPK_A_PUB = "52a5524b0c32e8a47f239ab6ca8e42c3b9316a54cae4854ecdb5889311cc9a7e"

_IDENTITY = {
    "identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
    "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB,
}


async def _recv_until(ws, frame_type, timeout=6.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            return await ws.receive_json(timeout=max(0.05, deadline - time.monotonic()))
        except asyncio.TimeoutError:
            break
        except Exception:
            if time.monotonic() >= deadline:
                break
    raise AssertionError(f"kein Frame {frame_type} binnen {timeout} s")


@pytest.fixture()
def relay(tmp_path, monkeypatch):
    cfg = tmp_path / "relay-config.json"
    cfg.write_text(json.dumps({
        "ANDROID_AGENT_TOKEN_ALPHA": TOKEN,
        "ANDROID_AGENT_DISPLAY_ALPHA": "Alpha",
        "CHAT_RATE_PER_SECOND": 50,
        "ANDROID_AGENT_IDENTITY_ALPHA": IK_A_PUB,
        "ANDROID_AGENT_PREKEY_ALPHA": SPK_A_PUB,
        "ANDROID_AGENT_FINGERPRINT_ALPHA":
            _ph3_adapter.fingerprint_of_pub(bytes.fromhex(IK_A_PUB)),
    }), encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", str(cfg))
    start_relay(pairing_code=CODE, port=PORT)
    yield f"http://127.0.0.1:{PORT}"
    stop_relay()


def _hello_body(session_id=SESSION_ID, chat_id=None):
    peer = _ph3_adapter.PhoneCryptoPeer("alpha", IK_A_PUB, SPK_A_PUB)
    body = peer.make_hello(session_id)
    body["device_id"] = "device-1"
    if chat_id is not None:
        body["chat_id"] = chat_id
    return body


@pytest.mark.asyncio
async def test_relay_reicht_chat_id_hallo_durch(relay) -> None:
    """Gültige Kennung im Hello-Body → der Agenten-Frame `crypto.hello`
    trägt sie als `chat_id` (P1 b)."""
    base, headers = relay, {"Authorization": f"Bearer {CODE}"}
    async with aiohttp.ClientSession() as session:
        agent = await session.ws_connect(
            f"{base}/agent_ws".replace("http", "ws"),
            headers={"Authorization": f"Bearer {TOKEN}"})
        hello = _hello_body(chat_id="chat-aabbccddeeff")
        resp = await session.post(f"{base}/crypto_hello", json=hello,
                                  headers=headers)
        assert resp.status == 200
        frame = await _recv_until(agent, "crypto.hello", timeout=6)
        assert frame["session_id"] == SESSION_ID
        assert frame["chat_id"] == "chat-aabbccddeeff", \
            "der Vermittlungsdienst muss die Kennung an den Agenten durchreichen"
        await agent.close()


@pytest.mark.asyncio
async def test_relay_rejects_ungueltige_chat_id(relay) -> None:
    """Schrott-Kennung im Hello-Body (zu kurz / zu lang) → fail-closed 400,
    NICHT weitergereicht. (Der Relay-Schranke prüft 8–128 + UTF-8; den
    engen Zeichensatz prüft der Adapter am Handshake — P1 c.)"""
    base, headers = relay, {"Authorization": f"Bearer {CODE}"}
    async with aiohttp.ClientSession() as session:
        agent = await session.ws_connect(
            f"{base}/agent_ws".replace("http", "ws"),
            headers={"Authorization": f"Bearer {TOKEN}"})
        resp = await session.post(
            f"{base}/crypto_hello",
            json=_hello_body(chat_id="kurz"), headers=headers)
        assert resp.status == 400, "ungültige Form verwerfen (fail-closed)"
        resp = await session.post(
            f"{base}/crypto_hello",
            json=_hello_body(chat_id="x" * 129), headers=headers)
        assert resp.status == 400, "über Lange verwerfen (fail-closed)"
        # ohne weitergereichten Hello auch kein Frame an den Agenten
        await agent.close()


@pytest.mark.asyncio
async def test_relay_laesst_hello_ohne_chat_id_zu(relay) -> None:
    """Legacy-App (kein chat_id-Feld) läuft unverändert → 200, Frame ohne
    `chat_id`-Feld."""
    base, headers = relay, {"Authorization": f"Bearer {CODE}"}
    async with aiohttp.ClientSession() as session:
        agent = await session.ws_connect(
            f"{base}/agent_ws".replace("http", "ws"),
            headers={"Authorization": f"Bearer {TOKEN}"})
        resp = await session.post(f"{base}/crypto_hello",
                                  json=_hello_body(), headers=headers)
        assert resp.status == 200
        frame = await _recv_until(agent, "crypto.hello", timeout=6)
        assert "chat_id" not in frame
        await agent.close()
