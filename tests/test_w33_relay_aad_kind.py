#!/usr/bin/env python3
"""W33-SE5 — Vermittlungsdienst reicht `aad_kind_v2` im Handshake durch.

Beweis am Code (07.12.2026): tools/android_relay.py baute den Agenten-Frame
aus `_handle_crypto_hello` nur aus festen Feldern — das Angebot der App
(`aad_kind_v2: true` im Hello-Body) wurde still verworfen. Der Adapter
(contrib/hermes-chat-plugin/adapter.py, sess.aad_kind_v2 = bool(hello.get
("aad_kind_v2"))) sah es nie → immer False → die Art-Absicherung (fb-v2)
kam nie auf. In `_handle_agent_hello_ack` wurde der `crypto.hello_ack`-
Frame ebenso aus festen Feldern NEU gebaut — die Bestätigung des Agenten
wäre ebenfalls weggefallen (Handy und Agent hätten unterschiedliche
Absicherungen benutzt, nichts ließe sich entschlüsseln).

Fix: `aad_kind_v2` läuft in der Relay-Richtung (Hello) nur bei booleschem
wahr durch (keine beliebigen Werte); im ACK wird der boolesche Wert
(True/False) unverändert weitergereicht; fehlt das Feld (Legacy), bleibt
der Frame unverändert.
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


PORT = 19984
CODE = "W33AADKINDCODE"
TOKEN = "w33-agent-token"
DEVICE_ID = "device-1"

IK_A_PRIV = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
IK_A_PUB = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
SPK_A_PRIV = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0"
SPK_A_PUB = "52a5524b0c32e8a47f239ab6ca8e42c3b9316a54cae4854ecdb5889311cc9a7e"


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


async def _recv_phone_ack(phone, session_id, timeout=6.0) -> dict:
    """Wartet auf den crypto.hello_ack der gesuchten Session; sonstige
    Frames der Geräte-Verbindung (Presence/Registry) werden übersprungen."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            msg = await phone.receive_json(
                timeout=max(0.05, deadline - time.monotonic()))
        except asyncio.TimeoutError:
            break
        except Exception:
            if time.monotonic() >= deadline:
                break
            continue
        if isinstance(msg, dict) and msg.get("type") == "crypto.hello_ack" \
                and msg.get("session_id") == session_id:
            return msg
    raise AssertionError(f"kein hello_ack für {session_id} binnen {timeout} s")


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


def _hello_body(session_id, aad=None):
    peer = _ph3_adapter.PhoneCryptoPeer("alpha", IK_A_PUB, SPK_A_PUB)
    body = peer.make_hello(session_id)
    body["device_id"] = DEVICE_ID
    # make_hello bietet SE5 bereits aus sich heraus an — der "ohne Feld"-
    # Fall braucht ein echtes Legacy-Hello (Feld entfernen).
    body.pop("aad_kind_v2", None)
    if aad is not None:
        body["aad_kind_v2"] = aad
    return body


def _ack_frame(session_id, aad=None):
    frame = {
        "type": "crypto.hello_ack", "v": 1,
        "session_id": session_id,
        "agent_id": "alpha",
        "kex_pub": IK_A_PUB,
        "nonce": "00" * 12,
        "ct": "00" * 40,
    }
    if aad is not None:
        frame["aad_kind_v2"] = aad
    return frame


async def _connect(relay):
    http = aiohttp.ClientSession()
    agent = await http.ws_connect(
        f"{relay}/agent_ws".replace("http", "ws"),
        headers={"Authorization": f"Bearer {TOKEN}"})
    phone = await http.ws_connect(
        f"{relay}/ws".replace("http", "ws"),
        headers={"Authorization": f"Bearer {CODE}",
                 "X-Device-Id": DEVICE_ID})
    return http, agent, phone


async def _hello(relay, session_id, aad):
    http, agent, phone = await _connect(relay)
    headers = {"Authorization": f"Bearer {CODE}"}
    resp = await http.post(f"{relay}/crypto_hello", json=_hello_body(session_id, aad),
                           headers=headers)
    assert resp.status == 200, f"crypto.hello nicht akzeptiert: {resp.status}"
    frame = await _recv_until(agent, "crypto.hello", timeout=6)
    await agent.close()
    await phone.close()
    await http.close()
    return frame


@pytest.mark.asyncio
async def test_relay_reicht_aad_kind_v2_hallo_durch(relay) -> None:
    """App bietet aad_kind_v2 an → der Agenten-Frame `crypto.hello` trägt
    `aad_kind_v2: True` (SE5); sonst bleibt das Angebot in der Vermittlung
    stecken und der Adapter fällt auf fb-v1 zurück."""
    frame = await _hello(relay, "w33-aad-hello-0001", aad=True)
    assert frame["session_id"] == "w33-aad-hello-0001"
    assert frame.get("aad_kind_v2") is True, \
        "der Vermittlungsdienst muss aad_kind_v2 an den Agenten durchreichen"


@pytest.mark.asyncio
async def test_relay_hallo_ohne_aad_kind_v2_bleibt_unveraendert(relay) -> None:
    """Legacy-App (kein aad_kind_v2-Feld) → Frame ohne das Feld."""
    frame = await _hello(relay, "w33-aad-hello-0002", aad=None)
    assert "aad_kind_v2" not in frame


@pytest.mark.asyncio
async def test_relay_reicht_aad_kind_v2_ack_durch(relay) -> None:
    """Agenten-Bestätigung (True/False) kommt am Handy unverändert an —
    der Relay darf den ACK nicht aus festen Feldern neu bauen."""
    for wert in (True, False):
        sid = f"w33-aad-ack-{'t' if wert else 'f'}-0{3 if wert else 1}"
        await _hello(relay, sid, aad=True)
        http, agent, phone = await _connect(relay)
        await agent.send_json(_ack_frame(sid, aad=wert))
        ack = await _recv_phone_ack(phone, sid, timeout=6)
        assert ack["session_id"] == sid
        assert ack.get("aad_kind_v2") is wert, \
            f"der Vermittlungsdienst muss aad_kind_v2={wert} ans Handy durchreichen"
        await http.close()


@pytest.mark.asyncio
async def test_relay_akzeptiert_keine_schrott_aad_kind_v2(relay) -> None:
    """`aad_kind_v2: "abc"` ist kein Angebot → wird NICHT als wahr
    durchgereicht (Frame ohne Feld). Gleiche Schranke im ACK."""
    frame = await _hello(relay, "w33-aad-hello-0005", aad="abc")
    assert "aad_kind_v2" not in frame, "Schrott-Wert muss als 'ohne Feld' ankommen"
    sid = "w33-aad-ack-schrott-1"
    await _hello(relay, sid, aad=True)
    http, agent, phone = await _connect(relay)
    await agent.send_json(_ack_frame(sid, aad="abc"))
    ack = await _recv_phone_ack(phone, sid, timeout=6)
    assert ack["session_id"] == sid
    assert "aad_kind_v2" not in ack, "Schrott-ACK-Wert wird nicht durchgereicht"
    await http.close()
