#!/usr/bin/env python3
"""P1 b+c+d — Kennung der Unterhaltung (chat_id) am Handshake.

Beweise (am Code gegenlesen, 07.12.2026):
- Die App wählt JEDEM Handshake eine neue Kennung (RelayClient.kt ~3273) und
  schickt sie (neue Fassung) im Klartext-Hello mit — der Relay filterte sie
  still (tools/android_relay.py, _handle_crypto_hello baute den Agenten-Frame
  nur aus festen Feldern), der Adapter lernte sie erst aus einer ersten
  verschlüsselten Handy-Nachricht (adapter.py, _decrypt_inbound ~3619).
  Folge: Anruf fail-closed ohne vorherige Nachricht (adapter.py,
  _call_fanout_frames verlangt chat_id je Session → None).
- Fix-Pfad: Relay reicht `chat_id` durch (P1 b) → Adapter übernimmt sie am
  Handshake (Form-Gate: 8–128 Zeichen, sichere Zeichen, P1 c), merkt den
  letzten Stand je Gerät UNTER der Platte (phone-chat-ids.json) und nutzt ihn
  nach einem Neustart; die Verlaufs-Anfrage lehrt die Kennung; ungültige
  Kennung wird verworfen (Vererbung/Platte bleiben Rückfall).
- Tests laut P1 d: Neustart ohne Nachricht · Frischinstallation ohne Nachricht
  · Erneuerung der Verbindung · ungültige Kennung im Handshake wird verworfen.
"""

import asyncio
import json
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.modules.setdefault("gateway", None)

import adapter as adapter_mod  # noqa: E402

from test_adapter import (  # noqa: E402
    _make_crypto_adapter,
    _Msg,
    _phone_frame,
)

from adapter import FlipsiBridgeChatAdapter  # noqa: E402


async def _establish(a, ws, session_id, hello_fields=None):
    """Handshake-Roundtrip mit optionalen Zusatz-Feldern im Hello (so kommt
    die chat_id von neuen App-Versionen über den Relay an)."""
    from adapter import PhoneCryptoPeer
    identity = a._identity
    peer = PhoneCryptoPeer(a.agent_id, identity["identity_pub"],
                           identity["prekey_pub"])
    hello = peer.make_hello(session_id)
    if hello_fields:
        hello.update(hello_fields)
    a._dispatch_frame(hello)
    await a.drain_bg_tasks()
    ack = next((f for f in reversed(ws.sent)
                if f["type"] == "crypto.hello_ack"), None)
    assert ack is not None and ack["session_id"] == session_id
    peer.consume_ack(ack)
    return peer


def _session_of(a, device_key="device-1"):
    return a._crypto_sessions.get(device_key)


async def _bind_chat(a, ws, peer, wire="device-1"):
    """Verschlüsselte Handy-Nachricht (das lehrt die Kennung klassisch)."""
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", wire,
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()


def test_form_gate() -> None:
    """Unit: das Form-Gate lässt app-/relay-typische Kennungen durch und
    verwirft Schrott (unter 8, über 128, fremde Zeichen, kein Str)."""
    gate = FlipsiBridgeChatAdapter._valid_chat_id_form
    assert gate("chat-aabbccddeeff") == "chat-aabbccddeeff"
    assert gate("flipsi-phone-3d7179fd") == "flipsi-phone-3d7179fd"
    assert gate("  chat-aabbccddeeff  ") == "chat-aabbccddeeff"
    assert gate("k") is None and gate("1234567") is None
    assert gate("x" * 129) is None
    assert gate("fremd;injektion") is None and gate("fremd/injektion") is None
    assert gate("fremd injektion") is None
    assert gate(None) is None and gate(12345) is None
    assert gate("a" * 128) is not None


# ── P1 c: Kennung direkt am Handshake ────────────────────────────────────────


