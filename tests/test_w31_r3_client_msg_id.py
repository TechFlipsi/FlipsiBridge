"""W31-R3 Spool-Idempotenz (client_msg_id) — Relay-Annahmeweg-Beweise.

Ziel (Brief w31-r3-spool-idempotenz.md): Genau-Einmal-Auslieferung je
gespoolter Uhr-Nachricht über Reconnect-Retries. Realwelt-Spule: je Retry
FRISCHE E2E-Session (Reconnect = neuer hello = neue session_id + chat_id,
der Relay vergab JE Annahme eine neue msg_id → Doppelnachricht am Agenten).

Vertrag (beide Seiten):
- Feld `client_msg_id` (String, optional, ≤ 64 Zeichen) am /chat-Body
  (Klartext — das Relay kann ct nie lesen).
- APP: id bei Spool-Anlage EINMAL erzeugt, je Retry DESSELBEN Eintrags
  unverändert (Kotlin-Seite, bewiesen in WearRelayChatTest).
- RELAY: Merkliste je GERÄT (device_id aus dem Session-Broker, B2 — der
  einzige stabile Schlüssel über Reconnects) mit TTL + FIFO-Cap; zweite
  Annahme desselben Werts = Verwurf STILL + ehrliche Log-Zeile + Agenten-
  Kanal NICHT doppelt beliefert (Antwort 200 duplicate:true mit der ERSTEN
  Relay-msg_id — die Uhr markiert die Zeile ehrlich delivered).
- ABWÄRTSKOMPATIBILITÄT: Feld fehlt / Gift-Wert (> 64 Zeichen, Steuer-
  zeichen) → Alt-Verhalten, KEIN 400, Auslieferung je Annahme (alte Uhren).
"""

import asyncio
import json
import logging
import sys
import time
import types
from pathlib import Path

import aiohttp
import pytest

import tools.android_relay as relay
from tools.android_relay import start_relay, stop_relay

PORT = 19996
CODE = "W31R3CMID1"
TOKEN = "w31-r3-cmid-agent-token"
PHONE = "phone-w31-r3-admin"
WATCH = "watch-w31-r3-1"
AGENT_ID = "alpha"
CHAT_ID = "chat-w31cmid0001"
CHAT_ID_2 = "chat-w31cmid0002"
CMID = "w31-1700000000000-7"

# Fixe Agent-Identity (RFC-7748-Bob als Identity, Fixture-PreKey — identische
# Werte wie TestSirsSessionResetReasonForwarding / TestPh3CryptoE2E).
IK_A_PRIV = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
IK_A_PUB = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
SPK_A_PRIV = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0"
SPK_A_PUB = "52a5524b0c32e8a47f239ab6ca8e42c3b9316a54cae4854ecdb5889311cc9a7e"

_SIRS_SYS_PATH = str(Path(__file__).resolve().parents[1] / "contrib" / "hermes-chat-plugin")
if _SIRS_SYS_PATH not in sys.path:
    sys.path.insert(0, _SIRS_SYS_PATH)
sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402  (contrib/hermes-chat-plugin/adapter.py)


@pytest.fixture(autouse=True)
def _relay_reset():
    yield
    stop_relay()
    # Test-Isolation (W30-Muster): IP-Auth-Kette + Rate-Maps sind Modul-
    # Globals — Räumung verhindert Suite-Nachbar-Verseuchung.
    relay._auth_failures.clear()
    relay._auth_blocked.clear()
    relay._chat_rate_hits.clear()


def _write_config(tmp_path) -> str:
    path = tmp_path / "relay-config.json"
    path.write_text(json.dumps({
        "ANDROID_AGENT_TOKEN_ALPHA": TOKEN,
        "ANDROID_AGENT_DISPLAY_ALPHA": "Alpha",
        "CHAT_RATE_PER_SECOND": 50,
        "ANDROID_AGENT_IDENTITY_ALPHA": IK_A_PUB,
        "ANDROID_AGENT_PREKEY_ALPHA": SPK_A_PUB,
        "ANDROID_AGENT_FINGERPRINT_ALPHA":
            _ph3_adapter.fingerprint_of_pub(bytes.fromhex(IK_A_PUB)),
    }), encoding="utf-8")
    return str(path)


