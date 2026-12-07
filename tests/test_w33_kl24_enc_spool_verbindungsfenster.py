"""W33-KL24 Kind 1: Beim Verbinden ausgelieferter enc-Spool ging still verloren.

Lauf-23-Befund am Emulator (w33-l23k2): der Phone-Spool-Flush lief beim
Geräte-Connect VOR der Session-Bestätigung — die App verarbeitete die
"ausgeliefert" gemeldeten enc-Rahmen an keiner Stelle (keine Logzeile,
Verlauf unverändert, Text fehlt). Der Relay hielt die Rahmen für zustellt
und räumte die Outbox; die App verlor sie im Verbindungs-Fenster (App
verbindet im Start-Fenster zweimal, der erste Socket wird sofort verworfen;
eine E2E-Session existiert dort erst nach dem Neu-Handshake).

Fix (Server-Seite): enc-Frames der je-Gerät-Outbox warten beim Connect auf
die Session-Bestätigung des Geräts (zugestellter crypto.hello_ack) oder auf
das Grace-Fenster (Gerät mit intakter Session — kein Neu-Handshake).
"""

import asyncio
import json
import os
import sys
import time

import aiohttp
import pytest

from tools.android_relay import start_relay, stop_relay

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                     "..", "contrib", "hermes-chat-plugin")
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402

import tests.test_media_relay as _media_tests  # noqa: E402

_recv_until = _media_tests._recv_until


AGENT_TOKEN = "kl24-agent-token"
CODE = "KL24CODE1"
IK_PRIV = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
IK_PUB = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
SPK_PRIV = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0"
SPK_PUB = "52a5524b0c32e8a47f239ab6ca8e42c3b9316a54cae4854ecdb5889311cc9a7e"

IDENTITY = {"identity_priv": IK_PRIV, "identity_pub": IK_PUB,
            "prekey_priv": SPK_PRIV, "prekey_pub": SPK_PUB}

DEVICE_A = "device-kl24a"
PORT = 19997


@pytest.fixture(autouse=True)
def _kl24_reset():
    from tools.android_relay import _chat_rate_hits, _chat_rate_lock
    with _chat_rate_lock:
        _chat_rate_hits.clear()  # Rate-Slots kollidieren nicht über Testgrenzen
    yield
    with _chat_rate_lock:
        _chat_rate_hits.clear()
    stop_relay()


def _write_registry(tmp_path) -> str:
    path = tmp_path / "relay-devices.json"
    path.write_text(json.dumps({
        "v": 2, "ts": 0,
        "devices": {
            DEVICE_A: {"alias": "K24", "admin": True, "epoch_of_enroll": 1},
        },
    }), encoding="utf-8")
    return str(path)


def _write_config(tmp_path) -> str:
    path = tmp_path / "relay-config.json"
    path.write_text(json.dumps({
        "ANDROID_AGENT_TOKEN_ALPHA": AGENT_TOKEN,
        "ANDROID_AGENT_DISPLAY_ALPHA": "Alpha",
        "CHAT_RATE_PER_SECOND": 50,
        "ANDROID_AGENT_IDENTITY_ALPHA": IK_PUB,
        "ANDROID_AGENT_PREKEY_ALPHA": SPK_PUB,
        "ANDROID_AGENT_FINGERPRINT_ALPHA":
            _ph3_adapter.fingerprint_of_pub(bytes.fromhex(IK_PUB)),
    }), encoding="utf-8")
    return str(path)


def _start(tmp_path, monkeypatch, grace: str = "1.5") -> str:
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", _write_registry(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_ENC_SPOOL_CONNECT_GRACE_S", grace)
    start_relay(pairing_code=CODE, port=PORT)
    return f"http://127.0.0.1:{PORT}"


async def _connect(http, device_id=DEVICE_A):
    phone = await http.ws_connect(
        f"ws://127.0.0.1:{PORT}/ws",
        headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": device_id})
    frame = await phone.receive_json(timeout=6)
    assert frame["type"] == "relay.state"
    agent_ws = await http.ws_connect(
        f"ws://127.0.0.1:{PORT}/agent_ws",
        headers={"Authorization": f"Bearer {AGENT_TOKEN}"})
    parked: list = []
    await _recv_until(phone, "relay.state", timeout=6, parked=parked)  # Presence-Push
    assert all(f["type"] != "chat.event.enc" for f in parked), parked
    return phone, agent_ws


async def _handshake(http, base, agent_ws, phone_ws, device_id,
                     session_id, chat_id):
    """E2E-Handshake je Gerät: /crypto_hello → Agent-ack → ack ans Phone."""
    peer = _ph3_adapter.PhoneCryptoPeer("alpha", IK_PUB, SPK_PUB)
    hello = peer.make_hello(session_id)
    resp = await http.post(f"{base}/crypto_hello",
                           json={**hello, "device_id": device_id},
                           headers={"Authorization": f"Bearer {CODE}"})
    assert resp.status == 200
    hello_frame = await agent_ws.receive_json(timeout=6)
    assert hello_frame["type"] == "crypto.hello"
    agent_session, ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
        hello_frame, IDENTITY)
    await agent_ws.send_json(ack)
    ack_frame = await _recv_until(phone_ws, "crypto.hello_ack", timeout=6)
    peer.consume_ack(ack_frame)
    return peer, agent_session