@pytest.mark.asyncio
async def test_handshake_chat_id_bindet_session_ohne_nachricht(tmp_path) -> None:
    """Neue App-Version: Kennung im Klartext-Hello → Session kennt den
    Wire-chat_id SOFORT; der Anruf-Pfad ist scharf (_call_fanout_frames
    liefert Frames statt fail-closed None)."""
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": str(tmp_path / "phone-chat-ids.json")})
    await a.connect()
    await _establish(a, ws, "p1-chat-hello-0001",
                     {"device_id": "device-1", "chat_id": "chat-aabbccddeeff"})
    sess = _session_of(a)
    assert sess is not None
    assert sess.chat_id == "chat-aabbccddeeff", \
        "Handshake-Kennung muss ohne erste Nachricht binden"
    assert a._call_fanout_frames("chat.reply.enc", {"text": "x"}) is not None


@pytest.mark.asyncio
async def test_neustart_ohne_nachricht_kennung_aus_der_platte(tmp_path) -> None:
    """Legacy-App (kein chat_id im Hello) nach Agenten-Neustart: der letzte
    Stand aus der Merk-Datei kehrt in die neue Session zurück — der Anruf
    geht, obwohl das Handy seit dem Neustart keine Nachricht schickte."""
    store = str(tmp_path / "phone-chat-ids.json")
    identfile = str(tmp_path / "agent-identity.json")
    env = {"FLIPSI_PHONE_CHAT_ID_FILE": store,
           "FLIPSI_IDENTITY_FILE": identfile}

    a1, ws1 = _make_crypto_adapter(tmp_path, env)
    await a1.connect()
    peer1 = await _establish(a1, ws1, "p1-restart-sess-0001",
                             {"device_id": "device-1"})
    await _bind_chat(a1, ws1, peer1, "chat-aabbccddeeff")
    assert _session_of(a1).chat_id == "chat-aabbccddeeff"
    assert a1._chat_id_store_read().get("device-1") == "chat-aabbccddeeff", \
        "letzter Stand muss je Gerät unter der Platte liegen"
    await a1.disconnect()

    # ── Neustart: NEUER Adapter, leere Session-Map, identische Platte ──
    a2, ws2 = _make_crypto_adapter(tmp_path, env)
    await a2.connect()
    await _establish(a2, ws2, "p1-restart-sess-0002", {"device_id": "device-1"})
    sess = _session_of(a2)
    assert sess.chat_id == "chat-aabbccddeeff", \
        "Neustart ohne Nachricht: Kennung muss vom Platten-Stand kommen"
    assert a2._call_fanout_frames("chat.reply.enc", {"text": "x"}) is not None, \
        "Anruf-Pfad muss nach dem Neustart scharf sein"
    await a2.disconnect()


@pytest.mark.asyncio
async def test_frischinstallation_ohne_nachricht_bleibt_fail_closed(
        tmp_path) -> None:
    """Frischinstallation, Legacy-App, nie eine Nachricht: KEINE Kennung —
    der Anruf bleibt fail-closed verweigert (keine Fremd-Vererbung)."""
    store = str(tmp_path / "phone-chat-ids.json")
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": store})
    await a.connect()
    await _establish(a, ws, "p1-fresh-sess-0001", {"device_id": "device-9"})
    assert _session_of(a, "device-9").chat_id is None
    assert a._call_fanout_frames("chat.reply.enc", {"text": "x"}) is None
    await a.disconnect()


@pytest.mark.asyncio
async def test_erneuerung_der_verbindung_uebernimmt_neue_kennung(
        tmp_path) -> None:
    """Session-Rotate mit neuer Kennung (die App wählt JEDEM Handshake eine
    neue): die aktuelle Kennung gewinnt — die Erbe-Regel für alte App-Versionen
    darf den Anruf nicht zur VORHERigen Konversation schicken."""
    store = str(tmp_path / "phone-chat-ids.json")
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": store})
    await a.connect()
    await _establish(a, ws, "p1-rot-sess-0001",
                     {"device_id": "device-1", "chat_id": "chat-111111111111"})
    await _establish(a, ws, "p1-rot-sess-0002",
                     {"device_id": "device-1", "chat_id": "chat-222222222222"})
    sess = _session_of(a)
    assert sess.chat_id == "chat-222222222222"
    assert a._chat_id_store_read().get(
        str(sess.device_key)) == "chat-222222222222"
    await a.disconnect()