def _write_registry(tmp_path) -> str:
    """Registry v2 geseedet mit Admin-Handy + Uhr-Eigen-Slot (kein Approve-
    Tanz nötig — die Uhr muss hier nur EIGENEN WS-Slot haben für den
    crypto.hello_ack der Device-Slot-Welt)."""
    path = tmp_path / "relay-devices.json"
    path.write_text(json.dumps({
        "v": 2, "ts": 0,
        "devices": {
            PHONE: {"alias": "Handyslot", "admin": True, "epoch_of_enroll": 1},
            WATCH: {"alias": "Uhrenslot", "admin": False, "epoch_of_enroll": 1},
        },
    }), encoding="utf-8")
    return str(path)


def _start(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", _write_registry(tmp_path))
    start_relay(pairing_code=CODE, port=PORT)


_IDENTITY = {
    "identity_priv": IK_A_PRIV,
    "identity_pub": IK_A_PUB,
    "prekey_priv": SPK_A_PRIV,
    "prekey_pub": SPK_A_PUB,
}


async def _connect_watch(http: aiohttp.ClientSession) -> aiohttp.ClientWebSocketResponse:
    ws = await http.ws_connect(
        f"ws://127.0.0.1:{PORT}/ws",
        headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": WATCH})
    hallo = await ws.receive_json(timeout=6)
    assert hallo["type"] == "relay.state"
    return ws


async def _connect_agent(http: aiohttp.ClientSession) -> aiohttp.ClientWebSocketResponse:
    return await http.ws_connect(
        f"ws://127.0.0.1:{PORT}/agent_ws",
        headers={"Authorization": f"Bearer {TOKEN}"})


async def _recv_until(ws, wanted: str, timeout: float = 6.0):
    import aiohttp as _aio
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        assert remaining > 0, f"Frame {wanted} kam nicht"
        try:
            frame = await ws.receive_json(timeout=max(0.1, remaining))
        except asyncio.TimeoutError:
            pytest.fail(f"Frame {wanted} kam nicht (timeout)")
        except _aio.WSServerHandshakeError:
            raise
        if frame.get("type") == wanted:
            return frame


async def _establish_session(http, agent_ws, watch_ws, session_id):
    """E2E-Welt wie die Uhr: POST /crypto_hello (Bearer = Kopplungs-Code,
    device_id im Body = B2-Bevorzugung) → Agent antwortet ack →
    crypto.hello_ack am Geräte-Slot. Rückgabe = PhoneCryptoPeer (Uhr-Seite)."""
    peer = _ph3_adapter.PhoneCryptoPeer(AGENT_ID, IK_A_PUB, SPK_A_PUB)
    hello = peer.make_hello(session_id)
    hello["device_id"] = WATCH
    async with http.post(
        f"http://127.0.0.1:{PORT}/crypto_hello", json=hello,
        headers={"Authorization": f"Bearer {CODE}"}) as resp:
        assert resp.status == 200, f"crypto_hello kam als {resp.status}"
    hello_frame = await _recv_until(agent_ws, "crypto.hello")
    _, ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(hello_frame, _IDENTITY)
    await agent_ws.send_json(ack)
    hello_ack = await _recv_until(watch_ws, "crypto.hello_ack")
    # Uhr-Parität: consumeAck initialisiert den Ratchet-Ausgang (Peer-Welt).
    peer.consume_ack(hello_ack)
    return peer


def _chat_body(peer, chat_id, text, client_msg_id=None):
    """Body wie der Kotlin-Frame-Aufbau (encryptAndPost): agent_id,
    chat_id, session_id, hdr, nonce, ct, ts — ct bleibt opak; das
    client_msg_id trägt als Klartext-Feld AM DRAHT (nicht im ct)."""
    frame = peer.encrypt_frame(
        "chat.send.enc", chat_id, {"msg_id": "", "text": text})
    body = {k: frame[k] for k in (
        "agent_id", "chat_id", "session_id", "hdr", "nonce", "ct", "ts")}
    if client_msg_id is not None:
        body["client_msg_id"] = client_msg_id
    return body


async def _post_chat(http, peer, chat_id, text, client_msg_id=None):
    async with http.post(
        f"http://127.0.0.1:{PORT}/chat",
        json=_chat_body(peer, chat_id, text, client_msg_id),
        headers={"Authorization": f"Bearer {CODE}"}) as resp:
        assert resp.status == 200, f"/chat kam als {resp.status}"
        return await resp.json()


async def _collect_agent_deliveries(agent_ws, settle_s: float) -> list:
    """Alle chat.send.enc-Auslieferungen am Agenten-Kanal (Fake-Agent zählt)
    bis zum Stille-Fenster (settle_s) — sonstige Frames (hello/state)
    konsumiert und ignoriert."""
    out = []
    deadline = time.monotonic() + settle_s
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        try:
            frame = await agent_ws.receive_json(timeout=remaining)
        except asyncio.TimeoutError:
            break
        if frame.get("type") == "chat.send.enc":
            out.append(frame)
    return out


@pytest.mark.asyncio
async def test_w31_r3_doppel_flush_gleicher_client_msg_id_genau_ein_agent_delivery(
        tmp_path, monkeypatch, caplog):
    """Doppel-Flush-Leg: derselbe client_msg_id über eine FRISCHE E2E-Session
    (Reconnect-Retrie-Welt) → genau 1 Auslieferung am Agenten, zweite Annahme
    still verworfen (200 duplicate:true mit der ERSTEN Relay-msg_id)."""
    _start(tmp_path, monkeypatch)
    async with aiohttp.ClientSession() as http:
        watch = await _connect_watch(http)
        agent = await _connect_agent(http)
        # Annahme 1 (Erst-Spool-Flush):
        peer1 = await _establish_session(http, agent, watch, "w31-cmid-sess-0001")
        with caplog.at_level(logging.WARNING):
            r1 = await _post_chat(http, peer1, CHAT_ID, "spool probe 1", CMID)
        assert not r1.get("duplicate", False) and r1["delivered"] is True
        assert r1["queued"] is False
        first_msg = r1["msg_id"]
        # Fake-Agent zählt: die Erst-Annahme liefert GENAU EINEN Frame:
        deliveries1 = await _collect_agent_deliveries(agent, 1.2)
        assert len(deliveries1) == 1 and deliveries1[0]["msg_id"] == first_msg
        assert deliveries1[0]["chat_id"] == CHAT_ID
        # Annahme 2 = RETRY mit FRISCHER E2E-Session (Reconnect: neue
        # session_id, neue chat_id, frischer Ratchet-Nonce — nur der
        # client_msg_id bleibt derselbe Spool-Eintrag):
        peer2 = await _establish_session(http, agent, watch, "w31-cmid-sess-0002")
        assert peer2.session_id != peer1.session_id
        r2 = await _post_chat(http, peer2, CHAT_ID_2, "spool probe 1 (retry)", CMID)
        assert r2.get("duplicate") is True, f"kein Duplicate-Marker: {r2}"
        assert r2["msg_id"] == first_msg  # erste Relay-msg_id bleibt die Wahrheit
        assert r2["delivered"] is False and r2["queued"] is False
        assert "client_msg_id Wiederholung verworfen" in caplog.text  # ehrliche Zeile
        # Fake-Agent: keine Doppelnachricht — der Agenten-Kanal bleibt still:
        deliveries2 = await _collect_agent_deliveries(agent, 1.0)
        assert deliveries2 == [], "Agenten-Kanal wurde doppelt beliefert"
        await agent.close()
        await watch.close()


@pytest.mark.asyncio
async def test_w31_r3_alt_kompat_ohne_client_msg_id_auslieferung_je_annahme(
        tmp_path, monkeypatch):
    """Alt-Kompat-Leg: FEHLENDES client_msg_id (alte Uhr) = Auslieferung JE
    Annahme — kein 400, keine Pflicht-Validierung; Gift-Wert (> 64 Zeichen)
    zählt als Abwesenheit (fail-soft), ebenfalls keine 400."""
    _start(tmp_path, monkeypatch)
    async with aiohttp.ClientSession() as http:
        watch = await _connect_watch(http)
        agent = await _connect_agent(http)
        peer = await _establish_session(http, agent, watch, "w31-cmid-sess-alt")
        # Annahme 1 ohne Feld:
        r1 = await _post_chat(http, peer, CHAT_ID, "alt 1")
        assert r1["delivered"] is True and not r1.get("duplicate", False)
        m1 = r1["msg_id"]
        # Annahme 2 ohne Feld (frischer Ratchet-Zug, je Annahme neue msg_id):
        r2 = await _post_chat(http, peer, CHAT_ID, "alt 2")
        assert r2["delivered"] is True and not r2.get("duplicate", False)
        assert r2["msg_id"] != m1
        # Gift-Wert (> 64 Zeichen) = Abwesenheit → Auslieferung, KEIN 400:
        r3 = await _post_chat(http, peer, CHAT_ID, "alt 3", "x" * 100)
        assert r3["delivered"] is True and not r3.get("duplicate", False)
        deliveries = await _collect_agent_deliveries(agent, 1.2)
        assert len(deliveries) == 3, f"Agenten-Kanal beliefert {len(deliveries)}x"
        assert {d["msg_id"] for d in deliveries} == {m1, r2["msg_id"], r3["msg_id"]}
        await agent.close()
        await watch.close()


def test_w31_r3_merkliste_ttl_cap_fifo_und_wiederhol_still(monkeypatch):
    """Merklisten-Kern (Direkt-Welt): Wiederholung = still (erster msg_id
    bleibt), Scope je GERÄT (gleicher Wert auf anderem Gerät = frisch),
    TTL räumt Abgelaufenes + leere Geräte-Buckets, FIFO-Cap verdrängt den
    ÄLTESTEN je Gerät."""
    st = types.SimpleNamespace(chat_client_ids={})
    assert relay._chat_client_id_claim(st, WATCH, "c1", "relay-1") is None
    seen = relay._chat_client_id_claim(st, WATCH, "c1", "relay-2")
    assert seen is not None and seen["msg_id"] == "relay-1"  # Wiederholung still
    # Scope je Gerät — anderes Gerät, gleicher Wert = frisch:
    assert relay._chat_client_id_claim(st, "watch-w31-r3-2", "c1", "relay-3") is None
    # TTL: alter Eintrag räumt ab, frischer bleibt; leerer Geräte-Bucket weg:
    st.chat_client_ids[WATCH]["c2"] = {
        "ts": time.time() - relay._CHAT_CLIENT_ID_TTL_SECONDS - 5, "msg_id": "old"}
    st.chat_client_ids["watch-alt"] = {
        "c9": {"ts": time.time() - relay._CHAT_CLIENT_ID_TTL_SECONDS - 5,
               "msg_id": "old"}}
    relay._prune_chat_client_ids(st)
    assert "c2" not in st.chat_client_ids[WATCH]
    assert "watch-alt" not in st.chat_client_ids
    assert st.chat_client_ids[WATCH]["c1"]["msg_id"] == "relay-1"
    # FIFO-Cap: monkeypatch-Cap 2 → der ÄLTESTE (c1) fliegt, die neuesten bleiben:
    monkeypatch.setattr(relay, "_CHAT_CLIENT_ID_CAP", 2)
    assert relay._chat_client_id_claim(st, WATCH, "c3", "relay-3") is None
    assert relay._chat_client_id_claim(st, WATCH, "c4", "relay-4") is None
    bucket = st.chat_client_ids[WATCH]
    assert set(bucket) == {"c3", "c4"}
    assert len(bucket) == 2


def test_w31_r3_client_msg_id_norm_grenzwelt():
    """Norm-Grenz-Welt: Vertragsform (String 1-64, UTF-8, ohne Steuerzeichen)
    durch, alles andere = Abwesenheit (None → Alt-Verhalten, nie 400)."""
    assert relay._chat_client_id_norm("w123-1") == "w123-1"
    assert relay._chat_client_id_norm("  spacy id  ") == "spacy id"
    assert relay._chat_client_id_norm(None) is None
    assert relay._chat_client_id_norm("") is None
    assert relay._chat_client_id_norm("   ") is None
    assert relay._chat_client_id_norm(7) is None
    assert relay._chat_client_id_norm("x" * 65) is None
    assert relay._chat_client_id_norm("x" * 64) == "x" * 64
    assert relay._chat_client_id_norm("zeile\numb") is None
    assert relay._chat_client_id_norm("✓ok") == "✓ok"  # UTF-8 ok, len ok