async def _wait_device_gone(timeout=5.0):
    import tools.android_relay as R
    state = R._relay_instance
    assert state is not None
    deadline = time.monotonic() + timeout
    while state.devices.get(DEVICE_A) is not None:
        assert time.monotonic() < deadline, "Phone-Slot bleibt am Relay hängen"
        await asyncio.sleep(0.02)


async def _wait_outbox_nonempty(timeout=5.0):
    import tools.android_relay as R
    state = R._relay_instance
    deadline = time.monotonic() + timeout
    while not state.device_outbox.get(DEVICE_A):
        assert time.monotonic() < deadline, "chat.reply.enc wurde nicht gespoolt"
        await asyncio.sleep(0.02)


async def _assert_no_enc_frame(phone, window=0.8):
    """Verbindungs-Fenster: KEIN enc-Frame darf die App erreichen."""
    deadline = time.monotonic() + window
    while time.monotonic() < deadline:
        remaining = deadline - time.monotonic()
        try:
            frame = await phone.receive_json(timeout=max(0.05, remaining))
        except asyncio.TimeoutError:
            return
        assert not str(frame.get("type") or "").endswith(".enc"), (
            f"enc-Frame im Verbindungs-Fenster zugestellt: {frame.get('type')}")


class TestW33Kl24EncSpoolVerbindungsfenster:

    def test_enc_spool_bis_hello_ack_halten(self, tmp_path, monkeypatch):
        """Nach dem Verbinden darf der Relay den enc-Spool NICHT beim
        Connect zustellen; erst der crypto.hello_ack DIESER Verbindung
        öffnet ihn (Neustart-Welt: der erste enc-Frame ist alt-Session-
        gebunden und unverarbeitbar, solange der Neu-Handshake läuft)."""
        return asyncio.run(self._run(tmp_path, monkeypatch))

    async def _run(self, tmp_path, monkeypatch) -> None:
        base = _start(tmp_path, monkeypatch)
        async with aiohttp.ClientSession() as http:
            phone, agent_ws = await _connect(http)
            peer, agent_session = await _handshake(
                http, base, agent_ws, phone, DEVICE_A, "kl24sess-a-0001",
                "chat-kl24a")

            # Phone offline → Agent-Antwort landet in der Geräte-Outbox.
            await phone.close()
            await _wait_device_gone()
            reply = agent_session.encrypt_frame(
                "chat.reply.enc", "chat-kl24a",
                {"text": "KL24-Spool-Antwort", "msg_id": "mkl24a"},
                clear={"msg_id": "mkl24a"})
            await agent_ws.send_json(reply)
            await _wait_outbox_nonempty()

            # Reconnect des Geräts (Neustart-Welt) — enc bleibt WAIT, bis der
            # Ack der NEUEN Verbindung ankommt.
            phone2 = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": f"Bearer {CODE}",
                         "X-Device-Id": DEVICE_A})
            frame = await phone2.receive_json(timeout=6)
            assert frame["type"] == "relay.state"
            await _assert_no_enc_frame(phone2, window=0.8)

            # Neu-Handshake (wie die App es im PH-FIX-B-Zwang tut) → Ack der
            # neuen Verbindung → Flush öffnet: der gespoolte Frame fließt.
            await _handshake(http, base, agent_ws, phone2, DEVICE_A,
                             "kl24sess-b-0002", "chat-kl24b")
            event = await _recv_until(phone2, "chat.event.enc", timeout=4)
            assert event["chat_id"] == "chat-kl24a"
            assert peer.decrypt_frame(event)["text"] == "KL24-Spool-Antwort"

            await phone2.close()
            await agent_ws.close()

    def test_enc_spool_replace_rennen_alt_liefert_nicht_neu_aus(
            self, tmp_path, monkeypatch):
        """Replace-Rennen (W33-L31): die Warte-Aufgabe der ALTEN Verbindung
        (Festgehaltener Slot beim Planen) darf den gespoolten enc-Rahmen
        NICHT an der NEUEN Verbindung ausliefern, bevor deren eigene
        Bestätigung bzw. deren eigenes Grace-Fenster fertig ist — sonst
        liefert der Frame an eine E2E-Session, die es dort noch nicht gibt
        (stiller Verlust, s. Lauf-23)."""
        return asyncio.run(self._run_replace(tmp_path, monkeypatch))

    async def _run_replace(self, tmp_path, monkeypatch) -> None:
        base = _start(tmp_path, monkeypatch, grace="3.0")
        async with aiohttp.ClientSession() as http:
            phone, agent_ws = await _connect(http)
            peer, agent_session = await _handshake(
                http, base, agent_ws, phone, DEVICE_A, "kl24sess-d-0004",
                "chat-kl24d")

            await phone.close()
            await _wait_device_gone()
            reply = agent_session.encrypt_frame(
                "chat.reply.enc", "chat-kl24d",
                {"text": "KL24-Replace-Antwort", "msg_id": "mkl24d"},
                clear={"msg_id": "mkl24d"})
            await agent_ws.send_json(reply)
            await _wait_outbox_nonempty()

            # Erster Reconnect OHNE Neu-Handshake → Connect-Flush plant die
            # enc-Warte-Aufgabe DIESER Verbindung (Grace läuft hier ab).
            phone2 = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": f"Bearer {CODE}",
                         "X-Device-Id": DEVICE_A})
            frame = await phone2.receive_json(timeout=6)
            assert frame["type"] == "relay.state"

            # Replace-Rennen: zweiter Reconnect NOCH im Grace-Fenster der
            # ersten Warte-Aufgabe — der Geräte-Slot wird ersetzt.
            await asyncio.sleep(0.5)
            phone3 = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": f"Bearer {CODE}",
                         "X-Device-Id": DEVICE_A})
            frame = await phone3.receive_json(timeout=6)
            assert frame["type"] == "relay.state"

            # Die abgelaufene Warte-Aufgabe der ALTEN Verbindung (Ablauf bei
            # +3.0 s) gilt NICHT für die dritte: deren eigenes Fenster läuft
            # erst von ihrem Connect aus — ein enc-Frame davor umgeht es.
            await _assert_no_enc_frame(phone3, window=2.7)
            event = await _recv_until(phone3, "chat.event.enc", timeout=6)
            assert event["chat_id"] == "chat-kl24d"
            assert peer.decrypt_frame(event)["text"] == "KL24-Replace-Antwort"

            await phone2.close()
            await phone3.close()
            await agent_ws.close()

    def test_enc_spool_nach_grace_trotzdem(self, tmp_path, monkeypatch):
        """Ohne Neu-Handshake (intakte lokale Session) läuft der enc-Spool
        nach dem Grace-Fenster trotzdem — Verlustfreiheit bleibt erhalten,
        nur aus dem stümperhaften Verbindungs-Fenster heraus."""
        return asyncio.run(self._run_grace(tmp_path, monkeypatch))

    async def _run_grace(self, tmp_path, monkeypatch) -> None:
        base = _start(tmp_path, monkeypatch)
        async with aiohttp.ClientSession() as http:
            phone, agent_ws = await _connect(http)
            peer, agent_session = await _handshake(
                http, base, agent_ws, phone, DEVICE_A, "kl24sess-c-0003",
                "chat-kl24c")

            await phone.close()
            await _wait_device_gone()
            reply = agent_session.encrypt_frame(
                "chat.reply.enc", "chat-kl24c",
                {"text": "KL24-Grace-Antwort", "msg_id": "mkl24c"},
                clear={"msg_id": "mkl24c"})
            await agent_ws.send_json(reply)
            await _wait_outbox_nonempty()

            # Reconnect OHNE Neu-Handshake → kein Ack → Grace-Fenster
            # (1.5 s) trägt den Frame nach.
            phone2 = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": f"Bearer {CODE}",
                         "X-Device-Id": DEVICE_A})
            frame = await phone2.receive_json(timeout=6)
            assert frame["type"] == "relay.state"
            await _assert_no_enc_frame(phone2, window=0.6)
            event = await _recv_until(phone2, "chat.event.enc", timeout=6)
            assert event["chat_id"] == "chat-kl24c"
            assert peer.decrypt_frame(event)["text"] == "KL24-Grace-Antwort"

            await phone2.close()
            await agent_ws.close()