@pytest.mark.asyncio
async def test_ungueltige_kennung_im_handshake_wird_verworfen(
        tmp_path, caplog) -> None:
    """Form-Gate (8–128, sichere Zeichen): Schrott-Kennung wird verworfen +
    laut vermerkt; die Session erbt statt dessen den sauberen letzten Stand
    (Speicher-Erbe der Vorigen / Platte)."""
    store = str(tmp_path / "phone-chat-ids.json")
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": store})
    await a.connect()
    await _establish(a, ws, "p1-bad-sess-0001",
                     {"device_id": "device-1", "chat_id": "chat-111111111111"})
    for i, schrott in enumerate(("kurz", "fremd;injektion", 12345)):
        await _establish(a, ws, f"p1-bad-sess-00{i + 2:04d}",
                         {"device_id": "device-1", "chat_id": schrott})
        assert _session_of(a).chat_id != schrott, \
            f"ungültige Kennung {schrott!r} darf nicht binden"
    assert _session_of(a).chat_id == "chat-111111111111", \
        "erlaubter Rückfall: letzter sauberer Stand"
    assert a._chat_id_store_read().get("device-1") == "chat-111111111111", \
        "der Schrott darf die Merk-Datei nicht überschreiben"
    await a.disconnect()


# ── P1 c: Verlaufs-Anfrage lehrt die Kennung ─────────────────────────────────


@pytest.mark.asyncio
async def test_backfill_request_lehrt_kennung(tmp_path) -> None:
    """Legacy-App: Hello ohne chat_id, die Verlaufs-Anfrage bringt sie —
    danach kennt die Session den Wire-chat_id und der Anruf-Pfad ist scharf.
    Formgültige Kennung; ungültige Form wird durch das Form-Gate verworfen."""
    store = str(tmp_path / "phone-chat-ids.json")
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": store})
    await a.connect()
    await _establish(a, ws, "p1-bf-sess-0001", {"device_id": "device-1"})
    assert _session_of(a).chat_id is None  # noch nichts gelernt
    a._backfill_history_fn = lambda gw: []  # Verlauf injiziert (Parität b4)

    ws.inbox.append(_Msg("TEXT", json.dumps(
        {"type": "chat.backfill_request", "device_id": "device-1",
         "chat_id": "chat-aabbccddeeff", "v": 1})))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    assert len([f for f in ws.sent
                if f["type"] == "chat.backfill.enc"]) == 1, \
        "Verlaufs-Antwort muss zuerst zustellen (kein Verhaltensbruch)"
    assert _session_of(a).chat_id == "chat-aabbccddeeff", \
        "die Verlaufs-Anfrage muss die Kennung lehren"
    assert a._call_fanout_frames("chat.reply.enc", {"text": "x"}) is not None
    await a.disconnect()


@pytest.mark.asyncio
async def test_backfill_request_ungueltige_kennung_lehrt_nichts(
        tmp_path) -> None:
    """Verlaufs-Anfrage mit Schrott-Kennung ('fremd;injektion'): kommt als
    Verlaufs-Antwort zurück (der App-Rahmen bleibt), bindet die Session aber
    NICHT auf die Schrott-Kennung."""
    store = str(tmp_path / "phone-chat-ids.json")
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_PHONE_CHAT_ID_FILE": store})
    await a.connect()
    await _establish(a, ws, "p1-bfk-sess-0001", {"device_id": "device-1"})
    a._backfill_history_fn = lambda gw: []  # Verlauf injiziert (Parität b4)
    ws.inbox.append(_Msg("TEXT", json.dumps(
        {"type": "chat.backfill_request", "device_id": "device-1",
         "chat_id": "fremd;injektion", "v": 1})))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    assert len([f for f in ws.sent
                if f["type"] == "chat.backfill.enc"]) == 1
    assert _session_of(a).chat_id != "fremd;injektion", \
        "Schrott-Kennung der Verlaufs-Anfrage darf nicht binden"
    await a.disconnect()
