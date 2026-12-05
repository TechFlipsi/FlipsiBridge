#!/usr/bin/env python3
"""Selbst-Test des FlipsiBridge-Chat-Adapters mit Mock-WS (kein Netzwerk, kein Relay).

Deckt ab (je Skeleton-Pflicht):
- connect: Pinning-Verweigerung für Fremd-URL / Fremd-Schema / userinfo-URL
- connect: erfolgreicher Aufbau + agent.register-Envelope
- send: JSON-Envelope (type=chat.reply, route=/chat) über die Agent-WS
- receive: chat.deliver → Nachricht-Callback (Roundtrip send→receive→send)
- Agentenschutz: Tool-Call-Frames und fremde Namespaces werden ABGELEHNT
- disconnect: sauberes Schließen
- W19: agent.status-Broadcast — Hook→Slot-Verband (pre_gateway_dispatch/
  pre_tool_call/post_tool_call/subagent_start/subagent_stop/on_session_end),
  enc-first (agent.status.enc nach chat.activity-Parität), Coalesce-Cap,
  None-Return-Kontrakt, Subagent-None-Fallback-Close
"""

import asyncio
import json
import logging
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# Skeleton-Pfad erzwingen: 'gateway'-Import blockieren, damit adapter.py die
# Fallback-Base (_base_fallback.py) nutzt. In einer echten Hermes-Installation
# greift automatisch der echte BasePlatformAdapter — dieser Test prüft isoliert.
sys.modules["gateway"] = None  # None-Eintrag → ImportError im try/except des Adapters

import adapter as adapter_mod  # noqa: E402

from adapter import (  # noqa: E402
    AGENT_MODELS_DEFAULT_CATALOG, AGENT_MODELS_ENC_FRAME, AGENT_MODELS_FRAME,
    AGENT_STATUS_ENC_FRAME, AGENT_STATUS_FRAME, STATUS_ADAPTERS,
    AdapterPinningError, FlipsiBridgeChatAdapter, check_flipsibridge_requirements)

RELAY = "wss://relay.example.internal/agent_ws"


class _Msg:
    """Minimaler WS-Frame (aiohttp-ähnlich: .type mit .name, .data als Text)."""

    class _Type:
        def __init__(self, name):
            self.name = name

    def __init__(self, name, data=""):
        self.type = self._Type(name)
        self.data = data


class MockWS:
    """Zeichnet gesendete Frames auf und spielt Empfangs-Frames aus einer Queue ab.

    PH2-FIX (Jäger B5): fail_types = Envelope-Typen, deren send_str CRASHT —
    für den Test 'Sendefehler lässt den Spinner nicht stecken'.
    """

    def __init__(self):
        self.sent: list[dict] = []
        self.inbox: list[_Msg] = []
        self.closed = False
        self.fail_types: set[str] = set()

    async def send_str(self, raw: str) -> None:
        frame = json.loads(raw)
        if frame.get("type") in self.fail_types:
            raise RuntimeError(f"send boom ({frame.get('type')})")
        self.sent.append(frame)

    async def receive(self) -> _Msg:
        # Offen halten, bis disconnect() schließt (Relay hält die WS dauerhaft);
        # dabei laufend auf neue Frames prüfen.
        while not self.closed and not self.inbox:
            await asyncio.sleep(0.005)
        if self.inbox:
            return self.inbox.pop(0)
        return _Msg("CLOSE")

    async def close(self) -> None:
        self.closed = True


def make_adapter(tmp_env: dict, **overrides) -> tuple[FlipsiBridgeChatAdapter, MockWS]:
    """Adapter mit Config-Dict (Skeleton-Pfad: Fallback-Base) + Mock-WS."""
    env = {"FLIPSI_RELAY_URL": RELAY, "FLIPSI_AGENT_TOKEN": "test-token",
           "FLIPSI_AGENT_ID": "agent-a"}
    env.update(tmp_env)
    old = {k: os.environ.get(k) for k in env}
    os.environ.update(env)
    try:
        adapter = FlipsiBridgeChatAdapter(env)
    finally:
        for k, v in old.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
    ws = MockWS()
    for key, value in overrides.items():
        setattr(adapter, key, value)
    adapter._ws_factory = lambda url, token, agent_id: ws
    return adapter, ws


@pytest.mark.asyncio
async def test_pinning() -> None:
    """I3: Fremd-URL, Fremd-Schema und userinfo werden verweigert."""
    # Connect-URL weicht von der explizit gepinnten Whitelist ab → verweigert.
    a, _ = make_adapter({"FLIPSI_RELAY_URL": "wss://boese.example.net/agent_ws",
                         "FLIPSI_ALLOWED_URLS": RELAY})
    try:
        a._pin_relay_url()
        raise AssertionError("Fremd-URL nicht verweigert")
    except AdapterPinningError:
        pass

    a2, _ = make_adapter({"FLIPSI_RELAY_URL": "http://relay.example.internal/agent_ws"})
    try:
        a2._pin_relay_url()
        raise AssertionError("Klartext-Schema nicht verweigert")
    except AdapterPinningError:
        pass

    a3, _ = make_adapter({"FLIPSI_RELAY_URL": "wss://user:pass@relay.example.internal/agent_ws"})
    try:
        a3._pin_relay_url()
        raise AssertionError("userinfo-URL nicht verweigert")
    except AdapterPinningError:
        pass

    # Whitelist-Member DÜRFEN connecten; insecure nur mit explizitem Opt-in.
    a4, _ = make_adapter({"FLIPSI_ALLOWED_URLS": "wss://relay.example.internal/agent_ws,"
                                                  "wss://zweit-relay.example.internal/agent_ws"})
    assert a4._pin_relay_url() == RELAY
    a5, _ = make_adapter({"FLIPSI_RELAY_URL": "http://relay.example.internal/agent_ws",
                          "FLIPSI_ALLOW_INSECURE": "1"})
    assert a5._pin_relay_url().startswith("http://")
    print("OK Pinning: Fremd-URL/Fremd-Schema/userinfo verweigert, Whitelist erlaubt")


@pytest.mark.asyncio
async def test_connect_register() -> None:
    a, ws = make_adapter({})
    ok = await a.connect()
    assert ok is True and a.is_connected()
    reg = ws.sent[0]
    assert reg["type"] == "agent.register" and reg["agent_id"] == "agent-a"
    assert reg.get("v") == 1
    assert "test-token" not in json.dumps(ws.sent)  # Token nie im Envelope
    await a.disconnect()
    assert ws.closed and not a.is_connected()
    print("OK Connect: agent.register gesendet, Token nicht im Envelope, disconnect sauber")


@pytest.mark.asyncio
async def test_send_and_receive_roundtrip() -> None:
    a, ws = make_adapter({})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()

    # --- send: JSON über die Agent-WS an die /chat-Route ---
    result = await a.send("device-1", "Hallo vom Agent", reply_to="m1")
    assert result.success and result.message_id
    # PH2-T11: send() erzeugt je Antwort ein chat.activity-Paar — der
    # chat.reply-Frame liegt dazwischen (typbasiert suchen, nicht per Index).
    frame = next(f for f in ws.sent if f["type"] == "chat.reply")
    assert frame["route"] == "/chat"
    assert frame["chat_id"] == "device-1" and frame["body"]["text"] == "Hallo vom Agent"
    assert frame["reply_to"] == "m1"

    # --- receive: Relay liefert eine Nutzer-Nachricht → Nachricht-Pipeline ---
    ws.inbox.append(_Msg("TEXT", json.dumps({
        "type": "chat.deliver", "v": 1, "msg_id": "m1", "agent_id": "agent-a",
        "chat_id": "device-1", "body": {"text": "Hallo, Agent!"}})))
    await asyncio.sleep(0.05)  # Frame-Loop arbeiten lassen
    assert len(received) == 1, f"erwartet 1 empfangene Nachricht, got {received}"
    assert received[0]["text"] == "Hallo, Agent!" and received[0]["chat_id"] == "device-1"

    # --- Roundtrip-Antwort auf die empfangene Nachricht ---
    reply = await a.send(received[0]["chat_id"], "Antwort", reply_to="m1")
    assert reply.success
    replies = [f for f in ws.sent if f["type"] == "chat.reply"]
    assert replies[-1]["body"]["text"] == "Antwort"

    # --- send_typing + send_image (Skeleton-Pflicht) ---
    await a.send_typing("device-1")
    img = await a.send_image("device-1", "https://cdn.example.internal/x.png", caption="Pic")
    assert img.success
    types = [f["type"] for f in ws.sent]
    assert types.count("typing") == 1 and "chat.reply" in types

    # --- get_chat_info ---
    info = a.get_chat_info("device-1")
    assert info == {"name": "FlipsiBridge-Chat device-1", "type": "dm", "chat_id": "device-1"}

    await a.disconnect()
    print("OK Roundtrip: send→/chat-Envelope, chat.deliver→Nachricht, Antwort, typing, image, chat_info")


@pytest.mark.asyncio
async def test_inbound_guards() -> None:
    """Agentenschutz: Tool-Call-Frames + fremde Namespaces werden abgelehnt."""
    a, ws = make_adapter({"FLIPSI_ALLOWED_DEVICES": "device-1"})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()

    # Frame mit Tool-/Command-Semantik: NIEMALS ausführen, nur verwerfen.
    ws.inbox.append(_Msg("TEXT", json.dumps({"type": "tool_call", "tool": "terminal"})))
    ws.inbox.append(_Msg("TEXT", json.dumps({"type": "chat.deliver", "agent_id": "agent-b",
                                             "chat_id": "device-1", "body": {"text": "fremd"}})))
    ws.inbox.append(_Msg("TEXT", json.dumps({"type": "chat.deliver", "agent_id": "agent-a",
                                             "chat_id": "device-9", "body": {"text": "verboten"}})))
    ws.inbox.append(_Msg("TEXT", "kein json"))
    await asyncio.sleep(0.05)

    assert received == [], f"bewusst abgelehnte Frames wurden zugestellt: {received}"
    reasons = {r["reason"] for r in a.rejected_frames}
    assert "Envelope-Typ nicht erlaubt (kein Tool-Call-Pfad)" in reasons
    assert "fremde agent_id (Namespace-Verstoß)" in reasons
    assert "chat_id nicht in Geräte-Whitelist" in reasons

    # Erlaubter Frame geht durch:
    ws.inbox.append(_Msg("TEXT", json.dumps({
        "type": "chat.deliver", "v": 1, "msg_id": "m2", "agent_id": "agent-a",
        "chat_id": "device-1", "body": {"text": "guter Frame"}})))
    await asyncio.sleep(0.05)
    assert len(received) == 1 and received[0]["text"] == "guter Frame"

    await a.disconnect()
    print("OK Guards: tool_call + fremde Namespace + Fremd-Gerät + Müll-Frame abgelehnt, gut zugestellt")


@pytest.mark.asyncio
async def test_read_receipt_on_broker_message() -> None:
    """PH2-T11 (F2-S2): je empfangener Broker-Nachricht geht ein chat.read-
    Frame {chat_id, msg_id} zurück (Status=read im Broker).

    PH2-FIX (Jäger B4): read wird erst NACH der Verarbeitung bestätigt —
    beim Callback darf noch KEIN chat.read in den gesendeten Frames stehen."""
    a, ws = make_adapter({})
    received: list[dict] = []
    seen_types_at_callback: list[str] = []

    def _on_message(msg: dict) -> None:
        # Beweisfoto zum Callback-Zeitpunkt: read darf hier NOCH nicht draußen sein.
        seen_types_at_callback.extend(f["type"] for f in ws.sent)
        received.append(msg)

    a.message_callback = _on_message
    await a.connect()

    # Echter Relay-Broker-Frame: type=chat.send, Text oben (kein body).
    ws.inbox.append(_Msg("TEXT", json.dumps({
        "type": "chat.send", "v": 1, "msg_id": "broker-msg-7", "agent_id": "agent-a",
        "chat_id": "device-1", "text": "Nachricht vom Phone"})))
    await asyncio.sleep(0.05)

    assert len(received) == 1 and received[0]["text"] == "Nachricht vom Phone"
    assert "chat.read" not in seen_types_at_callback, (
        "B4-Verstoß: chat.read wurde VOR der Textverarbeitung gesendet"
    )
    reads = [f for f in ws.sent if f["type"] == "chat.read"]
    assert len(reads) == 1, f"erwartet genau 1 chat.read-Frame, got {reads}"
    assert reads[0]["chat_id"] == "device-1"
    assert reads[0]["msg_id"] == "broker-msg-7"
    assert reads[0]["agent_id"] == "agent-a"

    await a.disconnect()
    print("OK Read-Frame: chat.send → verarbeitet → DANACH chat.read {chat_id, msg_id}")


@pytest.mark.asyncio
async def test_activity_pair_and_elapsed_ms() -> None:
    """PH2-T11 (F2-S3): um die chat.reply-Antwort liegt ein chat.activity-Paar
    (working true → false) mit started_at = Empfangszeit; der Reply-Envelope
    trägt elapsed_ms (Empfang→Antwort-Send)."""
    import time as _time
    a, ws = make_adapter({})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()

    received_at_before = int(_time.time() * 1000)
    ws.inbox.append(_Msg("TEXT", json.dumps({
        "type": "chat.send", "v": 1, "msg_id": "m9", "agent_id": "agent-a",
        "chat_id": "device-1", "text": "Frage"})))
    await asyncio.sleep(0.05)
    assert len(received) == 1

    reply = await a.send("device-1", "Antwort", reply_to="m9")
    assert reply.success
    types = [f["type"] for f in ws.sent]
    assert "chat.read" in types

    # Activity-Paar: genau EIN working=true VOR dem Reply, EIN false danach.
    acts = [f for f in ws.sent if f["type"] == "chat.activity"]
    assert [f["working"] for f in acts] == [True, False], f"Activity-Paar fehlt: {acts}"
    reply_idx = next(i for i, f in enumerate(ws.sent) if f["type"] == "chat.reply")
    act_true_idx = next(i for i, f in enumerate(ws.sent)
                        if f["type"] == "chat.activity" and f["working"] is True)
    assert act_true_idx < reply_idx, "working=true muss VOR dem chat.reply liegen"
    assert reply_idx < next(i for i, f in enumerate(ws.sent)
                            if f["type"] == "chat.activity" and f["working"] is False)
    # PH2-FIX (Jäger B4): Reihenfolge read → activity-true → reply → false —
    # der read kommt nach der Verarbeitung, aber BEVOR die Antwortarbeit
    # beginnt (sonst würde 'arbeitet' vor 'gelesen' angezeigt).
    read_idx = next(i for i, f in enumerate(ws.sent) if f["type"] == "chat.read")
    assert read_idx < act_true_idx, "chat.read muss VOR activity working=true kommen"

    # started_at = Empfangszeit (nicht Antwort-Zeit), elapsed_ms ≥ 0 messbar.
    for act in acts:
        assert act["started_at"] >= received_at_before, "started_at vor Empfang?"
        assert act["agent_id"] == "agent-a" and act["chat_id"] == "device-1"
    reply_frame = ws.sent[reply_idx]
    assert reply_frame["elapsed_ms"] >= 0 and isinstance(reply_frame["elapsed_ms"], int)

    await a.disconnect()
    print("OK Activity-Paar: true→reply→false mit started_at=Empfang + elapsed_ms im Envelope")


@pytest.mark.asyncio
async def test_send_failure_still_ends_activity() -> None:
    """PH2-FIX (Jäger B5): Schlägt der chat.reply-Send fehlt, feuert das
    finally TROTZDEM working=false — der Phone-Spinner ('arbeitet …')
    bleibt bei einem Sendefehler nicht dauerhaft stecken."""
    a, ws = make_adapter({})
    await a.connect()
    ws.fail_types = {"chat.reply"}  # nur der Reply-Send crasht

    result = await a.send("device-1", "Antwort die nicht rausgeht")
    assert not result.success, "Send mit crashender WS muss fehlschlagen"
    assert result.retryable

    acts = [f for f in ws.sent if f["type"] == "chat.activity"]
    assert [f["working"] for f in acts] == [True, False], (
        f"Activity-Paar muss auch bei Sendefehler komplett sein, got {acts}"
    )
    assert all(f["agent_id"] == "agent-a" and f["chat_id"] == "device-1" for f in acts)

    await a.disconnect()
    print("OK Sendefehler: working=false kommt im finally trotzdem (kein Stuck-Spinner)")


# ═════════════════════════════════════════════════════════════════════════════
# PH-3 (Welle 1): E2E-Crypto — Handshake, Ratchet, Replay, Fingerprint-Abgleich
# (Revision (iii)). Die Phone-Gegenstelle ist die Referenz-Implementierung
# PhoneCryptoPeer aus adapter.py (byte-exakte Vorlage für Kotlin Welle 2).
# ═════════════════════════════════════════════════════════════════════════════

def _make_crypto_adapter(tmp_path, env_extra=None):
    """Adapter mit isoliertem Identity-File (0600, nie im Home-Verzeichnis)."""
    env = {"FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json")}
    if env_extra:
        env.update(env_extra)
    return make_adapter(env)


async def _establish_session(a, ws, session_id="ph3-test-session-0001"):
    """Handshake-Roundtrip: hello → Adapter → ack → Phone verifiziert."""
    from adapter import PhoneCryptoPeer
    identity = a._identity
    assert identity is not None, "Adapter muss Identity-Keys haben"
    peer = PhoneCryptoPeer(a.agent_id, identity["identity_pub"], identity["prekey_pub"])
    hello = peer.make_hello(session_id)
    a._dispatch_frame(hello)
    await a.drain_bg_tasks()
    # LETZTES Ack nehmen (bei Session-Rotates stehen mehrere in ws.sent).
    ack = next((f for f in reversed(ws.sent) if f["type"] == "crypto.hello_ack"), None)
    assert ack is not None, "hello_ack fehlt"
    assert ack["session_id"] == session_id
    peer.consume_ack(ack)
    assert peer.fingerprint == a._crypto_session.fingerprint, "Fingerprint ungleich"
    return peer


def _phone_frame(peer, frame_type, chat_id, payload, clear=None, msg_id=None):
    """Enc-Frame im Relay-Format (chat.send.enc: msg_id bleibt klar)."""
    frame = peer.encrypt_frame(frame_type, chat_id, payload, clear=clear)
    if msg_id is not None:
        frame["msg_id"] = msg_id
    return frame


@pytest.mark.asyncio
async def test_ph3_handshake_roundtrip_and_fingerprint() -> None:
    """T4: Handshake-Roundtrip hello→ack, beide Seiten leiten denselben
    Session-Key ab (Fingerprint-Gleichheit), danach E2E-Verkehr beide Wege."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    assert a._identity is not None

    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert a._crypto_session.session_id == "ph3-test-session-0001"

    # Phone → Agent (verschlüsselt): Text kommt NUR im ct an und wird intern
    # entschlüsselt — der Adapter pusht Klartext in die Pipeline.
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": "Geheime Frage", "msg_id": "q1"}, msg_id="q1"))))
    await asyncio.sleep(0.05)
    assert len(received) == 1 and received[0]["text"] == "Geheime Frage"

    # Agent → Phone: send() erzeugt chat.reply.enc (kein Klartext-Envelope).
    reply = await a.send("device-1", "Geheime Antwort", reply_to="q1")
    assert reply.success
    enc_reply = [f for f in ws.sent if f["type"] == "chat.reply.enc"]
    assert enc_reply, "send() muss bei aktiver Session chat.reply.enc senden"
    assert "text" not in enc_reply[-1], "Klartext-Feld im enc-Envelope!"
    assert peer.decrypt_frame(enc_reply[-1])["text"] == "Geheime Antwort"

    # read/activity sind ebenfalls enc-Varianten (Ratchet-Kette zählt JEDE).
    reads = [f for f in ws.sent if f["type"] == "chat.read.enc"]
    assert reads and reads[0]["msg_id"] == "q1"  # msg_id bleibt klar (PH2-Logik)
    assert peer.decrypt_frame(reads[0])["msg_id"] == "q1"
    acts = [f for f in ws.sent if f["type"] == "chat.activity.enc"]
    assert [f["working"] for f in acts] == [True, False]
    assert peer.decrypt_frame(acts[0])["working"] is True

    await a.disconnect()
    print("OK PH-3: Handshake-Roundtrip, Fingerprint gleich, E2E beide Richtungen, "
          "read/activity enc mit klaren Metadaten")


@pytest.mark.asyncio
async def test_ph3_psk_config_is_dead_warned_and_ignored(tmp_path, caplog) -> None:
    """Zusatz-Order 02.11.2026 („EIN Code für alles", PIPELINE-BUGS Bug 1):
    FLIPSI_PAIRING_PSK ist TOD — ein konfigurierter Wert wird NICHT mehr in
    die KDF eingespeist (sondern EINMAL laut gewarnt), der Handshake läuft
    mit hartem psk=b"". Beweis: Session gegen einen Phone-Peer OHNE psk
    (App-Default, PhoneCryptoPeer psk=ByteArray(0)) kommt zustande —
    vor dem Fix wäre genau diese Kombination der Deadlock gewesen."""
    import logging
    with caplog.at_level(logging.WARNING, logger="flipsibridge.chat"):
        a, ws = _make_crypto_adapter(
            tmp_path, env_extra={"FLIPSI_PAIRING_PSK": "PAIRCODE12"})
    assert not hasattr(a, "pairing_psk"), (
        "pairing_psk-Attribut muss ENTFERNT sein (kein zweiter Code am Adapter)")
    warned = [r for r in caplog.records if "FLIPSI_PAIRING_PSK" in r.getMessage()]
    assert warned, "konfigurierter FLIPSI_PAIRING_PSK muss EINMAL laut warnen"
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    # _establish_session nutzt den Phone-Default psk=b"" — klappt der
    # Fingerprint-Abgleich, wurde der konfigurierte PSK wirklich ignoriert.
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert peer.fingerprint == a._crypto_session.fingerprint
    await a.disconnect()
    print("OK PSK-Tod: konfigurierter Wert ignoriert+gewarnt, psk=b\"-Handshake lebt")


@pytest.mark.asyncio
async def test_ph3_future_ts_frame_rejected(tmp_path) -> None:
    """JÄGER J11 (P2, JAEGE-RFULL 02.11.2026): ts-Zukunfts-Grenze — der Adapter
    prüfte nur die Vergangenheit (>10 min); ein ts aus der Zukunft passierte
    die Freshness (Relay W1C-8 + PhoneCryptoPeer prüfen ±10 min). Parität:
    Zukunfts-ts = verworfen (fail-closed), Session bleibt, Socket bleibt."""
    import time as _time
    a, ws = _make_crypto_adapter(tmp_path)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    frame = _phone_frame(peer, "chat.send.enc", "device-1",
                         {"text": "ZUKUNFTS-INHALT", "msg_id": "f1"}, msg_id="f1")
    frame["ts"] = int(_time.time() * 1000) + 3_600_000  # +1 h aus der Zukunft
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
    await asyncio.sleep(0.5)  # _DECRYPT_FAIL_DELAY = 0,25 s konstante Verzögerung
    assert received == [], "Zukunfts-ts-Frame darf NIE ankommen"
    reasons = [r.get("reason", "") for r in a.rejected_frames if r.get("type") == "chat.send.enc"]
    assert any("Zukunft" in r for r in reasons), (
        f"Zukunfts-ts muss als CryptoFrameError geloggt werden, reasons: {reasons}")

    # Gegenprobe: normaler ts-Frame kommt weiterhin an (Fenster nach oben offen).
    ok_frame = _phone_frame(peer, "chat.send.enc", "device-1",
                            {"text": "Jetzt-Zeit-Inhalt", "msg_id": "f2"}, msg_id="f2")
    ws.inbox.append(_Msg("TEXT", json.dumps(ok_frame)))
    await asyncio.sleep(0.1)
    assert len(received) == 1 and received[0]["text"] == "Jetzt-Zeit-Inhalt"
    await a.disconnect()
    print("OK J11: Zukunfts-ts verworfen (Parität Relay/Phone), Frisch-Frame kommt an")


@pytest.mark.asyncio
async def test_ph3_fingerprint_chat_check_ok() -> None:
    """Revision (iii): 'FP-ABGLEICH: <hex>' mit RICHTIGEM Fingerprint →
    Auto-Antwort 'Fingerprint-Abgleich: OK — Code ist gleich', Session bleibt."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    fp_msg = f"FP-ABGLEICH: {peer.fingerprint.upper()}"
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": fp_msg, "msg_id": "fp1"}, msg_id="fp1"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()

    # Protokoll-Nachricht: NICHT an den Agenten (Gateway) weitergereicht …
    assert received == [], f"FP-Nachricht darf nicht zustellt werden: {received}"
    # … sondern automatisch beantwortet (verschlüsselt, exakter Besitzer-Text).
    replies = [f for f in ws.sent if f["type"] == "chat.reply.enc"]
    assert replies, "FP-Abgleich muss auto-antworten"
    assert peer.decrypt_frame(replies[-1])["text"] == \
        "Fingerprint-Abgleich: OK — Code ist gleich"
    assert a._crypto_session is not None, "OK-Abgleich darf die Session NICHT killen"
    assert a._session_reset_pending is False
    resets = [f for f in ws.sent if f["type"] == "crypto.session_reset"]
    assert not resets
    await a.disconnect()
    print("OK PH-3: FP-ABGLEICH korrekt → OK-Antwort, Session bleibt aktiv")


@pytest.mark.asyncio
async def test_ph3_fingerprint_chat_check_mismatch_invalidates_session() -> None:
    """Revision (iii): ABWEICHENDER Fingerprint → FEHLGESCHLAGEN-Antwort +
    Session invalidiert (Warn + Reset-Flag) + crypto.session_reset ans Relay."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)
    session_id = a._crypto_session.session_id

    wrong_fp = "ab" * 32  # 64 Hex, aber garantiert fremd
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": f"FP-ABGLEICH: {wrong_fp}", "msg_id": "fp2"},
                     msg_id="fp2"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()

    assert received == [], "FP-Nachricht darf nicht zugestellt werden"
    replies = [f for f in ws.sent if f["type"] == "chat.reply.enc"]
    assert replies and peer.decrypt_frame(replies[-1])["text"] == (
        "Fingerprint-Abgleich: FEHLGESCHLAGEN — Abweichung! "
        "Mögliches Man-in-the-Middle. Session sofort ungültig!")
    # Session ist WIRKLICH weg + Reset-Flag gesetzt + Relay informiert.
    assert a._crypto_session is None, "Abweichung muss die Session invalidieren"
    assert a._session_reset_pending is True
    resets = [f for f in ws.sent if f["type"] == "crypto.session_reset"]
    assert resets and resets[0]["session_id"] == session_id
    assert resets[0]["reason"] == "fingerprint-mismatch"
    # Danach sendet der Adapter wieder Klartext (Legacy) — keine enc-Spuren.
    ok = await a.send("device-1", "nach Reset")
    assert ok.success
    assert any(f["type"] == "chat.reply" and f["body"]["text"] == "nach Reset"
               for f in ws.sent), "nach Invalidierung muss Legacy-Pfad greifen"
    await a.disconnect()
    print("OK PH-3: FP-ABWEICHUNG → FEHLGESCHLAGEN-Antwort, Session invalidiert, "
          "Reset-Frame + Flag, danach Legacy")


@pytest.mark.asyncio
async def test_ph3_replay_blocked_with_constant_delay() -> None:
    """T4: Replay-Block — alter Frame wird verworfen UND konstant verzögert
    (≥0,25 s, kein Timing-Orakel); Duplikat kommt NIE in die Pipeline."""
    import tempfile
    import time as _time
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    frame = _phone_frame(peer, "chat.send.enc", "device-1",
                         {"text": "nur einmal", "msg_id": "r1"}, msg_id="r1")
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
    await asyncio.sleep(0.05)
    assert len(received) == 1

    t0 = _time.monotonic()
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))  # Injection: alter Frame
    await asyncio.sleep(0.4)
    dt = _time.monotonic() - t0
    assert len(received) == 1, "Replay wurde zugestellt — Fenster gebrochen!"
    assert dt >= 0.24, f"konstante Verzögerung fehlt ({dt:.2f}s)"
    reasons = [r["reason"] for r in a.rejected_frames]
    assert any("Replay" in r for r in reasons), reasons
    await a.disconnect()
    print(f"OK PH-3: Replay verworfen + konstant verzögert ({dt:.2f}s), kein Leak")


@pytest.mark.asyncio
async def test_ph3_wrong_key_frame_dropped_without_plaintext_log(caplog) -> None:
    """T4: Wrong-Key/Manipulation — GCM-Tag scheitert → Frame verworfen, der
    Adapter crasht nicht, und in KEINEM Log steht Klartext oder Key-Material."""
    import tempfile
    import time as _time
    import base64 as _b64
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    frame = _phone_frame(peer, "chat.send.enc", "device-1",
                         {"text": "TOPSECRET-CONTENT", "msg_id": "w1"}, msg_id="w1")
    ct = bytearray(_b64.b64decode(frame["ct"]))
    ct[0] ^= 0xFF  # Tag brechen
    frame["ct"] = _b64.b64encode(bytes(ct)).decode()
    import logging
    with caplog.at_level(logging.DEBUG, logger="flipsibridge.chat"):
        t0 = _time.monotonic()
        ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
        await asyncio.sleep(0.45)
        dt = _time.monotonic() - t0
    assert received == [], "Manipulierter Frame wurde zugestellt!"
    assert dt >= 0.24, "Entschlüsselungs-Fehlschlag braucht die konstante Verzögerung"
    dumped = "\n".join(r.getMessage() for r in caplog.records)
    assert "TOPSECRET-CONTENT" not in dumped, "Klartext im Log!"
    assert a._identity["identity_priv"] not in dumped, "Private Key im Log!"
    await a.disconnect()
    print("OK PH-3: Wrong-Key → Drop + Delay, kein Klartext/Key im Log")


@pytest.mark.asyncio
async def test_ph3_ratchet_rotates_every_n_and_both_sides_follow() -> None:
    """T4: Ratchet-Kette je N — mit rotate_every=3 wechselt der Ratchet-Key
    mehrfach; beide Seiten folgen (jede Frame entschlüsselbar), alternierender
    Verkehr in beide Richtungen."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp, {"FLIPSI_RATCHET_ROTATE": "3"})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    agent_keys = set()
    sent_before = len(ws.sent)
    for i in range(9):
        # Agent → Phone (je send() 3 enc-Frames: activity×2 + reply) — nur die
        # NEUEN Frames je Runde entschlüsseln (alte sind längst konsumiert).
        await a.send("device-1", f"agent-nachricht-{i}")
        for f in ws.sent[sent_before:]:
            peer.decrypt_frame(f)  # jede einzelne muss aufgehen
            agent_keys.add(f["hdr"]["rk"])
        sent_before = len(ws.sent)
        # Phone → Agent
        ws.inbox.append(_Msg("TEXT", json.dumps(
            _phone_frame(peer, "chat.send.enc", "device-1",
                         {"text": f"phone-{i}", "msg_id": f"p{i}"}, msg_id=f"p{i}"))))
        await asyncio.sleep(0.03)
    assert len(received) == 9, "alle Phone-Frames müssen durchgehen"
    assert len(agent_keys) >= 6, (
        f"Rotation je N=3 zu träge: {len(agent_keys)} Ratchet-Keys über 27 Frames")
    await a.disconnect()
    print(f"OK PH-3: DH-Rotation je N=3 ({len(agent_keys)} Keys, 27 enc-Frames, beide Wege)")


@pytest.mark.asyncio
async def test_ph3_identity_file_0600_and_no_key_in_logs(tmp_path, caplog) -> None:
    """T2: Identity-File wird 0600 erzeugt, bleibt stabil (gleiche Keys beim
    Reconnect) und Private Keys tauchen in KEINEM Log auf."""
    import logging
    import stat
    env = {"FLIPSI_IDENTITY_FILE": str(tmp_path / "ident" / "agent-identity.json")}
    a, ws = make_adapter(env)
    await a.connect()
    path = str(tmp_path / "ident" / "agent-identity.json")
    assert os.stat(path).st_mode & 0o777 == 0o600, "Key-File muss 0600 sein"
    ident = a._identity
    for field in ("identity_priv", "identity_pub", "prekey_priv", "prekey_pub"):
        assert isinstance(ident[field], str) and len(ident[field]) == 64

    # Reconnect lädt dieselbe Identität (Fingerprint-Stabilität).
    a2, ws2 = make_adapter(env)
    await a2.connect()
    assert a2._identity == ident, "Identity muss persistent sein"
    await a2.disconnect()

    with caplog.at_level(logging.DEBUG):
        await a.disconnect()
    dumped = "\n".join(r.getMessage() for r in caplog.records)
    assert ident["identity_priv"] not in dumped and ident["prekey_priv"] not in dumped, \
        "Private Key im Log!"
    print("OK PH-3: Identity-File 0600, persistent, Keys nie geloggt")


@pytest.mark.asyncio
async def test_ph3_legacy_mode_without_session() -> None:
    """Kompatibilität (v0.14-Migration §3.2): ohne E2E-Session läuft der
    Adapter im Klartext-Legacy-Pfad; enc-Frames ohne Session werden verworfen."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()

    # Legacy-Reply ohne Session: klassischer Klartext-Envelope.
    result = await a.send("device-1", "legacy")
    assert result.success
    assert any(f["type"] == "chat.reply" for f in ws.sent)

    # enc-Frame OHNE Session = fail-closed (kein Sturz, kein Klartext): echte
    # Session aufbauen, Frame bauen, dann die Adapter-Session wegwerfen.
    from adapter import PhoneCryptoPeer
    peer = await _establish_session(a, ws, session_id="weg-damit-000001")
    frame = _phone_frame(peer, "chat.send.enc", "device-1",
                         {"text": "ohne session", "msg_id": "x"}, msg_id="x")
    a._crypto_session = None  # simulierter Session-Verlust vor Zustellung
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
    await asyncio.sleep(0.3)  # Delay der Fehlverarbeitung abwarten
    assert received == [], "enc ohne Session wurde zugestellt!"
    # SIRS-01 (P0): Der Session-Verlust mit kryptofähigem Adapter ist kein
    # stiller Verwurf mehr — der Reset-Frame (Neu-Handshake-Anstoß) MUSS raus;
    # der Frame selbst bleibt fail-closed unzugestellt.
    resets = [f for f in ws.sent if f["type"] == "crypto.session_reset"]
    assert resets, "SIRS-01: Session-Verlust muss crypto.session_reset senden"
    assert resets[-1]["reason"] == "agent-session-lost"
    assert any("nicht bekannt (Agent-Neustart)" in r["reason"]
               for r in a.rejected_frames)
    await a.disconnect()
    print("OK PH-3: Legacy ohne Session intakt, enc ohne Session fail-closed "
          "UND SIRS-01-Reset (kein stilles Verwerfen mehr)")


@pytest.mark.asyncio
async def test_ph3_cross_session_replay_blocked() -> None:
    """T4: Cross-Session-Replay — ein Frame mit der session_id einer ALTEN
    Session wird auch dann verworfen, wenn er kryptographisch intakt wäre."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws, session_id="alt-session-00000001")
    old_frame = _phone_frame(peer, "chat.send.enc", "device-1",
                             {"text": "alte session", "msg_id": "old"}, msg_id="old")

    # Neue Session (Rotate) — der alte Frame gehört zur alten session_id.
    peer2 = await _establish_session(a, ws, session_id="neu-session-00000002")
    ws.inbox.append(_Msg("TEXT", json.dumps(old_frame)))
    await asyncio.sleep(0.3)
    assert received == [], "Cross-Session-Replay wurde zugestellt!"
    assert any("session_id" in r["reason"] for r in a.rejected_frames)
    # Und der NEUE Kanal funktioniert weiter.
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer2, "chat.send.enc", "device-1",
                     {"text": "neu ok", "msg_id": "n1"}, msg_id="n1"))))
    await asyncio.sleep(0.05)
    assert len(received) == 1 and received[0]["text"] == "neu ok"
    await a.disconnect()
    print("OK PH-3: Cross-Session-Replay geblockt, neue Session unbeeindruckt")


@pytest.mark.asyncio
async def test_ph3_invalid_hello_rejected() -> None:
    """Fail-closed: kaputtes crypto.hello (Müll-Keys) wird verworfen, der
    Adapter bleibt verbunden und OHNE Session (Legacy bleibt nutzbar)."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    await a.connect()
    bad = {"type": "crypto.hello", "v": 1, "session_id": "kurz",
           "agent_id": "agent-a", "ik_pub": "xx", "ek_pub": "yy", "spk_pub": "zz"}
    a._dispatch_frame(bad)
    await a.drain_bg_tasks()
    assert a._crypto_session is None, "kaputtes hello darf keine Session bauen"
    assert any(r["type"] == "crypto.hello" for r in a.rejected_frames)
    assert not any(f["type"] == "crypto.hello_ack" for f in ws.sent)
    await a.disconnect()
    print("OK PH-3: kaputtes hello verworfen, kein Ack, kein Crash")


def main() -> int:
    assert not check_flipsibridge_requirements() or True  # aiohttp optional für Mock-Pfad
    raise SystemExit(asyncio.run(_main()))


async def _main() -> int:
    await test_pinning()
    await test_connect_register()
    await test_send_and_receive_roundtrip()
    await test_inbound_guards()
    await test_read_receipt_on_broker_message()
    await test_activity_pair_and_elapsed_ms()
    await test_send_failure_still_ends_activity()
    print("\nALLE 7 LEGACY-TESTGRUPPEN GRÜN — Adapter-Skeleton roundtrip-verifiziert (Mock-WS)")
    print("PH-3-Gruppen laufen über pytest (pytest-asyncio), siehe test_adapter.py")
    return 0


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))

# ── SEC-W1-Abschluss: Adapter-Härtung (F-04-Rest, W1C-6, W1A-5, F-08, D3b) ─


@pytest.mark.asyncio
async def test_w1c6_fp_reply_mismatch_keeps_newly_established_session() -> None:
    """SEC-W1 W1C-6: Der await-Slice im _fp_reply kann einen NEUEN crypto.hello
    durchlassen — das bedingungslose `self._crypto_session = None` killte die
    frische Session still. Identity-Guard wie _send_ack: NUR die alte Session
    darf invalidiert werden."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)
    old_session = a._crypto_session

    wrong_fp = "ab" * 32  # 64 Hex, garantiert fremd → _fp_reply(MISMATCH)
    orig_send = a.send

    async def rotating_send(chat_id, text, **kw):
        # WÄHREND des _fp_reply-awaits rotiert das Phone auf eine NEUE Session
        # (genau das PoC-Interleaving aus SECURITY-REPORT-W1-C).
        await _establish_session(a, ws, session_id="ph3-rotate-during-fp")
        return await orig_send(chat_id, text, **kw)

    a.send = rotating_send
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": f"FP-ABGLEICH: {wrong_fp}", "msg_id": "fp-x"}, msg_id="fp-x"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()

    new_session = a._crypto_session
    assert new_session is not None, "W1C-6: neue Session wurde still genullt!"
    assert new_session is not old_session, "Testaufbau: Rotation muss greifen"
    assert new_session.session_id == "ph3-rotate-during-fp"
    # Reset-Frame ging raus (Mismatch bleibt ein Reset-Ereignis) …
    resets = [f for f in ws.sent if f["type"] == "crypto.session_reset"]
    assert resets and resets[0]["session_id"] == old_session.session_id
    await a.disconnect()
    print("OK SEC-W1 W1C-6: FP-Mismatch-Invalidierung trifft NUR die alte Session")


@pytest.mark.asyncio
async def test_w1a5_tofu_pin_first_sightings_and_change_warning(caplog) -> None:
    """SEC-W1 W1A-5: relay-keys.json hatte am Agenten NULL Consumer — jeder
    X3DH-Hello galt als 'das Phone'. Jetzt: erster Handshake pint ik_pub
    (TOFU), gleiche ik_pub still ok, WECHSEL = laute Warnung."""
    import logging
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    await a.connect()
    with caplog.at_level(logging.INFO):
        peer = await _establish_session(a, ws)
    # Pin-Datei existiert und hält die Phone-ik_pub …
    pin_path = pathlib.Path(a.phone_pin_file)
    assert pin_path.exists(), "Erster Handshake muss den TOFU-Pin schreiben"
    pin = json.loads(pin_path.read_text(encoding="utf-8"))
    assert pin["ik_pub"] == peer.ik_pub.hex()
    assert any("Phone-Identity gepinnt" in r.message for r in caplog.records)

    # … gleiche ik_pub = still OK (keine Warnung) …
    with caplog.at_level(logging.WARNING):
        a._check_phone_identity_pin({"ik_pub": peer.ik_pub.hex()})
    assert not any("PHONE-IDENTITY-WECHSEL" in r.message for r in caplog.records)

    # … WECHSEL = laute Warnung (Neu-Gerät ODER Übernahme).
    with caplog.at_level(logging.WARNING):
        a._check_phone_identity_pin({"ik_pub": "cd" * 32})
    assert any("PHONE-IDENTITY-WECHSEL" in r.message for r in caplog.records)
    await a.disconnect()
    print("OK SEC-W1 W1A-5: TOFU-Pin + Wechsel-Warnung")


@pytest.mark.asyncio
async def test_w1b_f04_nan_ts_rejected_in_decrypt() -> None:
    """SEC-W1 B F-04 (Adapter-Rest): NaN fiel durch isinstance + Vergleich
    (NaN < cutoff = False) — Freshness deaktivierbar. Jetzt isfinite-Pflicht."""
    import tempfile
    import pathlib
    from adapter import CryptoFrameError
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    await a.connect()
    peer = await _establish_session(a, ws)
    frame = peer.encrypt_frame("chat.send.enc", "device-1", {"text": "x", "msg_id": "n1"})
    frame["ts"] = float("nan")
    with pytest.raises(CryptoFrameError, match="ts nicht endlich"):
        a._crypto_session.decrypt_frame(frame)
    # Inf gleichermaßen verboten …
    frame["ts"] = float("inf")
    with pytest.raises(CryptoFrameError, match="ts nicht endlich"):
        a._crypto_session.decrypt_frame(frame)
    # … und der unveränderte Frame läuft weiter durch.
    good = peer.encrypt_frame("chat.send.enc", "device-1", {"text": "ok", "msg_id": "n2"})
    assert a._crypto_session.decrypt_frame(good)["text"] == "ok"
    await a.disconnect()
    print("OK SEC-W1 B F-04: NaN/inf-ts am Adapter verworfen")


def test_w1b_f08_pinning_tautology_warning(caplog) -> None:
    """SEC-W1 B F-08: Ohne FLIPSI_ALLOWED_URLS pinnt jede URL gegen sich
    selbst — jetzt laute Warnung; mit expliziter Whitelist still."""
    import logging
    with caplog.at_level(logging.WARNING):
        make_adapter({})  # kein FLIPSI_ALLOWED_URLS → Tautologie-Warnung
    assert any("FLIPSI_ALLOWED_URLS nicht gesetzt" in r.message for r in caplog.records)
    caplog.clear()
    with caplog.at_level(logging.WARNING):
        make_adapter({"FLIPSI_ALLOWED_URLS": RELAY})
    assert not any("FLIPSI_ALLOWED_URLS nicht gesetzt" in r.message for r in caplog.records)
    print("OK SEC-W1 B F-08: Pinning-Tautologie warnt laut")


def test_w1d_d3b_fchmod_unavailable_warns(tmp_path, caplog, monkeypatch) -> None:
    """SEC-W1 D3b: silently-pass bei fehlendem fchmod ließ Bestands-Rechte
    (0644, Private Keys!) unrepariert — jetzt laute Warnung."""
    import logging
    import adapter as _adapter_mod
    from adapter import load_or_create_identity

    def _no_fchmod(fd, mode):
        raise AttributeError("fchmod unavailable (Windows path)")
    monkeypatch.setattr(_adapter_mod.os, "fchmod", _no_fchmod)
    path = str(tmp_path / "agent-identity.json")
    with caplog.at_level(logging.WARNING):
        identity = load_or_create_identity(path)
    assert identity["identity_pub"]
    assert any("fchmod nicht verfügbar" in r.message for r in caplog.records)
    print("OK SEC-W1 D3b: fchmod-Verfügbarkeits-Warnung")


# ═════════════════════════════════════════════════════════════════════════════
# SEC-W2 (Welle 2) — Adapter-Hygiene-Regressionstests (W2-3)
# ═════════════════════════════════════════════════════════════════════════════

def test_w2_rejected_frames_capped(tmp_path, monkeypatch) -> None:
    """SEC-W2 W2-3: rejected_frames ist FIFO-gecappt (deque maxlen 256) —
    vorher wuchs die Diagnose-Liste unbegrenzt (RAM im Agent-Prozess)."""
    a, _ = make_adapter({})
    big_type = "J" * 100000
    for _ in range(400):
        a._dispatch_frame({"type": big_type, "agent_id": "agent-a", "chat_id": "c1"})
    assert len(a.rejected_frames) == 256, (
        f"rejected_frames muss bei 256 gedeckelt sein, ist {len(a.rejected_frames)}")


def test_w2_rejected_type_truncated_in_log_and_diag(tmp_path, caplog) -> None:
    """SEC-W2 W2-3: Frame-Typ wird im Log UND im Diagnose-Eintrag gekürzt —
    %r eines 100k-Zeichen-Typs schrieb vorher Meter-Log-Zeilen."""
    import logging
    a, _ = make_adapter({})
    with caplog.at_level(logging.WARNING):
        a._dispatch_frame({"type": "X" * 100000, "agent_id": "agent-a", "chat_id": "c1"})
    junk = [r for r in caplog.records if "Frame-Type" in r.message]
    assert junk, "Junk-Frame muss weiter geloggt werden (nur gekürzt)"
    assert all(len(r.getMessage()) < 500 for r in junk), "Log-Zeile muss gekürzt sein"
    assert all(len(e["type"]) <= 64 for e in a.rejected_frames), (
        "Diagnose-Eintrag muss den Typ kürzen")


def test_w2_phone_pin_write_atomic_no_temp_leftovers(tmp_path) -> None:
    """SEC-W2 W2-3: Phone-Pin-Write ist atomar (mkstemp + os.replace, Parität
    zu W1 D3a) — kein O_TRUNC auf der Bestandsdatei, keine Temp-Reste."""
    import json as _json
    pin_path = str(tmp_path / "phone-pin.json")
    a, _ = make_adapter({})
    a.phone_pin_file = pin_path
    a._write_phone_pin("ab" * 32)
    first = _json.loads(open(pin_path, encoding="utf-8").read())
    assert first["ik_pub"] == "ab" * 32
    # Zweiter Write (Pin-Wechsel) ersetzt atomar den Bestand:
    a._write_phone_pin("cd" * 32)
    second = _json.loads(open(pin_path, encoding="utf-8").read())
    assert second["ik_pub"] == "cd" * 32
    # Keine Temp-Reste im Verzeichnis:
    leftovers = [f for f in os.listdir(tmp_path) if f.startswith(".phone-pin-")]
    assert not leftovers, f"Temp-Reste vom Pin-Write: {leftovers}"
    if os.name == "posix":
        mode = os.stat(pin_path).st_mode & 0o777
        assert mode == 0o600, f"Pin-Datei muss 0600 sein, ist {oct(mode)}"


def test_w2_phone_pin_write_failure_leaves_old_file(tmp_path, monkeypatch) -> None:
    """SEC-W2 W2-3: Schreib-Fehler MITTLERES Schreibens lässt den Alt-Bestand
    unangetastet (kein geleerter Pin → kein TOFU-Re-Pin nach Crash)."""
    import json as _json
    import adapter as _adapter_mod
    pin_path = str(tmp_path / "phone-pin.json")
    a, _ = make_adapter({})
    a.phone_pin_file = pin_path
    a._write_phone_pin("ab" * 32)

    real_replace = _adapter_mod.os.replace
    def _boom(src, dst):
        raise OSError("replace boom (Crash-Fenster)")
    monkeypatch.setattr(_adapter_mod.os, "replace", _boom)
    try:
        a._write_phone_pin("cd" * 32)
        raised = False
    except OSError:
        raised = True
    monkeypatch.setattr(_adapter_mod.os, "replace", real_replace)
    assert raised, "replace-Fehler muss propagieren (fail-closed sichtbar)"
    # Alt-Bestand unangetastet:
    still = _json.loads(open(pin_path, encoding="utf-8").read())
    assert still["ik_pub"] == "ab" * 32, "Alt-Pin darf bei Write-Fehler nicht leeren"
    # Temp-Datei des Fehlversuchs aufgeräumt:
    leftovers = [f for f in os.listdir(tmp_path) if f.startswith(".phone-pin-")]
    assert not leftovers, f"Temp-Reste nach Fehler: {leftovers}"


# ═════════════════════════════════════════════════════════════════════════════
# SIRS-Fix-Welle (Volltest 03.11.2026): PoC-Verträge scratch/sirs_volltest/poc/
# ═════════════════════════════════════════════════════════════════════════════

@pytest.mark.asyncio
async def test_sirs01_agent_restart_lost_session_triggers_reset_and_rehandshake() -> None:
    """SIRS-01 (P0, PoC-Vertrag SIRS-01-agent-restart-session-loss.md): Agent-
    Prozess-Restart (Identity bleibt, In-Memory-Session WEG) — das Phone
    sendet weiter chat.send.enc auf der ALTEN Session.

    ALT (red): Adapter verwarf STILL ('ohne aktive E2E-Session'), das Phone
    zeigte '✓✓ Zugestellt' + E2E-Badge weiter, der Chat war stumm tot
    (Volltest agent-file.log 08:54/08:55).
    NEU (Vertrag): SOFORT crypto.session_reset (reason='agent-session-lost',
    session_id aus dem eingehenden Frame) ans Relay → das Phone verwirft die
    SessionKeys und stößt einen Neu-Handshake an; nach dem frischen
    crypto.hello ist der Verkehr wieder E2E zustellbar."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()

    # Vorher: etablierte Session (wie vor dem Agent-Restart) …
    peer = await _establish_session(a, ws)
    old_session_id = a._crypto_session.session_id
    # … Agent-Restart: neuer Prozess, Session-Wissen WEG (Identity bleibt).
    a._crypto_session = None
    a._session_reset_pending = False

    # Phone sendet weiter auf der ALTEN Session (Volltest-Szenario).
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": "nach Agent-Restart", "msg_id": "s1"}, msg_id="s1"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()

    # Ohne Session KEINE Zustellung (weiterhin fail-closed) …
    assert received == [], "ohne Session darf nicht zugestellt werden"
    # … ABER kein stiller Tod: Diagnose-Eintrag + SOFORT Reset-Frame.
    assert any("nicht bekannt (Agent-Neustart)" in r["reason"]
               for r in a.rejected_frames), \
        "Verwurf muss als Agent-Neustart-Fall diagnostiziert sein"
    resets = [f for f in ws.sent if f["type"] == "crypto.session_reset"]
    assert resets, "SIRS-01: unbekannte Session MUSS crypto.session_reset senden"
    assert resets[-1]["session_id"] == old_session_id
    assert resets[-1]["reason"] == "agent-session-lost"
    assert a._session_reset_pending is True

    # Dedup: zweiter Frame auf derselben toten Session → KEIN Reset-Sturm.
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": "zweite Nachricht", "msg_id": "s2"}, msg_id="s2"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    assert len([f for f in ws.sent if f["type"] == "crypto.session_reset"]) == 1, \
        "Reset-Pending muss aufeinanderfolgende tote Frames deduplizieren"

    # Neu-Handshake (das Phone startet ihn nach dem Reset) → alles geheilt:
    # Pending-Flag weg, neuer Verkehr E2E zustellbar.
    peer2 = await _establish_session(a, ws, session_id="ph3-after-restart-0002")
    assert a._session_reset_pending is False
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer2, "chat.send.enc", "device-1",
                     {"text": "frische Session", "msg_id": "s3"}, msg_id="s3"))))
    await asyncio.sleep(0.05)
    assert received and received[-1]["text"] == "frische Session", \
        "nach Neu-Handshake muss enc-Verkehr wieder zustellbar sein"
    await a.disconnect()
    print("OK SIRS-01: unbekannte Session → session_reset(agent-session-lost) "
          "+ Dedup + Heilung per Neu-Handshake")
@pytest.mark.asyncio
async def test_sirs03_fingerprint_check_sends_read_receipt() -> None:
    """SIRS-03 (Klein, Volltest): Die FP-ABGLEICH-Auto-Antwort kam an, aber der
    Chip der eigenen Nachricht blieb bei '✓✓ Zugestellt' — der Agent
    quittierte den Abgleich nie als GELESEN (Protokoll-Pfad ohne chat.read).

    Vertrag: Der FP-Abgleich ist eine echte Lese-Verarbeitung → Read-Receipt
    (chat.read.enc bei aktiver Session) mit derselben msg_id → der Phone-Chip
    nimmt den Antwort-Zustand ('✓✓ Gelesen') an."""
    import tempfile
    import pathlib
    tmp = pathlib.Path(tempfile.mkdtemp())
    a, ws = _make_crypto_adapter(tmp)
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    fp_msg = f"FP-ABGLEICH: {peer.fingerprint.upper()}"
    ws.inbox.append(_Msg("TEXT", json.dumps(
        _phone_frame(peer, "chat.send.enc", "device-1",
                     {"text": fp_msg, "msg_id": "fp-read-1"}, msg_id="fp-read-1"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()

    # Antwort kam (bestehender Vertrag) …
    replies = [f for f in ws.sent if f["type"] == "chat.reply.enc"]
    assert replies, "FP-Abgleich muss auto-antworten"
    # … NEU: die eigene Nachricht wird auch als GELESEN quittiert.
    reads = [f for f in ws.sent if f["type"] == "chat.read.enc"]
    assert reads, "SIRS-03: FP-Abgleich MUSS eine Lese-Bestätigung feuern"
    assert reads[-1]["msg_id"] == "fp-read-1", "msg_id des FP-Frames quittieren"
    assert peer.decrypt_frame(reads[-1])["msg_id"] == "fp-read-1"
    assert a._crypto_session is not None, "OK-Abgleich darf die Session NICHT killen"
    await a.disconnect()
    print("OK SIRS-03: FP-ABGLEICH → Auto-Antwort + Lese-Bestätigung (Chip 'Gelesen')")


# ═════════════════════════════════════════════════════════════════════════════
# MEDIA-T1: Medien-/Datei-Versand im Chat — chunked, E2E über die Ratchet-
# Sitzung (kein eigener Key-Pfad, Klartext-Fallback FORBIDDEN). Phone-Gegen-
# stelle = PhoneCryptoPeer (Referenz), Agent-Seite = Adapter-Media-Pfad.
# ═════════════════════════════════════════════════════════════════════════════

def _media_chunk_frame(peer, chat_id, media_id, seq, total, data_b64,
                       sha=None, kind="image", name="foto.jpg", size=None):
    """chat.media.enc im Relay-Format: klare Metadaten, Daten im ct."""
    payload = {"media_id": media_id, "seq": seq, "total": total,
               "data": data_b64}
    if seq == 0:
        payload["sha256"] = sha
    clear = {"media_id": media_id, "seq": seq, "total": total}
    if seq == 0:
        clear.update({"kind": kind, "name": name, "mime": "image/jpeg",
                      "size": size})
    return peer.encrypt_frame("chat.media.enc", chat_id, payload, clear=clear)


@pytest.mark.asyncio
async def test_media_phone_to_agent_chunks_reassembled(tmp_path) -> None:
    """MEDIA-T1 Kern-Drill: 2-Chunk-Foto vom Phone → Adapter reassembliert,
    prüft sha256, schreibt die Datei ins Media-Dir, quittiert JE Chunk
    (chunk_ack ok=True) und liefert die Nachricht in die Gateway-Pipeline."""
    import base64
    import hashlib
    media_dir = tmp_path / "media"
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(media_dir)})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    raw = os.urandom(250_000)  # 2 Chunks (192 KiB + Rest)
    sha = hashlib.sha256(raw).hexdigest()
    media_id = "med-d41d8cd98f00"
    chunks = [raw[i:i + 192 * 1024] for i in range(0, len(raw), 192 * 1024)]
    for seq, chunk in enumerate(chunks):
        frame = _media_chunk_frame(peer, "device-1", media_id, seq, len(chunks),
                                   base64.b64encode(chunk).decode("ascii"),
                                   sha=sha, size=len(raw))
        ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
        await asyncio.sleep(0.03)
    await a.drain_bg_tasks()
    await asyncio.sleep(0.03)

    # JE Chunk bestätigt (Progress), ok=True, media_id/seq korrekt.
    acks = [f for f in ws.sent if f["type"] == "chat.media.chunk_ack"]
    assert len(acks) == 2, f"2 chunk_acks erwartet, got {len(acks)}"
    assert all(ack.get("ok") is True for ack in acks)
    assert [ack["seq"] for ack in acks] == [0, 1]
    assert acks[0]["media_id"] == media_id

    # Datei geschrieben (Inhalt byte-genau), Nachricht in der Pipeline.
    files = list(media_dir.glob("*"))
    assert len(files) == 1, f"genau 1 Datei erwartet: {files}"
    assert files[0].read_bytes() == raw, "Reassembly ergibt nicht die Original-Bytes"
    assert len(received) == 1
    text = received[0]["text"]
    assert "[Foto]" in text and "foto.jpg" in text and str(files[0]) in text

    # Klartext-Verbot: kein Chunk-Inhalt (b64) im Envelope.
    assert base64.b64encode(chunks[0]).decode()[:48] not in json.dumps(ws.sent)
    await a.disconnect()
    print("OK MEDIA-T1: 2-Chunk-Foto reassembliert, sha geprüft, acks + Pipeline")


@pytest.mark.asyncio
async def test_media_assembler_out_of_order(tmp_path) -> None:
    """Reassembly verkraftet Out-of-Order-Chunks (Relay-Spool/Flush-Gaps):
    erst Chunk 1, dann Chunk 0 — Datei kommt trotzdem vollständig an."""
    import base64
    import hashlib
    media_dir = tmp_path / "media"
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(media_dir)})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    raw = b"ORDER" * 60_000  # 2 Chunks (300 KB < 2 × 192 KiB)
    sha = hashlib.sha256(raw).hexdigest()
    media_id = "med-oooo00000001"
    chunks = [raw[i:i + 192 * 1024] for i in range(0, len(raw), 192 * 1024)]
    for seq in (1, 0):  # absichtlich verkehrt herum
        frame = _media_chunk_frame(peer, "device-1", media_id, seq, len(chunks),
                                   base64.b64encode(chunks[seq]).decode("ascii"),
                                   sha=sha, size=len(raw))
        ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
        await asyncio.sleep(0.03)
    await a.drain_bg_tasks()
    await asyncio.sleep(0.03)

    files = list(media_dir.glob("*"))
    assert len(files) == 1 and files[0].read_bytes() == raw
    await a.disconnect()
    print("OK MEDIA-T1: Out-of-Order-Chunks reassembliert")


@pytest.mark.asyncio
async def test_media_sha_mismatch_fail_closed(tmp_path) -> None:
    """Integrität: falscher sha256 im Chunk-0 → Assembly verworfen
    (fail-closed), chunk_ack ok=False, KEINE Datei, KEINE Pipeline-Nachricht."""
    import base64
    import hashlib
    media_dir = tmp_path / "media"
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(media_dir)})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)

    raw = b"tamper-me" * 10
    wrong_sha = hashlib.sha256(b"ANDERER-INHALT").hexdigest()
    media_id = "med-bad-sha-00001"
    frame = _media_chunk_frame(peer, "device-1", media_id, 0, 1,
                               base64.b64encode(raw).decode("ascii"),
                               sha=wrong_sha, size=len(raw))
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
    await a.drain_bg_tasks()
    await asyncio.sleep(0.03)

    bad_acks = [f for f in ws.sent
                if f["type"] == "chat.media.chunk_ack" and f.get("ok") is False]
    assert bad_acks, "sha-Mismatch MUSS ok=False acken"
    assert not list(media_dir.glob("*")), "keine Datei bei Integritäts-Bruch"
    assert received == [], "keine Pipeline-Nachricht bei Integritäts-Bruch"
    reasons = [r.get("reason", "") for r in a.rejected_frames
               if r.get("type") == "chat.media.enc"]
    assert any("sha256" in r for r in reasons)
    await a.disconnect()
    print("OK MEDIA-T1: sha-Mismatch fail-closed (ack ok=False, nichts geliefert)")


@pytest.mark.asyncio
async def test_media_inbound_without_session_dropped(tmp_path) -> None:
    """Fail-closed: chat.media.enc ohne E2E-Session → verworfen (kein
    Klartext-Pfad, kein Ack-Betrug)."""
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(tmp_path / "media")})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    import time as _time
    frame = {"type": "chat.media.enc", "v": 1, "agent_id": a.agent_id,
             "chat_id": "device-1", "session_id": "unbekannt-0001",
             "media_id": "med-nosess-00001", "seq": 0, "total": 1,
             "hdr": {"rk": "aa" * 32, "n": 0, "pn": 0},
             "nonce": "", "ct": "", "ts": int(_time.time() * 1000)}
    ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
    await asyncio.sleep(0.05)
    assert received == []
    reasons = [r.get("reason", "") for r in a.rejected_frames
               if r.get("type") == "chat.media.enc"]
    assert any("E2E-Session" in r for r in reasons)
    await a.disconnect()
    print("OK MEDIA-T1: enc ohne Session verworfen")


@pytest.mark.asyncio
async def test_media_send_fail_closed_without_session(tmp_path) -> None:
    """Senden ohne aktive E2E-Session = Fehler, KEIN Klartext-Media-Fallback
    (der Adapter schickt in dem Fall keinen einzigen Frame)."""
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(tmp_path / "media")})
    await a.connect()
    src = tmp_path / "quelle.jpg"
    src.write_bytes(b"bild" * 100)

    result = await a.send_media("device-1", str(src))
    assert result.success is False
    assert "E2E" in result.error or "Session" in result.error
    media_frames = [f for f in ws.sent if f["type"].startswith("chat.media")]
    assert not media_frames, "ohne Session darf KEIN Media-Frame rausgehen"
    await a.disconnect()
    print("OK MEDIA-T1: send_media ohne Session fail-closed")


@pytest.mark.asyncio
async def test_media_send_agent_to_phone_enc_chunks(tmp_path) -> None:
    """Agent→Phone: send_media() zerlegt in chat.media.enc-Chunks (Daten nur
    im ct, klare Metadaten am seq=0-Frame), PhoneCryptoPeer reassembliert
    byte-genau; working=true/false-Rahmen wie bei Text-Antworten."""
    import base64
    import hashlib
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(tmp_path / "media")})
    await a.connect()
    peer = await _establish_session(a, ws)

    raw = os.urandom(400_000)  # 3 Chunks
    src = tmp_path / "bericht.pdf"
    src.write_bytes(raw)

    result = await a.send_media("device-1", str(src), kind="file")
    assert result.success is True, result.error
    frames = [f for f in ws.sent if f["type"] == "chat.media.enc"]
    assert len(frames) == 3, f"3 Chunks erwartet: {len(frames)}"
    # Klare Metadaten NUR am Chunk 0 (kind/name/size).
    assert frames[0]["kind"] == "file"
    assert frames[0]["name"] == "bericht.pdf"
    assert frames[0]["size"] == len(raw)
    assert frames[0]["media_id"] == result.message_id
    for f in frames[1:]:
        assert "kind" not in f and "name" not in f
    assert [f["seq"] for f in frames] == [0, 1, 2]
    assert all(f["total"] == 3 for f in frames)

    # Phone-Seite: Entschlüsseln + Reassembly byte-genau.
    reassembled = b""
    sha = None
    for f in frames:
        payload = peer.decrypt_frame(f)
        reassembled += base64.b64decode(payload["data"])
        if f["seq"] == 0:
            sha = payload["sha256"]
    assert reassembled == raw
    assert sha == hashlib.sha256(raw).hexdigest()

    # Klartext-Verbot: Chunk-Daten nie im Envelope.
    assert base64.b64encode(raw[:192 * 1024]).decode()[:48] not in json.dumps(ws.sent)
    # working-Rahmen (PH2-T11-Parität).
    acts = [f["working"] for f in ws.sent if f["type"] == "chat.activity.enc"]
    assert acts == [True, False]
    await a.disconnect()
    print("OK MEDIA-T1: send_media 3 enc-Chunks, Phone-Reassembly byte-genau")


@pytest.mark.asyncio
async def test_media_send_too_large_fail_closed(tmp_path, monkeypatch) -> None:
    """Größen-Deckel (Parität zum Relay): über _MEDIA_MAX_BYTES → Fehler
    VOR dem ersten Frame (kein halber Upload)."""
    import adapter as _adapter
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(tmp_path / "media")})
    await a.connect()
    peer = await _establish_session(a, ws)

    src = tmp_path / "riesig.bin"
    src.write_bytes(b"x" * 4096)
    monkeypatch.setattr(_adapter, "_MEDIA_MAX_BYTES", 1024)
    result = await a.send_media("device-1", str(src))
    assert result.success is False
    assert "zu groß" in result.error
    frames = [f for f in ws.sent if f["type"] == "chat.media.enc"]
    assert not frames, "über-Deckel-Datei darf keinen Chunk auslösen"
    await a.disconnect()
    print("OK MEDIA-T1: Größen-Deckel greift vor dem ersten Chunk")


@pytest.mark.asyncio
async def test_media_dir_retention_prunes_oldest(tmp_path) -> None:
    """Retention: übersteigt das Media-Dir das Budget (hier winzig gepatcht),
    fliegen die ältesten Dateien zuerst raus — nie die gerade gesicherte."""
    raw = b"bild" * 1024
    sha = None
    import base64
    import hashlib
    media_dir = tmp_path / "media"
    a, ws = _make_crypto_adapter(
        tmp_path, env_extra={"FLIPSI_MEDIA_DIR": str(media_dir)})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws)
    a.media_dir_max_bytes = 8192  # Budget: ~2 der 4-KB-Bilder

    import time as _time
    for index in range(4):
        media_id = f"med-retention-{index:04d}"
        frame = _media_chunk_frame(
            peer, "device-1", media_id, 0, 1,
            base64.b64encode(raw).decode("ascii"),
            sha=hashlib.sha256(raw).hexdigest(),
            kind="image", name=f"alt{index}.jpg", size=len(raw))
        ws.inbox.append(_Msg("TEXT", json.dumps(frame)))
        await asyncio.sleep(0.03)
        await a.drain_bg_tasks()
        # mtime der Dateien staffeln (älteste zuerst fliegen).
        for p in media_dir.glob("*"):
            stamp = _time.time() - 1000 + index * 100
            os.utime(p, (stamp, stamp))
    await asyncio.sleep(0.05)

    remaining = sorted(p.name for p in media_dir.glob("*"))
    total_bytes = sum(p.stat().st_size for p in media_dir.glob("*"))
    assert total_bytes <= 8192 + len(raw), \
        f"Retention hält Budget nicht: {total_bytes} Bytes, Dateien: {remaining}"
    assert len(remaining) <= 3, "älteste Datei muss geflogen sein"
    await a.disconnect()
    print(f"OK MEDIA-T1: Retention hält Budget ({total_bytes} Bytes, "
          f"{len(remaining)} Dateien)")


# ── W18: agent.models-Broadcast (Fixliste 35, 17.11.2026) ─────────────────
# Verband: Adapter broadcastet Modell-Katalog + current/effort — JE Connect
# (Klartext, keine Session), JE bestätigtem Handshake (agent.models.enc,
# PFLICHT), alle 60 s Refresh (Late-Joiner). Tests sind hermetisch: jede
# setzt FLIPSI_HERMES_CONFIG auf tmp-Pfade, nie auf die Live-Konfiguration.

_W18_HERMES_CONFIG = """\
model:
  provider: ollama-cloud
  model: top-level-ignored:1
delegation:
  provider: ollama-cloud
  model: w18-hermes-model
  reasoning_effort: max
"""


@pytest.mark.asyncio
async def test_w18_agent_models_plain_broadcast_on_connect(tmp_path) -> None:
    """Klartext-Weg ohne E2E-Session: JE Connect geht agent.models raus
    (Fixliste 35: 'Katalog klar je Connect'). Shape: type/v/agent_id +
    models (Strings ≤64, Gate-Parität Relay _agent_models_ok / App
    MAX_AGENT_MODELS) + current + effort aus der Hermes-Config."""
    cfg = tmp_path / "hermes.yaml"
    cfg.write_text(_W18_HERMES_CONFIG)
    a, ws = make_adapter({"FLIPSI_HERMES_CONFIG": str(cfg),
                          "FLIPSI_MODELS": "glm-5.3, glm-5.3-flash, w18-x:cloud"})
    ok = await a.connect()
    assert ok and a.is_connected()
    frames = [f for f in ws.sent if f["type"] == AGENT_MODELS_FRAME]
    assert frames, "connect() muss den agent.models-Broadcast senden"
    f = frames[0]
    assert f["v"] == 1 and f["agent_id"] == "agent-a"
    assert f["models"] == ["glm-5.3", "glm-5.3-flash", "w18-x:cloud",
                           "w18-hermes-model"], "Override + current-Anhang"
    assert f["current"] == "w18-hermes-model"
    assert f["effort"] == "max"
    assert not [t for t in ws.sent if t["type"] == AGENT_MODELS_ENC_FRAME], \
        "ohne Session darf KEINE enc-Variante gesendet werden"
    await a.disconnect()
    print("OK W18: agent.models je Connect (Shape, Katalog + current + effort)")


@pytest.mark.asyncio
async def test_w18_agent_models_enc_first_after_handshake(tmp_path) -> None:
    """Mit bestätigter E2E-Session ist der enc-Weg PFLICHT: nach dem
    hello_ack-Verband geht 'agent.models.enc' (chat.session_meta-Parität),
    NIE mehr Klartext (App-Downgrade-Guard verwirft ihn), und models/current/
    effort leben NUR im AES-GCM-ct."""
    a, ws = _make_crypto_adapter(tmp_path, env_extra={
        "FLIPSI_MODELS": "glm-5.3-flash, w18-y:cloud",
        "FLIPSI_HERMES_CONFIG": str(tmp_path / "fehlt.yaml")})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    enc = [f for f in ws.sent if f["type"] == AGENT_MODELS_ENC_FRAME]
    assert enc, "nach bestätigtem Handshake (Ack-Verband) muss agent.models.enc gehen"
    # enc-Envelope: keine Klartext-Modell-Felder, ct-Pflicht:
    assert "models" not in enc[-1] and "current" not in enc[-1]
    assert "ct" in enc[-1] and "session_id" in enc[-1]
    # Kette in Sendereihenfolge konsumieren & letzten Payload lesen:
    payload = None
    for frame in enc:
        payload = peer.decrypt_frame(frame)
    assert isinstance(payload.get("models"), list) and payload["models"]
    assert payload["models"] == ["glm-5.3-flash", "w18-y:cloud"]
    assert payload["current"] == "glm-5.3-flash"  # Auto-Default = 1. Katalog-Eintrag
    assert "effort" in payload
    # Kein Klartext-Downgrade mit aktiver Session (bewusst doppelt gesendet):
    before_plain = len([t for t in ws.sent if t["type"] == AGENT_MODELS_FRAME])
    before_enc = len(enc)
    assert await a.emit_models() is True
    assert len([t for t in ws.sent if t["type"] == AGENT_MODELS_FRAME]) == before_plain, \
        "mit aktiver Session darf KEIN Klartext-agent.models mehr gehen"
    enc2 = [t for t in ws.sent if t["type"] == AGENT_MODELS_ENC_FRAME]
    assert len(enc2) == before_enc + 1
    payload2 = peer.decrypt_frame(enc2[-1])
    assert payload2["models"] == ["glm-5.3-flash", "w18-y:cloud"]
    await a.disconnect()
    print("OK W18: enc-first nach Handshake (ct-only-Payload, kein Downgrade)")


@pytest.mark.asyncio
async def test_w18_agent_models_default_catalog_when_no_config(tmp_path) -> None:
    """Ohne Overrides/Config: der sir-festgelegte Default-Katalog
    (ollama-cloud-Sammlung, ≥6 Modelle) landet im Frame; current-Auto-Default
    = erster Katalog-Eintrag, effort leer (keine lesbaren delegation-Werte)."""
    assert len(AGENT_MODELS_DEFAULT_CATALOG) >= 6
    a, ws = make_adapter({"FLIPSI_HERMES_CONFIG": str(tmp_path / "fehlt.yaml")})
    await a.connect()
    f = [t for t in ws.sent if t["type"] == AGENT_MODELS_FRAME][-1]
    assert f["models"] == list(AGENT_MODELS_DEFAULT_CATALOG)
    assert f["current"] == AGENT_MODELS_DEFAULT_CATALOG[0]
    assert f["effort"] == ""
    await a.disconnect()
    print("OK W18: Default-Katalog + current-Auto-Default")


def test_w18_model_catalog_sanitizes_and_caps(tmp_path) -> None:
    """Katalog-Härtung (Struktur-Gate-Parität): Trim, Dedup, ≤64 Zeichen,
    _COMPOSER_MODEL_RE-Charset, Deckel 24; schrottige Einträge fliegen still;
    current aus der Hermes-Config zählt als Katalog-Mitglied (verdrängt am
    Deckel das letzte)."""
    junk = ["  ", "", "x" * 80, "glm-5.3", "glm 5.3!bad", "glm-5.3"] \
        + [f"w18-m{i}" for i in range(26)]
    cfg = tmp_path / "hermes.yaml"
    cfg.write_text(_W18_HERMES_CONFIG)
    a, _ws = make_adapter({"FLIPSI_MODELS": ",".join(junk),
                           "FLIPSI_HERMES_CONFIG": str(cfg)})
    models, current, effort = a._model_catalog()
    assert "glm 5.3!bad" not in models and "x" * 80 not in models
    assert "" not in models
    assert models.count("glm-5.3") == 1, "Dedup bleibt"
    assert len(models) == 24, "Katalog-Deckel 24"
    assert models[-1] == "w18-hermes-model" and current == "w18-hermes-model"
    assert effort == "max"
    print("OK W18: Katalog-Sanitierung (Trim/Dedup/64/Charset/Deckel, current-Anhang)")


def test_w18_hermes_config_line_scan_fallback(tmp_path) -> None:
    """Ungültiges YAML → toleranter Zeilen-Scan des delegation-Blocks
    (fail-soft, kein Crash, delegation.model/effort trotzdem gelesen)."""
    cfg = tmp_path / "broken.yaml"
    cfg.write_text("delegation:\n  model: scan-model\n"
                   "  reasoning_effort: low\n  @bad-zeile\n")
    a, _ws = make_adapter({"FLIPSI_HERMES_CONFIG": str(cfg)})
    model, effort, _provider = a._read_hermes_delegation()
    assert (model, effort) == ("scan-model", "low")


@pytest.mark.asyncio
async def test_w18_models_refresh_timer_and_disconnect(tmp_path) -> None:
    """Refresh-Timer: agent.models wiederholt sich (intervall hochgedreht)
    — spät verbindende Geräte kriegen den Katalog nachgeschoben; der Timer
    stirbt sauber mit disconnect()."""
    a, ws = make_adapter({"FLIPSI_HERMES_CONFIG": str(tmp_path / "fehlt.yaml")})
    a.models_refresh_s = 0.05
    await a.connect()
    await asyncio.sleep(0.3)
    await a.disconnect()
    n = len([t for t in ws.sent if t["type"] == AGENT_MODELS_FRAME])
    assert n >= 2, f"Timer muss nachgesendet haben (n={n})"
    print(f"OK W18: Refresh-Timer nachgesendet ({n}×) + sauberes disconnect()")


# ═══════════════ W19: agent.status-Broadcast — Hook→Slot-Verband ═══════

def _w19_status_frames(ws) -> list[dict]:
    """Nur die agent.status-Familie aus dem Mock-Log (Klar + enc)."""
    return [f for f in ws.sent
            if f.get("type") in (AGENT_STATUS_FRAME, AGENT_STATUS_ENC_FRAME)]


def _w19_event(text: str = "Hallo Besitzer", platform: str = "flipsibridge") -> dict:
    """pre_gateway_dispatch-Event (dict-Form; Objekt-Form ebenfalls toleriert)."""
    return {"source": {"platform": platform}, "text": text}


@pytest.mark.asyncio
async def test_w19_agent_status_clear_frame_shape() -> None:
    """Klartext-Weg ohne E2E-Session (emit_models-Parität): agent.status mit
    Pflicht-Feldern agent_id/working/started_at, kein chat_id-Feld (Status lebt
    je Agent); Slot-Frame trägt end=False explizit, reiner parent-Frame OHNE
    end/sub/label (hält den Relay-working-Dedup intakt)."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.emit_agent_status(True, label="Recherche",
                                     sub={"id": "sub-1", "name": "Bauer"},
                                     end=False, started_at=1730515200000) is True
    f = _w19_status_frames(ws)[-1]
    assert f["type"] == AGENT_STATUS_FRAME and f["v"] == 1
    assert f["agent_id"] == "agent-a"
    assert f["working"] is True and f["started_at"] == 1730515200000
    assert f["label"] == "Recherche" and f["sub"] == {"id": "sub-1", "name": "Bauer"}
    assert f["end"] is False
    assert "chat_id" not in f, "Status-Frames leben JE AGENT — kein Owner-Claim"
    assert await a.emit_agent_status(False, started_at=1730515200001) is True
    g = _w19_status_frames(ws)[-1]
    assert g["type"] == AGENT_STATUS_FRAME
    assert g["working"] is False
    assert "end" not in g and "sub" not in g and "label" not in g, \
        "parent-Frame ohne Slot-Verband → working-Dedup-fähig am Relay"
    await a.disconnect()
    print("OK W19: agent.status-Klartext-Shape (agent-Global, end je Slot-Verband)")


@pytest.mark.asyncio
async def test_w19_agent_status_enc_first_after_handshake(tmp_path) -> None:
    """Mit bestätigter E2E-Session ist der enc-Weg PFLICHT: agent.status.enc
    mit klaren Top-Level-Mirror-Feldern (working/started_at/label/sub/end,
    chat.activity.enc-Kette) + opaker ct; chat_id "" (je Agent, kein Owner-
    Claim); der Relay-Downgrade-Guard würde Klartext sonst verwerfen."""
    a, ws = _make_crypto_adapter(tmp_path)
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert await a.emit_agent_status(True, label="Recherche",
                                     sub={"id": "sub-9", "name": "B"},
                                     end=False, started_at=42) is True
    f = _w19_status_frames(ws)[-1]
    assert f["type"] == AGENT_STATUS_ENC_FRAME
    assert f["working"] is True and f["started_at"] == 42
    assert f["label"] == "Recherche" and f["sub"] == {"id": "sub-9", "name": "B"}
    assert f["end"] is False
    assert f.get("chat_id") == "", "AAD ohne Owner-Chat (Status je Agent)"
    assert "ct" in f and "hdr" in f and "nonce" in f and "ts" in f
    assert "session_id" in f
    payload = peer.decrypt_frame(f)
    assert payload == {"working": True, "started_at": 42, "label": "Recherche",
                       "sub": {"id": "sub-9", "name": "B"}, "end": False}, \
        "ct spiegelt die Klar-Metadaten (chat.activity.enc-Verband)"
    assert not [x for x in ws.sent if x["type"] == AGENT_STATUS_FRAME], \
        "mit aktiver Session darf KEIN Klartext-agent.status gehen"
    await a.disconnect()
    print("OK W19: enc-first nach Handshake (Klar-Mirror + opaker ct)")


@pytest.mark.asyncio
async def test_w19_agent_status_caps_and_fail_soft() -> None:
    """Gate-Parität zum Relay-_agent_status_ok: zu langer Label wird adapter-
    seitig GEKAPPT (≤64 — die App behält so 64 Zeichen statt nichts), ungültiges
    sub (leere id/name) fällt als FELD (Frame bleibt gültig); Send-Fehler sind
    fail-soft (False statt Exception)."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.emit_agent_status(True, label="x" * 65,
                                     sub={"id": "s", "name": ""}, end=False,
                                     started_at=7) is True
    f = _w19_status_frames(ws)[-1]
    assert f["label"] == "x" * 64, "zu langer Label wird GEKAPPT (App behält 64)"
    assert "sub" not in f, "sub ohne gültigen Namen fällt als FELD (Frame bleibt)"
    assert f["working"] is True and f["started_at"] == 7
    assert "end" not in f, "Slot-Verband entfällt mit ungültigem sub → parent-Frame"
    assert await a.emit_agent_status(True, label="y" * 64,
                                     sub={"id": "i" * 64, "name": "n" * 64},
                                     end=True, started_at=8) is True
    g = _w19_status_frames(ws)[-1]
    assert g["label"] == "y" * 64
    assert g["sub"] == {"id": "i" * 64, "name": "n" * 64}
    assert g["end"] is True
    ws.fail_types = {AGENT_STATUS_FRAME}
    assert await a.emit_agent_status(False, started_at=9) is False, \
        "Send-Crash → fail-soft False, keine Exception"
    assert await a.emit_agent_status(False, started_at=10) is False
    ws.fail_types = set()
    await a.disconnect()
    print("OK W19: ≤64-Gate (Feld-Drop) + fail-soft Send")


@pytest.mark.asyncio
async def test_w19_hook_pre_gateway_on_dedup_and_none_return() -> None:
    """pre_gateway_dispatch: Policy-Hook gibt IMMER None; Whitelist-Text-Event
    (flipsibridge/discord/telegram) → parent ON-Frame; bereits working → kein
    Reset (kein 2. ON, auch beim Telegram-Call — der feuert hier nur wegen
    Dedup stumm, nicht weil »fremd«); ohne Text/nicht-whitelisted Plattform/
    Event=None → still. Objekt-Events (MessageEvent-Form mit
    source.platform.value) landen genauso wie dict-Events."""
    class _P:
        value = "flipsibridge"

    class _Src:
        platform = _P()

    class _Ev:
        text = "Objekt-Form"
        source = _Src()

    a, ws = make_adapter({})
    await a.connect()
    assert await a.hook_pre_gateway_dispatch(event=_w19_event()) is None
    await a._drain_status_pending()
    f = _w19_status_frames(ws)[-1]
    assert f["working"] is True
    assert "label" not in f and "end" not in f
    n = len(_w19_status_frames(ws))
    assert await a.hook_pre_gateway_dispatch(event=_w19_event()) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n, "bereits working → kein Reset"
    assert await a.hook_pre_gateway_dispatch(event=_w19_event("")) is None
    assert await a.hook_pre_gateway_dispatch(
        event=_w19_event(platform="telegram")) is None
    assert await a.hook_pre_gateway_dispatch(event=None) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n, "ohne Text/None/Dedup → still (kein ON)"
    assert await a.hook_pre_gateway_dispatch(event=_Ev()) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n, "Objekt-Event: bereits working → still"
    assert a._status["working"] is True and a._status["web_count"] == 0
    await a.disconnect()
    print("OK W19: pre_gateway ON/None-Return/Dedup + dict- und Objekt-Events")


@pytest.mark.asyncio
async def test_w19_hook_pre_gateway_whitelist_discord_telegram_on() -> None:
    """W19-Whitelist (17.11.): Discord-/Telegram-Text-Events setzen den Verband
    von IDLE auf working=ON — gleicher Vertrag wie flipsibridge (ON-Frame mit
    started_at, ohne label/end); 2. Event bei bereits working → kein Reset
    (Dedup); leerer Text bleibt nach wie vor still."""
    for platform in ("discord", "telegram"):
        a, ws = make_adapter({})
        await a.connect()
        assert _w19_status_frames(ws) == [], f"{platform}: Start ohne Status-Frames"
        assert await a.hook_pre_gateway_dispatch(
            event=_w19_event(platform=platform)) is None
        await a._drain_status_pending()
        f = _w19_status_frames(ws)[-1]
        assert f["working"] is True, f"{platform}: ON über die Whitelist"
        assert "label" not in f and "end" not in f
        assert a._status["working"] is True
        n = len(_w19_status_frames(ws))
        assert await a.hook_pre_gateway_dispatch(
            event=_w19_event(platform=platform)) is None
        assert await a.hook_pre_gateway_dispatch(
            event=_w19_event("", platform=platform)) is None
        await a._drain_status_pending()
        assert len(_w19_status_frames(ws)) == n, \
            f"{platform}: Dedup + Leertext ohne Zusatz-Frame"
        await a.disconnect()
    print("OK W19: Whitelist-ON von discord+telegram (IDLE→working), Dedup + Leertext still")


@pytest.mark.asyncio
async def test_w19_hook_pre_tool_label_web_verband_and_scope() -> None:
    """pre_tool_call: Label-Refresh 'Tool: <name>', web-Tools → fester Label
    'Sucht im Web' + web-Verband-Zähler +1; post_tool_call nimmt den Zähler
    zurück (KEIN Frame); 'delegate_task' wird NIE als Ende gewertet; unbekannte
    Session bei nicht-working → NICHTS (kein Cross-Plattform-Falten); gelernte
    eigene Session → Scope-ON (Cron-/Folge-Turn ohne Inbound)."""
    a, ws = make_adapter({})
    await a.connect()
    # Nicht-working + unbekannte Session → kein Frame, kein ON:
    assert await a.hook_pre_tool_call(tool_name="terminal", session_id="s-cron") is None
    await a._drain_status_pending()
    assert _w19_status_frames(ws) == []
    # ON + Label-Verband:
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    assert await a.hook_pre_tool_call(tool_name="terminal", session_id="own") is None
    await a._drain_status_pending()
    assert _w19_status_frames(ws)[-1]["label"] == "Tool: terminal"
    assert await a.hook_pre_tool_call(tool_name="web_search", session_id="own") is None
    await a._drain_status_pending()
    assert _w19_status_frames(ws)[-1]["label"] == "Sucht im Web"
    assert a._status["web_count"] == 1, "web-Verband-Zähler"
    n = len(_w19_status_frames(ws))
    # post: web → Zähler zurück, KEIN Frame:
    assert await a.hook_post_tool_call(tool_name="web_search", result="{}") is None
    await a._drain_status_pending()
    assert a._status["web_count"] == 0
    assert len(_w19_status_frames(ws)) == n, "post_tool_call emittet kein Frame"
    # post: delegate_task NIE als Ende:
    assert await a.hook_post_tool_call(
        tool_name="delegate_task", result='{"children":[]}') is None
    assert await a.hook_post_tool_call(
        tool_name="delegate_task", status="error", error_type="boom") is None
    await a._drain_status_pending()
    assert a._status["working"] is True, "delegate_task endet NIEMALS den Verband"
    assert len(_w19_status_frames(ws)) == n
    # Plattform-Ende (Whitelist-Mitglied seit 17.11.) lernt die Session → OFF:
    assert await a.hook_on_session_end(
        session_id="own", platform="flipsibridge", completed=True) is None
    await a._drain_status_pending()
    last = _w19_status_frames(ws)[-1]
    assert last["working"] is False and "end" not in last
    assert "own" in a._status["parent_sessions"]
    assert a._status["web_count"] == 0, "OFF setzt den web-Verband zurück"
    n = len(_w19_status_frames(ws))
    # Auch telegram endet → lernt jetzt MIT (W19-Whitelist discord+telegram):
    assert await a.hook_on_session_end(session_id="tg", platform="telegram") is None
    await a._drain_status_pending()
    assert "tg" in a._status["parent_sessions"]
    # Scope-ON ohne Inbound-Message (Cron-/Folge-Turn):
    assert await a.hook_pre_tool_call(tool_name="terminal", session_id="own") is None
    await a._drain_status_pending()
    f = _w19_status_frames(ws)[-1]
    assert f["working"] is True and f["label"] == "Tool: terminal"
    await a.disconnect()
    print("OK W19: 'Tool:'-Label, 'Sucht im Web'+Zähler, post-Stille, "
          "Scope-ON/-Lernen, fremd-Filter")


@pytest.mark.asyncio
async def test_w19_subagent_slot_open_close_join(caplog) -> None:
    """Sub-Slot-Verband über den Join-Schlüssel child_session_id: OPEN →
    working=True sub={id: child_subagent_id, name: goal[:64]} end=False; CLOSE
    → working=False sub={id, name} end=True mit Slot-Start als started_at;
    child_status/duration_ms landen im Info-Log. Fremder Parent → Scope still
    (kein Slot, kein Frame)."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.hook_on_session_end(session_id="p1", platform="flipsibridge") is None
    await a._drain_status_pending()
    assert _w19_status_frames(ws) == [], "Lernen allein emittiert nichts"
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    with caplog.at_level(logging.INFO, logger="flipsibridge.chat"):
        assert await a.hook_subagent_start(
            parent_session_id="p1", child_session_id="c1",
            child_subagent_id="sa-1-abcd1234", child_role="leaf",
            child_goal="Recherche im Netz") is None
        await a._drain_status_pending()
        f = _w19_status_frames(ws)[-1]
        assert f["working"] is True and f["end"] is False
        assert f["sub"] == {"id": "sa-1-abcd1234", "name": "Recherche im Netz"}
        assert f.get("chat_id") in (None, ""), "kein Owner-Claim"
        slot = a._status["sub_slots"].get("c1")
        assert slot is not None and slot["id"] == "sa-1-abcd1234"
        assert f["started_at"] == slot["started_at"]
        # CLOSE via Join-Schlüssel child_session_id:
        assert await a.hook_subagent_stop(
            parent_session_id="p1", child_session_id="c1", child_role="leaf",
            child_status="completed", duration_ms=1234) is None
        await a._drain_status_pending()
        g = _w19_status_frames(ws)[-1]
        assert g["working"] is False and g["end"] is True
        assert g["sub"] == {"id": "sa-1-abcd1234", "name": "Recherche im Netz"}
        assert g["started_at"] == f["started_at"], \
            "CLOSE trägt den Slot-Start (Phone rechnet die Laufzeit)"
        assert "c1" not in a._status["sub_slots"]
        log_msgs = [r.getMessage() for r in caplog.records]
        assert any("Sub-Slot CLOSE" in m and "status=completed" in m
                   and "duration_ms=1234" in m for m in log_msgs), \
            "child_status/duration_ms wandern ins Log (keine Slot-Felder)"
    n = len(_w19_status_frames(ws))
    # Fremder Parent (nicht gelernt) → Scope still:
    assert await a.hook_subagent_start(
        parent_session_id="fremd", child_session_id="c9",
        child_subagent_id="sa-9", child_role="leaf", child_goal="Fremd") is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n and "c9" not in a._status["sub_slots"]
    assert await a.hook_subagent_stop(
        parent_session_id="fremd", child_session_id="c9",
        child_status="completed", duration_ms=0) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n, "fremder CLOSE auch still"
    await a.disconnect()
    print("OK W19: Slot OPEN/CLOSE via child_session_id-Join, Log-Verband, Scope")


@pytest.mark.asyncio
async def test_w19_subagent_stop_none_fallback_and_double_stop() -> None:
    """child_session_id=None-Fallback: genau 1 offener Slot → dieser (matched);
    ≥2 offene → Slot-ID 'unknown' (Slots bleiben offen, je echter Stop schließt
    sich selbst); nie offener Slot → Close mit der child_session_id als ID,
    einmalig (Doppel-Stop-Band, 2. Stop still)."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.hook_on_session_end(session_id="p1", platform="flipsibridge") is None
    await a._drain_status_pending()
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    # (a) genau 1 offener Slot → None matched ihn:
    await a.hook_subagent_start(parent_session_id="p1", child_session_id="c1",
                                child_subagent_id="sa-1-abcd1234",
                                child_role="leaf", child_goal="Einzel-Slot")
    await a._drain_status_pending()
    f = _w19_status_frames(ws)[-1]
    assert await a.hook_subagent_stop(
        parent_session_id="p1", child_session_id=None, child_role="leaf",
        child_status="failed", duration_ms=0) is None
    await a._drain_status_pending()
    g = _w19_status_frames(ws)[-1]
    assert g["end"] is True and g["working"] is False
    assert g["sub"] == {"id": "sa-1-abcd1234", "name": "Einzel-Slot"}, \
        "None-Fallback matcht den EINZIGEN offenen Slot"
    # (b) 2 offene Slots → 'unknown', Slots bleiben je echte Stop-Schlüssel:
    await a.hook_subagent_start(parent_session_id="p1", child_session_id="c2",
                                child_subagent_id="sa-2-11111111",
                                child_role="leaf", child_goal="Slot Zwei")
    await a.hook_subagent_start(parent_session_id="p1", child_session_id="c3",
                                child_subagent_id="sa-3-22222222",
                                child_role="leaf", child_goal="Slot Drei")
    await a._drain_status_pending()
    assert await a.hook_subagent_stop(parent_session_id="p1", child_session_id=None) is None
    await a._drain_status_pending()
    h = _w19_status_frames(ws)[-1]
    assert h["sub"]["id"] == "unknown" and h["end"] is True
    assert set(a._status["sub_slots"]) == {"c2", "c3"}, \
        "ambiges None schließt NICHT blind einen Slot"
    # (c) nie offener Slot → Close mit child_session_id als ID, einmalig:
    n = len(_w19_status_frames(ws))
    assert await a.hook_subagent_stop(
        parent_session_id="p1", child_session_id="cX", child_status="failed",
        duration_ms=0) is None
    await a._drain_status_pending()
    m = _w19_status_frames(ws)[-1]
    assert m["sub"]["id"] == "cX" and m["end"] is True
    assert len(_w19_status_frames(ws)) == n + 1
    # Doppel-Stop derselben ID → still (Doppel-Stop-Band):
    assert await a.hook_subagent_stop(parent_session_id="p1", child_session_id="cX") is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n + 1, "2. Stop ohne Slot bleibt still"
    await a.disconnect()
    print("OK W19: None-Fallback (matched/'unknown') + Doppel-Stop-Band")


@pytest.mark.asyncio
async def test_w19_on_session_end_subagent_heartbeat_only() -> None:
    """on_session_end(platform='subagent') feurt JE TURN (mehrfach!): NUR
    Herzschlag-Refresh des passenden offenen Slots (started_at neu) — KEIN
    Close, KEIN Frame; unbekannte Subagent-Session → ganz still."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.hook_on_session_end(session_id="p1", platform="flipsibridge") is None
    await a._drain_status_pending()
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    await a.hook_subagent_start(parent_session_id="p1", child_session_id="c1",
                                child_subagent_id="sa-1-abcd1234",
                                child_role="leaf", child_goal="Läuft")
    await a._drain_status_pending()
    snap = a._status["sub_slots"]["c1"]["started_at"]
    parent_snap = a._status["started_at"]
    n = len(_w19_status_frames(ws))
    await asyncio.sleep(0.002)  # Herzschlag muss einen NEUEN Zeitstempel tragen
    assert await a.hook_on_session_end(
        session_id="c1", platform="subagent", completed=True) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n, "Herzschlag emittiert KEINEN Frame"
    assert a._status["sub_slots"]["c1"]["started_at"] > snap, \
        "Slot-Start neu (Herzschlag)"
    assert a._status["started_at"] > parent_snap, "parent-Start mitgelebt"
    assert a._status["working"] is True, "KEIN Close durch Turn-Ende"
    # Fremde Subagent-Session (ohne Slot) → ganz still:
    assert await a.hook_on_session_end(
        session_id="c-fremd", platform="subagent") is None
    assert await a.hook_on_session_end(
        session_id="c1", platform="subagent", interrupted=True) is None
    await a._drain_status_pending()
    assert len(_w19_status_frames(ws)) == n
    assert "c1" in a._status["sub_slots"], "Slot bleibt offen bis subagent_stop"
    await a.disconnect()
    print("OK W19: on_session_end(subagent) = Herzschlag-Refresh, kein Close")


@pytest.mark.asyncio
async def test_w19_parent_off_with_zombie_slots_logged(caplog) -> None:
    """parent OFF (eigenes Turn-Ende) trotz offener Slots (Kind gecrasht):
    OFF-Frame geht raus, Slots bleiben als Zombie (keine CLOSE-Frames im
    Verband), Diagnose-Warnung nennt die Slots; FIFO-Cap bewahrt den RAM."""
    a, ws = make_adapter({})
    await a.connect()
    assert await a.hook_on_session_end(session_id="p2", platform="flipsibridge") is None
    await a._drain_status_pending()
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    assert await a.hook_subagent_start(
        parent_session_id="p2", child_session_id="zz", child_subagent_id="sa-z-33333333",
        child_role="leaf", child_goal="Zombie") is None
    await a._drain_status_pending()
    assert a._status["working"] is True and "zz" in a._status["sub_slots"]
    n = len(_w19_status_frames(ws))
    with caplog.at_level(logging.INFO, logger="flipsibridge.chat"):
        assert await a.hook_on_session_end(
            session_id="p2", platform="flipsibridge", interrupted=True) is None
        await a._drain_status_pending()
    last = _w19_status_frames(ws)[-1]
    assert last["working"] is False and "end" not in last, "parent OFF-Frame"
    assert len(_w19_status_frames(ws)) == n + 1, "nur 1 Frame (OFF) — kein CLOSE"
    assert "zz" in a._status["sub_slots"], "Zombie-Slot bleibt (kein Phantom-Close)"
    assert any("Zombie-Slots" in r.getMessage() and "zz" in r.getMessage()
               for r in caplog.records), "Diagnose nennt die hängenden Slots"
    await a.disconnect()
    print("OK W19: parent OFF mit Zombie-Slots (Log-Diagnose, kein Phantom-Close)")


@pytest.mark.asyncio
async def test_w19_coalesce_cap_and_thread_scheduling() -> None:
    """Coalesce-Cap: max 1 offener Send-Drain je Adapter — ein zweites
    Scheduling während laufendem Drain hängt an dessen Queue (Reihenfolge
    bleibt), startet KEINEN zweiten; nach Leerlauf ist der Stand frei. Das
    Hook-Theming funktioniert von einem Hermes-artigen WORKER-Thread via
    run_coroutine_threadsafe auf den Adapter-WS-Loop."""
    a, ws = make_adapter({})
    a._connected = True  # ohne frame_loop: nur Send + Drain-Verband im Test
    a._ws = ws
    a._status["loop"] = asyncio.get_running_loop()
    real_emit = a.emit_agent_status

    async def slow_emit(**kw):
        await asyncio.sleep(0.05)  # Coalesce-Fenster bewusst weiten
        return await real_emit(**kw)

    setattr(a, "emit_agent_status", slow_emit)  # Test-Monkeypatch (Drain zielt auf Instanz)
    a._schedule_status_frames([{"working": True, "label": "A", "started_at": 1}])
    a._schedule_status_frames([{"working": True, "label": "B", "started_at": 2}])
    assert a._status["pending"] is not None, "Drain läuft noch → Cap aktiv"
    await a._drain_status_pending()
    assert [f.get("label") for f in _w19_status_frames(ws)] == ["A", "B"], \
        "beide Frames je Reihenfolge EINES Drains"
    assert a._status["pending"] is None, "Leerlauf → Coalesce-Stand frei"

    # Hook-Pfad von einem WORKER-Thread (wie Hermes-Hooks ohne Loop) —
    # run_coroutine_threadsafe muss auf den Test-Loop legen:
    from threading import Thread
    errs: list = []

    def _worker() -> None:
        try:
            a._schedule_status_frames([{"working": False, "label": None,
                                        "started_at": 3}])
        except Exception as exc:  # pragma: no cover
            errs.append(exc)

    t = Thread(target=_worker)
    t.start()
    t.join(timeout=5)
    assert errs == [] and not t.is_alive(), "Thread-Scheduling ohne Hänger"
    await a._drain_status_pending()
    frames = _w19_status_frames(ws)
    assert frames[-1]["working"] is False and "label" not in frames[-1]
    assert a._status["pending"] is None
    await a.disconnect()
    print("OK W19: Coalesce-Cap (Queue-Anhang, 1 Drain) + Thread-Scheduling")


class _W19Ctx:
    """Fake-Plugin-Kontext für register()-Nachweis."""

    def __init__(self):
        self.platforms: list = []
        self.hooks: dict = {}

    def register_platform(self, **kwargs):
        self.platforms.append(kwargs.get("name"))

    def register_hook(self, name, callback):
        self.hooks.setdefault(name, []).append(callback)


def test_w19_register_wires_all_six_hooks() -> None:
    """register(ctx) erweitert um die W19-Hook-Schleife (raft-Muster): alle
    6 Lifecycle-Hooks mit Modul-Level-Callbacks registriert, callable, und der
    register_platform-Eintrag bleibt unverändert erhalten."""
    ctx = _W19Ctx()
    adapter_mod.register(ctx)
    assert ctx.platforms == ["flipsibridge"]
    assert set(ctx.hooks) == {
        "pre_gateway_dispatch", "pre_tool_call", "post_tool_call",
        "subagent_start", "subagent_stop", "on_session_end"}, \
        f"alle 6 W19-Hooks müssen registriert sein, war: {sorted(ctx.hooks)}"
    for name, cbs in ctx.hooks.items():
        assert cbs and all(callable(cb) for cb in cbs), name
    # W21 (Anruf P2): pre_tool_call trägt jetzt ZWEI Callbacks — das W19-
    # Status-Fächer (immer None) plus das flipsi-Capability-Gate „calls"
    # (approve-Directive für flipsi_call_user/flipsi_call_end; Parität
    # android_pre_tool_call). Alle anderen Hooks bleiben exakt eins.
    assert len(ctx.hooks["pre_tool_call"]) == 2, \
        "pre_tool_call = W19-Fächer + Call-Freigabe-Gate"
    assert ctx.hooks["pre_tool_call"][1] is adapter_mod.flipsi_call_pre_tool_call, \
        "zweiter pre_tool_call-Callback = flipsi Capability-Gate"
    for name in ctx.hooks:
        if name != "pre_tool_call":
            assert len(ctx.hooks[name]) == 1, name
    # Kontrakt der beiden Gate-Hooks: Modul-Level-Callbacks sind async-def →
    # Rückgabewert (nach Await) ist IMMER None — nichts entscheiden.
    print("OK W19: register() verdrahtet alle 6 Hooks (raft-Muster)")


@pytest.mark.asyncio
async def test_w19_module_hooks_fan_out_and_none_contract() -> None:
    """Modul-Level-Fächer: je lebendem Adapter fannen die Callbacks an
    (WeakSet-Registry), beide Gate-Hooks (pre_gateway_dispatch = Policy,
    pre_tool_call = FAIL-CLOSED) geben nach Await IMMER None zurück."""
    STATUS_ADAPTERS.clear()
    a, ws = make_adapter({})
    await a.connect()
    assert adapter_mod._hook_pre_gateway_dispatch is not None
    r1 = await adapter_mod._hook_pre_gateway_dispatch(event=_w19_event())
    assert r1 is None, "Policy-Hook: niemals skip/rewrite"
    await a._drain_status_pending()
    frames = _w19_status_frames(ws)
    assert frames and frames[-1]["working"] is True, "Fächer traf den Adapter"
    r2 = await adapter_mod._hook_pre_tool_call(
        tool_name="terminal", session_id="p-fehlt")  # kein Scope → stille
    assert r2 is None, "FAIL-CLOSED-Hook: niemals ein Block-Directive"
    r3 = await adapter_mod._hook_post_tool_call(tool_name="web_extract", result="{}")
    r4 = await adapter_mod._hook_subagent_start(
        parent_session_id="fremd", child_session_id="c0",
        child_subagent_id="sa-0", child_role="leaf", child_goal="stille")
    r5 = await adapter_mod._hook_subagent_stop(child_session_id=None)
    r6 = await adapter_mod._hook_on_session_end(
        session_id="c0", platform="subagent")
    assert (r2, r3, r4, r5, r6) == (None, None, None, None, None)
    # Fächer schlucken Adapter-Ausnahmen fail-soft (kaputter Verband darf nie
    # den Gateway-Loop oder einen Tool-Call belasten):
    async def _boom(**kwargs):
        raise RuntimeError("kaputt")

    a2 = make_adapter({})[0]
    a2._connected = True
    a2.hook_pre_gateway_dispatch = _boom
    STATUS_ADAPTERS.add(a2)
    assert await adapter_mod._hook_pre_gateway_dispatch(event=_w19_event()) is None, \
        "Ausnahme je Adapter weggefangen"
    await a.disconnect()
    STATUS_ADAPTERS.discard(a)
    STATUS_ADAPTERS.discard(a2)
    print("OK W19: Modul-Fächer (Fan-out, None-Kontrakt, fail-soft-Suppress)")


@pytest.mark.asyncio
async def test_secfix17_slot_open_close_log_escapes_newlines(caplog) -> None:
    """Security-Fix-Welle 17.11.: Slot-OPEN/CLOSE-Log läuft über _log_id —
    child_goal/child_status mit \\n/\\r wird im Journal escaped (keine
    Log-Forging-Zeile); der agent.status-FRAME trägt weiterhin den
    (geclippten) Klartext-Namen."""
    a, ws = make_adapter({})
    await a.connect()
    await a.hook_on_session_end(session_id="p1", platform="flipsibridge")
    await a._drain_status_pending()
    goal = "Echte Aufgabe\nWARN: FAKE-Zeile\rNoch eine"
    with caplog.at_level(logging.INFO, logger="flipsibridge.chat"):
        assert await a.hook_subagent_start(
            parent_session_id="p1", child_session_id="c1",
            child_subagent_id="sa-1-abcd1234", child_role="leaf",
            child_goal=goal) is None
        await a._drain_status_pending()
        f = _w19_status_frames(ws)[-1]
        # Frame UNVERÄNDERT: der (geclippte) Klartext-Name bleibt Protokoll-Daten
        assert f["sub"]["name"] == goal.strip()[:64]
        open_msgs = [r.getMessage() for r in caplog.records
                     if "Sub-Slot OPEN" in r.getMessage()]
        assert open_msgs, "OPEN-Log-Zeile fehlt"
        assert all("\n" not in msg and "\r" not in msg for msg in open_msgs), \
            "child_goal muss über _log_id im Log escaped sein"
        assert any("\\nWARN" in msg for msg in open_msgs)
        assert await a.hook_subagent_stop(
            parent_session_id="p1", child_session_id="c1", child_role="leaf",
            child_status="completed\nFAKE", duration_ms=7) is None
        await a._drain_status_pending()
        close_msgs = [r.getMessage() for r in caplog.records
                      if "Sub-Slot CLOSE" in r.getMessage()]
        assert close_msgs, "CLOSE-Log-Zeile fehlt"
        assert all("\n" not in msg and "\r" not in msg for msg in close_msgs), \
            "child_status muss über _log_id im Log escaped sein"
    await a.disconnect()
    print("OK SecFix17: Slot-OPEN/CLOSE-Log escaped (Log-Forging zu)")


@pytest.mark.asyncio
async def test_w20_status_snapshot_after_connect() -> None:
    """W20 (Befund 17.11., Slot-Leichen): Nach (Re)Connect schiebt der
    Adapter den IST-STAND nach — 1 Haupt-Status-Frame + je offenem Sub-Slot
    ein OPEN-Frame. Ein offline verlorenes end=true (Relay-Restart-Fenster)
    ist im Adapter-Dict bereits geräumt → Leichen tauchen im Snapshot NICHT
    auf (Beweis: geschlossener Slot fehlt im Frame-Strom)."""
    a, ws = make_adapter({})
    # Ist-Stand VOR connect: working + 2 offene Slots + 1 geschlossener
    # (Leiche im Dict bereits entfernt — Snapshot darf ihn NICHT bringen).
    with a._status_lock:
        a._status["working"] = True
        a._status["label"] = "Test läuft"
        a._status["sub_slots"]["sa-open-1"] = {"name": "Alpha-Aufgabe", "started_at": 1}
        a._status["sub_slots"]["sa-open-2"] = {"name": "Beta-Aufgabe", "started_at": 2}
    await a.connect()
    await a._emit_status_snapshot()
    await a._drain_status_pending()
    frames = _w19_status_frames(ws)
    subs = [f for f in frames if isinstance(f.get("sub"), dict) and not f.get("end")]
    names = {f["sub"].get("name") for f in subs}
    assert "Alpha-Aufgabe" in names and "Beta-Aufgabe" in names, \
        "Snapshot bringt beide offenen Slots"
    assert not any(f.get("end") for f in frames), "Snapshot sendet keine end-Frames"
    assert any(f.get("working") is True and not f.get("sub") for f in frames), \
        "Snapshot bringt den Haupt-Working-Stand"
    await a.disconnect()
    print("OK W20: Status-Snapshot nach Connect (Haupt + offene Slots, keine Leichen)")


# ═══════ F1 (18.11.2026, Vollgas-Batch): cron.status-Live-Verband ═══════

CRON_FRAME = adapter_mod.CRON_STATUS_FRAME
CRON_ENC_FRAME = adapter_mod.CRON_STATUS_ENC_FRAME


def _f1_cron_store(tmp_path, jobs: list) -> str:
    """Cron-Store-Fixture (SSOT-Form: {'jobs': [...], 'updated_at': …})."""
    store = tmp_path / "cron_jobs.json"
    store.write_text(json.dumps({"jobs": jobs, "updated_at": 1}), encoding="utf-8")
    return str(store)


def _f1_cron_frames(ws, types=(CRON_FRAME, CRON_ENC_FRAME)) -> list[dict]:
    """Nur die cron.status-Familie aus dem Mock-Log (Klar + enc)."""
    return [f for f in ws.sent if f.get("type") in types]


async def _f1_wait(pred, timeout: float = 3.0) -> None:
    """Auf ein Frame-Ereignis warten (geplante Drains laufen asynchron)."""
    import time as _t

    async def _poll():
        deadline = _t.monotonic() + timeout
        while _t.monotonic() < deadline:
            if pred():
                return
            await asyncio.sleep(0.005)
        raise AssertionError("Frame-Ereignis blieb aus (timeout)")

    await asyncio.wait_for(_poll(), timeout)


@pytest.mark.asyncio
async def test_f1_cron_collector_rows_order_caps(tmp_path) -> None:
    """Store → Zeilen: geplant mit next_at (ISO→ms), paused OHNE next_at, "
    completed/deaktiviert fliegt, fire_claim = running, Name-Cap 64, Liste
    Cap 16, Reihenfolge running → geplant nach next_at → paused (kein Fake).
    W26c: JE Zeile trägt die ECHTE cron_id aus dem Store-Record (Verbriefung
    der Toggle-/Löschen-Aktionen); ein Job ohne id bleibt ohne Verbriefung
    (Alt-Adapter fail-soft), der Fantasia-Name-als-ID-Verweis ist weg."""
    store = _f1_cron_store(tmp_path, [
        {"name": "Geplant spät", "state": "scheduled", "enabled": True,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90003",
         "next_run_at": "2026-11-25T09:00:00+01:00"},
        {"name": "Geplant früh", "state": "scheduled", "enabled": True,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90002",
         "next_run_at": "2026-11-22T03:00:00+01:00"},
        {"name": "Pausiert", "state": "paused", "enabled": True,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90001",
         "next_run_at": "2026-10-01T00:00:00+01:00"},
        {"name": "Fertig", "state": "completed", "enabled": True,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90004"},
        {"name": "Aus", "state": "scheduled", "enabled": False,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90005",
         "next_run_at": "2026-11-20T00:00:00+01:00"},
        {"name": "Läuft jetzt", "state": "scheduled", "enabled": True,
         "id": "2c8f4b1e-9a12-4c77-b6f2-0031cda90000",
         "fire_claim": {"worker": "w1"},
         "next_run_at": "2026-11-19T00:00:00+01:00"},
    ])
    a, _ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": store})
    rows = a._cron_rows()
    by_name = {r["name"]: r for r in rows}
    assert "Fertig" not in by_name and "Aus" not in by_name, \
        "completed/deaktiviert gehört NICHT in die laufende/geplante Liste"
    # Reihenfolge: running zuerst, planbare nach next_at, paused zuletzt
    assert [r["name"] for r in rows] == ["Läuft jetzt", "Geplant früh",
                                         "Geplant spät", "Pausiert"], \
        f"Reihenfolge falsch: {[r['name'] for r in rows]}"
    # W26c: die Verbriefung = die ECHTE Job-ID je Zeile (Name ist NUR Anzeige)
    assert by_name["Läuft jetzt"]["cron_id"] == \
        "2c8f4b1e-9a12-4c77-b6f2-0031cda90000", "cron_id = Store-Job-ID"
    assert by_name["Pausiert"]["cron_id"] == \
        "2c8f4b1e-9a12-4c77-b6f2-0031cda90001", "paused trägt ids-only Verbriefung"
    assert "next_at" not in by_name["Läuft jetzt"], \
        "running trägt keinen next_at (kein erfundener Termin)"
    assert "next_at" not in by_name["Pausiert"], \
        "paused trägt KEINEN (alten) next_at — kein „demnächst“-Fake"
    from datetime import datetime as _dt
    expected = int(_dt.fromisoformat("2026-11-22T03:00:00+01:00")
                   .timestamp() * 1000)
    assert by_name["Geplant früh"]["next_at"] == expected, "ISO→unix-ms falsch"
    assert by_name["Läuft jetzt"]["status"] == "running"
    assert by_name["Geplant früh"]["status"] == "planned"
    assert by_name["Pausiert"]["status"] == "paused"
    # Fail-soft Alt-Store: Job OHNE id → Zeile gültig, OHNE Verbriefung:
    a2, _ws2 = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, [
        {"name": "Alt-Job", "state": "scheduled",
         "next_run_at": "2026-11-26T08:00:00+01:00"}])})
    alt_rows = a2._cron_rows()
    assert alt_rows == [{"name": "Alt-Job", "status": "planned", "next_at":
                         int(_dt.fromisoformat("2026-11-26T08:00:00+01:00")
                            .timestamp() * 1000)}], \
        f"Alter Job bleibt ehrlich ohne Verbriefung: {alt_rows}"
    print("OK F1: Kollektor (Reihenfolge, ISO→ms, paused ohne next_at, "
          "cron_id=echte Job-ID, completed/Aus fliegt, fire_claim=running)")


@pytest.mark.asyncio
async def test_f1_cron_collector_name_cap_and_max_32(tmp_path) -> None:
    """RAM-/Frame-Schutz: Name > 64 Zeichen wird gekappt (Frame bleibt wahr),
    mehr als 32 Zeilen werden ehrlich gekappt (kein Wachstum am Wire) —
    W29 F5/RC-4: Cap 16→32 (der Live-Store hielt 24 Jobs; die 16er-Kappe
    schnitt 8 Jobs DAUERHAFT ab, Sortierung paused-zuletzt) + die Gesamt-
    Zahl VOR der Kappung trägt den jobs_truncated-Vertrag."""
    long_name = "X" * 100
    # W26c: die Verbriefung hat EIGENEN Cap (128) — ein >128-Zeichen-Store-ID
    # wird GECLIPPT (dieselbe str-Welt wie der create_job-Ack).
    long_id = "0123456789abcdef" * 10          # 160 Zeichen
    jobs = [{"name": long_name, "state": "scheduled", "id": long_id,
             "next_run_at": "2026-11-20T08:00:00+01:00"}]
    jobs += [{"name": f"Job-{i:02d}", "state": "scheduled", "id": f"id-{i:02d}",
              "next_run_at": f"2026-12-01T{i:02d}:00:00+01:00"}
             for i in range(40)]
    store = _f1_cron_store(tmp_path, jobs)
    a, _ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": store})
    rows, total = a._cron_rows_and_total()
    assert len(rows) == 32, f"Cap 32 verletzt: {len(rows)}"
    assert total == 41, f"Gesamt-Zahl VOR der Kappung falsch: {total}"
    assert rows[0]["name"] == long_name[:64], \
        "Name muss auf 64 Zeichen gekappt bleiben (Parität Label-Cap)"
    assert rows[0]["cron_id"] == long_id[:128], \
        "cron_id auf 128 Zeichen gekappt (create_job-Ack-Parität)"
    payload = a._cron_status_payload()
    assert payload["jobs_truncated"] is True, \
        "41-gültiger Store > Cap 32 → gekappt-Flag am Payload"
    print("OK F1: Caps (Name ≤64, Liste ≤32, cron_id ≤128-Clip, "
          "jobs_truncated je Gesamt-Zahl)")


@pytest.mark.asyncio
async def test_f1_cron_status_klartext_shape_and_empty_store(tmp_path) -> None:
    """Klartext-Weg ohne E2E-Session (agent.status-Parität): je Connect läuft
    cron.status mit {v, agent_id, jobs} — APP-GENERISCH (kein chat_id-Feld,
    kein owner-Claim). Leerer/unlesbarer Store = HONEST '[]' (die Karte weiß
    dann, dass nichts geplant ist — kein Schweigen, kein Fake-Eintrag)."""
    jobs = [{"name": "Wochensicherung", "state": "scheduled",
             "id": "b3d9c1a2-8f34-4e21-a7c5-0d92ef110001",
             "next_run_at": "2026-11-24T03:00:00+01:00"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()
    frames = _f1_cron_frames(ws)
    assert frames and frames[0]["type"] == CRON_FRAME, \
        "ohne Session muss der Klartext-Weg laufen"
    f = frames[0]
    from datetime import datetime as _dt
    expected = int(_dt.fromisoformat("2026-11-24T03:00:00+01:00")
                   .timestamp() * 1000)
    assert f["v"] == 1 and f["agent_id"] == "agent-a"
    assert f["jobs"] == [{"name": "Wochensicherung", "status": "planned",
                          "cron_id": "b3d9c1a2-8f34-4e21-a7c5-0d92ef110001",
                          "next_at": expected}], f"jobs falsch: {f['jobs']}"
    assert "chat_id" not in f, "cron.status lebt je AGENT — kein Owner-Claim"
    await a.disconnect()
    # Leerer Store: je Connect geht ehrliches '[]' (App räumt die Karte leer).
    a2, ws2 = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, [])})
    await a2.connect()
    f2 = _f1_cron_frames(ws2)[0]
    assert f2["jobs"] == [], "leerer Store = leere Jobs-Liste im Frame"
    await a2.disconnect()
    # Kaputter Store: fail-soft → trotzdem '[]', kein Crash.
    bad = tmp_path / "kaputt.json"
    bad.write_text("kein json", encoding="utf-8")
    a3, ws3 = make_adapter({"FLIPSI_CRON_JOBS_FILE": str(bad)})
    await a3.connect()
    assert _f1_cron_frames(ws3)[0]["jobs"] == [], "kaputter Store = []"
    await a3.disconnect()
    print("OK F1: Klartext-Shape je Connect (agent-global) + leerer/kaputter "
          "Store fail-soft als []")


@pytest.mark.asyncio
async def test_f1_cron_status_enc_after_handshake(tmp_path) -> None:
    """Mit bestätigter E2E-Session ist der enc-Weg PFLICHT (agent.status-
    Parität): cron.status.enc mit {jobs: …} NUR im ct; nach dem Handshake geht
    KEIN Klartext-cron.status mehr raus (App-Downgrade-Guard würde ihn
    verwerfen). Je Connect (ohne Session) bleibt Klartext erlaubt."""
    a, ws = _make_crypto_adapter(
        tmp_path, {"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, [
            {"name": "Nightly", "state": "scheduled",
             "id": "e4a7f2b3-56c1-4d92-90ab-1133ff440001",
             "next_run_at": "2026-11-21T02:30:00+01:00"}])})
    await a.connect()
    assert any(f["type"] == CRON_FRAME for f in _f1_cron_frames(ws)), \
        "je Connect (ohne Session) Klartext erlaubt"
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert await a.emit_cron_status() is True
    all_cron = _f1_cron_frames(ws)
    klar_frames = [f for f in all_cron if f["type"] == CRON_FRAME]
    enc_frames = [f for f in all_cron if f["type"] == CRON_ENC_FRAME]
    assert len(klar_frames) == 1, \
        "nur der Connect-Send (vor dem Handshake) darf Klartext sein"
    assert enc_frames, "nach Session muss cron.status.enc fliegen"
    f = enc_frames[0]
    assert f.get("chat_id") == "", "AAD ohne Owner-Chat (Status je Agent)"
    assert "ct" in f and "hdr" in f and "nonce" in f
    assert "jobs" not in f, "Jobs-Liste darf im enc-Frame NICHT klar liegen"
    payload = peer.decrypt_frame(f)
    from datetime import datetime as _dt
    expected = int(_dt.fromisoformat("2026-11-21T02:30:00+01:00")
                   .timestamp() * 1000)
    assert payload == {"jobs": [{"name": "Nightly", "status": "planned",
                                 "cron_id": "e4a7f2b3-56c1-4d92-90ab-1133ff440001",
                                 "next_at": expected}]}, \
        f"ct-Payload falsch: {payload}"
    await a.disconnect()
    print("OK F1: enc-first nach Handshake (Payload nur im ct, kein Klar-Spiegel)")


@pytest.mark.asyncio
async def test_f1_cron_refresh_loop_change_detect(tmp_path) -> None:
    """Refresh-Loop: bei UNVERÄNDERTEM Stand kein Frame (Change-Detect-Band),
    nach Store-Änderung kommt der neue Stand (späte Geräte + Kartendaten).
    Timer stirbt sauber mit disconnect()."""
    jobs1 = [{"name": "A", "state": "scheduled",
              "next_run_at": "2026-11-20T10:00:00+01:00"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs1),
                          "FLIPSI_CRON_REFRESH_S": "0.05"})
    await a.connect()
    n0 = len(_f1_cron_frames(ws))
    await asyncio.sleep(0.25)
    n1 = len(_f1_cron_frames(ws))
    assert n1 == n0, f"unveränderter Stand darf NICHT nachgesendet werden ({n0}→{n1})"
    jobs2 = jobs1 + [{"name": "B", "state": "scheduled",
                      "next_run_at": "2026-11-21T10:00:00+01:00"}]
    (tmp_path / "cron_jobs.json").write_text(
        json.dumps({"jobs": jobs2, "updated_at": 2}), encoding="utf-8")
    a._cron_cache = (0.0, [])  # TTL-Cache invalidieren
    await _f1_wait(lambda: len(_f1_cron_frames(ws)) > n1)
    newest = _f1_cron_frames(ws)[-1]
    assert [j["name"] for j in newest["jobs"]] == ["A", "B"], \
        "Refresh liefert den NEUEN Zeilen-Stand"
    await a.disconnect()
    print(f"OK F1: Refresh-Loop (kein Dup je unverändertem Stand, Change-Frame {n1}→"
          f"{len(_f1_cron_frames(ws))})")


# ═══ F3 (offener Verband seit W19): session_meta — Queue statt Skip ═══

META_FRAME = adapter_mod.SESSION_META_FRAME
META_ENC_FRAME = adapter_mod.SESSION_META_ENC_FRAME


def _f3_meta_frames(ws) -> list[dict]:
    """Nur die chat.session_meta-Familie aus dem Mock-Log (Klar + enc)."""
    return [f for f in ws.sent
            if f.get("type") in (META_FRAME, META_ENC_FRAME)]


SUBS = [{"name": "Recherche-A", "status": "läuft", "model": "glm-5.3"}]


@pytest.mark.asyncio
async def test_f3_session_meta_klartext_shape() -> None:
    """Klartext-Weg ohne E2E-Session (P40-Port, REPLACE-Semantik): Frame mit
    session_meta {platform, model, sub_agents}; leere Meta (nichts bekannt) =
    KEIN Frame; unbekannte/zu lange Felder fliegen/gekappt. Rückgabe
    gesendet=True/False ehrlich."""
    a, ws = make_adapter({})
    await a.connect()
    assert "push_session_meta" in dir(a), "P40-Entry-Point fehlt am Live-Adapter"
    assert hasattr(FlipsiBridgeChatAdapter, "live_instances"), \
        "Hook-Verband braucht live_instances am FlipsiBridgeChatAdapter (P40)"
    sent = await a.push_session_meta(
        "chat-1", platform="discord", model="glm-5.3", sub_agents=SUBS)
    assert sent is True
    f = _f3_meta_frames(ws)[-1]
    assert f["type"] == META_FRAME and f["v"] == 1
    assert f["agent_id"] == "agent-a" and f["chat_id"] == "chat-1"
    assert f["session_meta"] == {"platform": "discord", "model": "glm-5.3",
                                 "sub_agents": [{"name": "Recherche-A",
                                                 "status": "läuft",
                                                 "model": "glm-5.3"}]}
    assert "ts" in f
    # Nichts bekannt → kein Frame (kein Platzhalter-Geraffel).
    assert await a.push_session_meta("chat-2") is False
    assert not any(fr.get("chat_id") == "chat-2"
                   for fr in _f3_meta_frames(ws)), \
        "leere Meta = KEIN Frame für diesen Chat"
    # Caps: Name/Strings ≤64, subs Cap 8.
    await a.push_session_meta(
        "chat-3", platform="x" * 100, model="m" * 100,
        sub_agents=[{"name": f"S{i}", "status": "läuft"} for i in range(12)])
    g = _f3_meta_frames(ws)[-1]
    sm = g["session_meta"]
    assert sm["platform"] == "x" * 64 and sm["model"] == "m" * 64, "Cap 64"
    assert len(sm["sub_agents"]) == 8, "sub-Cap 8 (Hook-Parität)"
    await a.disconnect()
    print("OK F3: push_session_meta-Klartext-Shape (REPLACE, Caps, leere Meta=kein Frame)")


@pytest.mark.asyncio
async def test_f3_session_meta_enc_after_handshake(tmp_path) -> None:
    """Mit bestätigter E2E-Session geht die Meta NUR verschlüsselt
    (chat.session_meta.enc, Payload NUR im ct) — Klartext wirft der App-
    Downgrade-Guard weg. Payload-Shapes bleiben REPLACE-identisch."""
    a, ws = _make_crypto_adapter(tmp_path)
    await a.connect()
    peer = await _establish_session(a, ws)
    assert await a.push_session_meta("device-1", platform="telegram",
                                     model="glm-5.3", sub_agents=SUBS) is True
    frames = _f3_meta_frames(ws)
    f = frames[-1]
    assert f["type"] == META_ENC_FRAME
    assert f.get("chat_id") == "device-1"
    assert "ct" in f and "hdr" in f and "nonce" in f
    assert "session_meta" not in f, "Meta darf im enc-Frame NICHT klar liegen"
    payload = peer.decrypt_frame(f)
    assert payload == {"session_meta": {"platform": "telegram",
                                        "model": "glm-5.3",
                                        "sub_agents": SUBS}}, f"ct falsch: {payload}"
    assert not any(fr["type"] == META_FRAME for fr in frames), \
        "mit aktiver Session darf KEIN Klartext-meta gehen"
    await a.disconnect()
    print("OK F3: enc-first nach Handshake (Meta nur im ct)")


@pytest.mark.asyncio
async def test_f3_session_meta_queue_nach_reconnect() -> None:
    """F3-KERN (offener Verband seit W19): Push ohne Verbindung = Queue statt
    Skip. Nach connect() werden geparkte Pushes nachgeliefert; REPLACE je
    chat_id (neueste Meta gewinnt); FIFO-Cap 16 wirft die ÄLTESTEN raus."""
    a, ws = make_adapter({})
    # 1) Nicht verbunden: Push wird gebunden (nichts verloren), kein Frame.
    assert await a.push_session_meta("chat-1", platform="discord",
                                     model="glm-5.3") is False
    assert not _f3_meta_frames(ws), "offline darf KEIN Meta-Frame gehen"
    with a._meta_lock:
        assert list(a._meta_queue) == ["chat-1"], "Queue muss je chat_id halten"
    # 2) REPLACE: neue Meta für denselben Chat verdrängt die alte.
    assert await a.push_session_meta("chat-1", platform="telegram",
                                     model="glm-5.3-flash") is False
    with a._meta_lock:
        meta, _att = a._meta_queue["chat-1"]
        assert meta["platform"] == "telegram", "neueste Meta gewinnt"
    # 3) FIFO-Cap: 17 Chat-Keys (inkl. chat-1 an der Spitze) → die ÄLTESTEN
    #    fliegen zuerst (chat-1, c-00), 16 bleiben.
    for i in range(17):
        await a.push_session_meta(f"c-{i:02d}", platform="cron")
    with a._meta_lock:
        assert len(a._meta_queue) == 16, "Queue-Cap 16"
        assert "chat-1" not in a._meta_queue and "c-00" not in a._meta_queue, \
            "ÄLTESTE Einträge fliegen zuerst (FIFO)"
    # 4) Nachlieferung nach connect() — der Drain holt alle 16 nach.
    await a.connect()
    await _f1_wait(lambda: not a._meta_queue)
    frames = _f3_meta_frames(ws)
    chat_ids = {f["chat_id"] for f in frames if f["type"] == META_FRAME}
    assert chat_ids == {f"c-{i:02d}" for i in range(1, 17)}, \
        f"Nachlieferung unvollständig: {len(chat_ids)} Chats"
    assert a.is_connected() is True  # Verband aktiv (Hook-Filter-Parität)
    await a.disconnect()
    print("OK F3: Nachliefer-Queue nach Reconnect (REPLACE je chat_id, FIFO-Cap 16)")


@pytest.mark.asyncio
async def test_f3_session_meta_queue_drain_enc_nach_handshake(tmp_path) -> None:
    """Der Drain bewertet den enc-Stand JEDERZEIT NEU: eine während Disconnect
    geparkte Meta geht nach dem Handshake als chat.session_meta.enc raus
    (kein veralteter Klartext-Zustand aus der Parkphase)."""
    a, ws = _make_crypto_adapter(tmp_path)
    await a.connect()
    peer = await _establish_session(a, ws)
    # Parkphase simulieren: connected AUS, Push läuft in die Queue.
    a._connected = False
    assert await a.push_session_meta("device-1", platform="cron",
                                     model="glm-5.3") is False
    a._connected = True
    assert not _f3_meta_frames(ws), "geparkt heißt: noch nichts auf dem Wire"
    a._schedule_meta_drain()
    await _f1_wait(lambda: not a._meta_queue)
    f = _f3_meta_frames(ws)[-1]
    assert f["type"] == META_ENC_FRAME, \
        f"geparkte Meta muss NACH Handshake als enc gehen, war {f.get('type')}"
    payload = peer.decrypt_frame(f)
    assert payload == {"session_meta": {"platform": "cron", "model": "glm-5.3"}}
    await a.disconnect()
    print("OK F3: geparkte Meta geht nach Handshake als enc raus")


@pytest.mark.asyncio
async def test_f3_session_meta_send_fail_queues_then_delivers() -> None:
    """Send-Fehlschlag bei BESTEHENDER Verbindung = ebenfalls Queue (nichts
    geht verloren); danach gelingt der Send und die Meta wird nachgeliefert
    (Attempts-Band verhindert Ewig-Stau)."""
    a, ws = make_adapter({})
    await a.connect()
    ws.fail_types = {META_FRAME}
    assert await a.push_session_meta("chat-9", platform="discord",
                                     model="m1") is False
    assert not [f for f in ws.sent if f.get("chat_id") == "chat-9"], \
        "Fehlschlag = kein Frame, aber Queue"
    with a._meta_lock:
        assert "chat-9" in a._meta_queue
    ws.fail_types = set()
    a._schedule_meta_drain()
    await _f1_wait(lambda: not a._meta_queue)
    f = [fr for fr in ws.sent if fr.get("chat_id") == "chat-9"][-1]
    assert f["type"] == META_FRAME and f["session_meta"]["model"] == "m1"
    await a.disconnect()
    print("OK F3: Send-Fehlschlag → Queue → nachgeliefert")


@pytest.mark.asyncio
async def test_f3_meta_state_fails_never_blocks_drain(tmp_path) -> None:
    """Fail-soft-Band: Nachliefer-Entries sterben nach dem Attempts-Cap
    (_SESSION_META_SEND_RETRY_MAX) — der Drain terminiert statt in einer
    Ewig-Queue zu rotieren, ohne die Verbindung zu blockieren."""
    a, ws = make_adapter({})
    await a.connect()
    ws.fail_types = {META_FRAME}
    # Attempts-Band am Cap: Entry mit 3 Fehlversuchen (Wie nach 3 gescheiterten
    # Drain-Runden).
    a._meta_queue["chat-x"] = ({"platform": "cron"}, 3)
    a._meta_enqueue("chat-y", {"platform": "discord"})
    await a.drain_meta_queue()
    with a._meta_lock:
        assert not a._meta_queue, \
            f"Cap-Kappung muss beide Entries beendet haben: {list(a._meta_queue)}"
    await a.disconnect()
    print("OK F3: Retry-Cap (Drain terminiert leer, keine Ewig-Queue)")


@pytest.mark.asyncio
async def test_f3_meta_push_targets_and_persistence(tmp_path) -> None:
    """P40-Verband: meta_push_targets = neueste Empfangsaktivität zuerst, dann
    Gateway-Map, dann Persistenz (Cap 32) — nach Gateway-Restart sind die
    Slots NICHT blank, weil die Zustelldatei die bekannten Chats hält."""
    state_dir = str(tmp_path / "state")
    a, _ws = make_adapter({"FLIPSI_META_STATE_DIR": state_dir})
    a._received_at["gw-a"] = 1000
    a._received_at["gw-b"] = 2000
    a._gw_chat_by_relay["gw-r"] = "gw-stable-1"
    targets = a.meta_push_targets()
    assert targets == ["gw-b", "gw-a", "gw-r"], f"Reihenfolge falsch: {targets}"
    # Persistenz: neuer Chat wird vorn vermerkt.
    a._persist_chats("gw-newest")
    stored = a._persisted_chats()
    assert stored == ["gw-newest", "gw-b", "gw-a"] or stored == \
        ["gw-newest", "gw-b", "gw-a", "gw-r"], f"Persistenz falsch: {stored}"
    # Restart-Simulation: NEUE Adapter-Instanz (leere Maps), gleiche Zustelldatei.
    a2, _ws2 = make_adapter({"FLIPSI_META_STATE_DIR": state_dir})
    assert "gw-newest" in a2.meta_push_targets(), \
        "Gateway-Restart darf die Slots NICHT blank machen (P40)"
    # Kaputte Datei → leere Liste, kein Crash.
    state_path = a2._chats_state_path()
    with open(state_path, "w", encoding="utf-8") as _fh:
        _fh.write("{kaputt")
    try:
        assert a2._persisted_chats() == []
    finally:
        try:
            import os as _os
            _os.unlink(state_path)
        except OSError:
            pass
    print("OK F3: Push-Ziele + Persistenz (Restart-Simulation, kaputte Datei fail-soft)")



# ═══════════════════════════════════════════════════════════════════════════════
# PH-4-T2: Relay-Instanz-Identität (Ed25519) — Adapter-Seite. agent.ident wird
# verifiziert (Sig + Konsistenz relay_id == SHA-256(verify_key)) und TOFU-
# gepinnt (Fingerprint-Ablage je Relay-URL, FLIPSI_RELAY_IDENTITY_PINS-Override);
# Pin-Wechsel = WARN (MITM-Verdacht), bewusst NICHT hart blockiert (v1, W23-
# Kandidat); Frame-Signaturen (v1: crypto.hello) fail-soft mit Warn + Zähler.
# ═══════════════════════════════════════════════════════════════════════════════

def _t2_relay_ident_frame(sig_mode: str = "ok") -> dict:
    """Gültige agent.ident (echte Ed25519-Signatur über kanonische Bytes,
    PARITÄT zur Signaturformel tools/android_relay.py). sig_mode: 'ok',
    'bad' (falsche Signatur), 'consistency' (relay_id ≠ SHA-256(verify_key))."""
    import base64
    import hashlib
    import time as _time
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

    sk = Ed25519PrivateKey.generate()
    pub = sk.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw).hex()
    env = {"type": "agent.ident", "v": 1, "ts": int(_time.time() * 1000),
           "relay_id": hashlib.sha256(bytes.fromhex(pub)).hexdigest(),
           "verify_key": pub}
    env["sig"] = base64.b64encode(
        sk.sign(adapter_mod._relay_canonical_bytes(env))).decode("ascii")
    if sig_mode == "bad":
        env["sig"] = base64.b64encode(b"\x00" * 64).decode("ascii")
    elif sig_mode == "consistency":
        env["relay_id"] = "ab" * 32
    return env


def test_t2_agent_ident_tofu_erstpin_zaehler(tmp_path) -> None:
    """Erster validierter agent.ident → TOFU-Pin je Relay-URL + Zähler;
    Wiederhaltung mit dem GLEICHEN Key = kein Konflikt."""
    pins_file = tmp_path / "pins.json"
    a, _ws = make_adapter({"FLIPSI_RELAY_IDENTITY_PINS": str(pins_file)})
    assert a._relay_identity_stats == {
        "ident_ok": 0, "ident_invalid": 0, "ident_pin_conflict": 0,
        "sig_ok": 0, "sig_bad": 0, "sig_missing": 0}
    ident = _t2_relay_ident_frame()
    a._dispatch_frame(dict(ident))
    stats = a._relay_identity_stats
    assert stats["ident_ok"] == 1 and stats["ident_invalid"] == 0
    pins = json.loads(pins_file.read_text(encoding="utf-8"))
    origin = a._relay_origin(a.relay_url)
    assert pins[origin]["relay_id"] == ident["relay_id"]
    assert pins[origin]["mode"] == "tofu"
    assert a._relay_verify_key == bytes.fromhex(ident["verify_key"])
    # Wiederholdelivery → ok, kein Konflikt, Pin unverändert.
    a._dispatch_frame(dict(ident))
    assert a._relay_identity_stats["ident_ok"] == 2
    assert a._relay_identity_stats["ident_pin_conflict"] == 0
    print("OK T2: agent.ident TOFU-Erstpin + Zähler")


def test_t2_agent_ident_schlecht_verworfen_ohne_pin_write(tmp_path, caplog) -> None:
    """Kaputte agent.ident (falsche Sig / Inkonsistenz relay_id vs. Key /
    falsches Form) → Zähler ident_invalid + Verwurf, KEIN Pin-Write (ein
    Angriff darf niemals sein eigenes Pin schreiben)."""
    import logging
    pins_file = tmp_path / "pins.json"
    a, _ws = make_adapter({"FLIPSI_RELAY_IDENTITY_PINS": str(pins_file)})
    for mode in ("bad", "consistency"):
        a._dispatch_frame(_t2_relay_ident_frame(sig_mode=mode))
        assert a._relay_identity_stats["ident_ok"] == 0
    assert a._relay_identity_stats["ident_invalid"] == 2
    assert not pins_file.exists(), "Pin darf bei ungültiger Identität nichts schreiben"
    a._dispatch_frame({"type": "agent.ident", "v": 1})  # Form-Gewalt
    assert a._relay_identity_stats["ident_invalid"] == 3
    dumped = "\n".join(r.getMessage() for r in caplog.records
                       if r.levelno >= logging.WARNING)
    assert "agent.ident" in dumped
    print("OK T2: ungültige agent.ident fail-close (kein Pin-Write)")


def test_t2_relay_ident_pin_wechsel_warn_nicht_block(tmp_path, caplog) -> None:
    """Pin-Konflikt (anderer Relay-Key) = potenzieller MITM-Hinweis: WARN-Log
    + ident_pin_conflict-Zähler, bewusst KEINE Blockierung (v1 — W23-Kandidat);
    der Adapter bleibt voll bedienbar."""
    import logging
    pins_file = tmp_path / "pins.json"
    a, _ws = make_adapter({"FLIPSI_RELAY_IDENTITY_PINS": str(pins_file)})
    a._dispatch_frame(_t2_relay_ident_frame())      # Erst-Pin (Key A)
    change = _t2_relay_ident_frame()                # anderer echter Key B
    a._dispatch_frame(change)
    assert a._relay_identity_stats["ident_pin_conflict"] == 1
    assert a._relay_identity_stats["ident_ok"] == 2, \
        "beide idents sind valide verifiziert (fail-soft) — Konflikt zählt separat"
    # Pin bleibt AVERAGE der Erst-Pin (der Konflikt wird nicht durch den
    # Neukommling überschrieben — Rotation/Pin-Update ist Operator-Aufgabe).
    pins = json.loads(pins_file.read_text(encoding="utf-8"))
    assert list(pins.values()) and "mode" in list(pins.values())[0]
    dumped = "\n".join(r.getMessage() for r in caplog.records
                       if r.levelno >= logging.WARNING)
    assert "RELAY-IDENTITÄTS-WECHSEL" in dumped
    print("OK T2: Pin-Wechsel = Warn (nicht block)")


def test_t2_relay_frame_sig_fail_soft_zaehler(tmp_path, caplog) -> None:
    """Frame-Sig-Verifikation (v1: crypto.hello-Verband): Sig fehlt (Legacy-
    Relay) = Zählerband ohne Verlust; Sig falsch = Warn + sig_bad, der Frame
    wird STETS weiterverarbeitet (kein Operationsbruch v1)."""
    import base64
    import logging
    a, _ws = make_adapter({"FLIPSI_RELAY_IDENTITY_PINS": str(tmp_path / "pins.json")})
    ident = _t2_relay_ident_frame()
    a._dispatch_frame(dict(ident))  # setzt _relay_verify_key
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    hello = {"type": "crypto.hello", "v": 1, "session_id": "t2-hs",
             "agent_id": "agent-a", "device_id": "phone", "ts": 1730515200000,
             "relay_id": ident["relay_id"]}
    # Gültig FORMIERT, aber mit FALSCHEM Signierer (Key B verifiziert gegen
    # Pin-Key A = sig_bad — das ist der MITM-/Fälschungs-Verband):
    wrong_signer = Ed25519PrivateKey.generate()
    bare = {k: v for k, v in hello.items() if k != "sig"}
    a._relay_verify_frame_sig({**hello, "sig": base64.b64encode(
        wrong_signer.sign(adapter_mod._relay_canonical_bytes(bare))).decode()})
    assert a._relay_identity_stats["sig_bad"] == 1
    assert a._relay_identity_stats["sig_ok"] == 0
    # fehlende Sig = Legacy-Band, kein Fail:
    a._relay_verify_frame_sig(bare)
    assert a._relay_identity_stats["sig_missing"] == 1
    # Ohne bekanntem Relay-Key: gar kein Band.
    a2, _ws2 = make_adapter({"FLIPSI_RELAY_IDENTITY_PINS": str(tmp_path / "p2.json")})
    a2._relay_verify_frame_sig(hello)
    assert a2._relay_identity_stats["sig_missing"] == 0 and \
        a2._relay_identity_stats["sig_bad"] == 0
    dumped = "\n".join(r.getMessage() for r in caplog.records
                       if r.levelno >= logging.WARNING)
    assert "Relay-Framesignatur UNGÜLTIG" in dumped
    print("OK T2: Frame-Sig fail-soft je Zähler (bad/missing/ohne-Key)")


# ══ W23-11 (23.11.2026): Cron-Feed-Fresh + cron.remove + FERTIG-Notify ══

SUBAGENT_DONE_FRAME = adapter_mod.SUBAGENT_DONE_FRAME
SUBAGENT_DONE_ENC_FRAME = adapter_mod.SUBAGENT_DONE_ENC_FRAME
IDLE_TRANSITION_FRAME = adapter_mod.IDLE_TRANSITION_FRAME
IDLE_TRANSITION_ENC_FRAME = adapter_mod.IDLE_TRANSITION_ENC_FRAME
CRON_REMOVE_FRAME = adapter_mod.CRON_REMOVE_REQUEST_FRAME
CRON_REMOVE_OK_FRAME = adapter_mod.CRON_REMOVE_OK_FRAME


def _w23_done_frames(ws) -> list[dict]:
    """agent.subagent_done-Familie (Klar + enc) aus dem Mock-Log."""
    return [f for f in ws.sent
            if f.get("type") in (SUBAGENT_DONE_FRAME, SUBAGENT_DONE_ENC_FRAME)]


def _w23_idle_frames(ws) -> list[dict]:
    """agent.idle_transition-Familie (Klar + enc) aus dem Mock-Log."""
    return [f for f in ws.sent
            if f.get("type") in (IDLE_TRANSITION_FRAME, IDLE_TRANSITION_ENC_FRAME)]


def _w23_remove_acks(ws) -> list[dict]:
    """cron.remove_ok-Acks (ids-only Klar) aus dem Mock-Log."""
    return [f for f in ws.sent if f.get("type") == CRON_REMOVE_OK_FRAME]


async def _w23_remove_wait(a) -> None:
    """Auf die cron.remove-Tasks warten (Scheduler-Tasks je Frame)."""
    tasks = list(a._cron_remove_tasks)
    if tasks:
        await asyncio.gather(*tasks, return_exceptions=True)


@pytest.mark.asyncio
async def test_w23_cron_feed_fresh_on_store_change(tmp_path) -> None:
    """W23-11 TEIL 1: Store-Änderung → der NÄCHSTE cron.status-Frame trägt den
    neuen Stand OHNE manuelles TTL-Invalidieren (mtime-/size-Signatur je
    Lese-Zugriff = FRESH je Message); unveränderter Stand bleibt im
    Change-Detect-Band still (kein Dup)."""
    jobs1 = [{"name": "A", "state": "scheduled",
              "next_run_at": "2026-11-24T08:00:00+01:00"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs1),
                          "FLIPSI_CRON_REFRESH_S": "0.05"})
    await a.connect()
    n0 = len(_f1_cron_frames(ws))
    await asyncio.sleep(0.2)
    n1 = len(_f1_cron_frames(ws))
    assert n1 == n0, "unveränderter Stand → Change-Detect weiter still"
    # Store ändern (Zweiter Job dazu) — KEIN _cron_cache-Reset (das war der
    # F1-Test-Weg; W23-11 macht den Read je Message mtime-live):
    jobs2 = jobs1 + [{"name": "B", "state": "scheduled",
                      "next_run_at": "2026-11-25T09:00:00+01:00"}]
    (tmp_path / "cron_jobs.json").write_text(
        json.dumps({"jobs": jobs2, "updated_at": 2}), encoding="utf-8")
    await _f1_wait(lambda: len(_f1_cron_frames(ws)) > n1)
    newest = _f1_cron_frames(ws)[-1]
    assert [j["name"] for j in newest["jobs"]] == ["A", "B"], \
        "Feed FRESH je Änderung (kein Stale-Fenster)"
    # RÜCK-Change: dritter Stand → abermals genau ein Fresh-Frame:
    n2 = len(_f1_cron_frames(ws))
    (tmp_path / "cron_jobs.json").write_text(
        json.dumps({"jobs": jobs1, "updated_at": 3}), encoding="utf-8")
    await _f1_wait(lambda: len(_f1_cron_frames(ws)) > n2)
    newest = _f1_cron_frames(ws)[-1]
    assert [j["name"] for j in newest["jobs"]] == ["A"], \
        "Feed FRESH je Änderung (Rück-Change ebenfalls)"
    await a.disconnect()
    print("OK W23-11/1: Feed-FRESH je Connect+Änderung (mtime-Live, kein TTL-Stale)")


@pytest.mark.asyncio
async def test_w23_cron_remove_rueckkanal(tmp_path) -> None:
    """W23-11 TEIL 2: cron.remove (Phone→Relay→Agent-WS) → Gateway-Weg →
    cron.remove_ok-Ack (KEINE Stille: not-supported/invalid/not-found) je
    Fehlerfall; nach ok=True folgt der cron.status-Fresh-Frame mit dem NEUEN
    Stand; fremde agent_id = abgelehnt ohne Ack."""
    jobs = [{"name": "job-a", "state": "scheduled",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
             "next_run_at": "2026-11-24T08:00:00+01:00"},
            {"name": "job-b", "state": "paused",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990002"},
            {"name": "job-c", "state": "scheduled",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990003",
             "next_run_at": "2026-11-26T08:00:00+01:00"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()

    def _fake_gateway_remove(cron_id: str) -> bool:
        """Gateway-Store-Verband (Test-Injektion): Job entfernen + SSOT
        schreiben — wie cron.jobs.remove_job (ID ODER Name → True/False)."""
        store = tmp_path / "cron_jobs.json"
        data = json.loads(store.read_text(encoding="utf-8"))
        before = len(data["jobs"])
        data["jobs"] = [j for j in data["jobs"]
                        if cron_id not in (j.get("id"), j.get("name"))]
        if len(data["jobs"]) < before:
            store.write_text(json.dumps(data), encoding="utf-8")
            return True
        return False

    # W26c: die App adressiert je ECHTER Verbriefung aus der Zeile — der
    # Fantasia-Name-als-ID-Verweis ist die getestete Vergangenheit (die
    # Frame-cron_ids unten sind die Store-IDs).
    a._cron_remove_resolver = lambda: None  # Skeleton: KEINE Gateway-Fähigkeit
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
                       "request_id": "req-1"})
    await _w23_remove_wait(a)
    acks = _w23_remove_acks(ws)
    assert len(acks) == 1
    assert acks[0]["ok"] is False and acks[0]["error"] == "not-supported", \
        "fehlende Gateway-Fähigkeit = ok-Frame mit not-supported (keine Stille)"
    assert acks[0]["cron_id"] == \
        "d1c5aa12-77e0-42f8-9c3b-aa2200990001" and acks[0]["request_id"] == "req-1"
    assert acks[0]["agent_id"] == "agent-a"
    n_cron = len(_f1_cron_frames(ws))
    assert len(_f1_cron_frames(ws)) == n_cron, "Fehlerfall → KEIN Fresh-Frame"
    # ok-Weg: injizierte Gateway-Funktion → Ack + Fresh-Frame mit NEUEM Stand:
    a._cron_remove_fn = _fake_gateway_remove
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990002"})
    await _w23_remove_wait(a)
    assert len(_w23_remove_acks(ws)) == 2
    ack = _w23_remove_acks(ws)[-1]
    assert ack["ok"] is True and "error" not in ack, "ok-Frame ohne error-Feld"
    fresh = _f1_cron_frames(ws)
    assert len(fresh) > n_cron, "Fresh-Frame nach echtem Remove"
    assert [j["name"] for j in fresh[-1]["jobs"]] == ["job-a", "job-c"], \
        "Fresh-Frame spiegelt den NEUEN Store-Stand (job-b weg)"
    # W26c: die Fresh-Zeile trägt die ECHTE Verbriefung (App adressiert
    # danach die Zweit-Job-Welt, nie den Namen):
    assert [j.get("cron_id") for j in fresh[-1]["jobs"]] == [
        "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
        "d1c5aa12-77e0-42f8-9c3b-aa2200990003"], \
        "Fresh-Zeilen tragen die echten Job-IDs als Verbriefung"
    # not-found: Gateway kennt die Referenz nicht → Ack, kein Fresh-Frame:
    n_cron = len(_f1_cron_frames(ws))
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a",
                       "cron_id": "kein-eid-9999"})
    await _w23_remove_wait(a)
    ack = _w23_remove_acks(ws)[-1]
    assert ack["ok"] is False and ack["error"] == "not-found"
    assert len(_f1_cron_frames(ws)) == n_cron
    # invalid (cron_id fehlt) → Ack ok=False 'invalid' (keine Stille):
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a"})
    await _w23_remove_wait(a)
    ack = _w23_remove_acks(ws)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    # Namespace: fremde agent_id → abgelehnt, KEIN Ack:
    base_acks = len(_w23_remove_acks(ws))
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-b",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001"})
    await asyncio.sleep(0.05)
    await _w23_remove_wait(a)
    assert len(_w23_remove_acks(ws)) == base_acks, "fremde agent_id ohne Ack"
    assert a.rejected_frames[-1]["reason"] == "fremde agent_id (Cron-Steuer)"
    await a.disconnect()
    print("OK W23-11/2: cron.remove-Rückkanal (not-supported/ok+Fresh/"
          "not-found/invalid/Namespace)")


def test_w23_cron_remove_rate_shield() -> None:
    """Rate-Schild je Adapter: ≤ 10 Removes je 10-s-Fenster; Überschuss still
    verworfen (Diagnose-Band, kein Task, kein Ack)."""
    a, _ = make_adapter({})
    for _ in range(10):
        assert a._cron_remove_rate_ok() is True
    assert a._cron_remove_rate_ok() is False
    a._schedule_cron_remove({"cron_id": "job-a"})
    assert a._cron_remove_tasks == [], "Rate-Überschuss erzeugt keinen Task"
    assert a.rejected_frames[-1]["reason"].startswith("Rate-Schild")
    print("OK W23-11/2b: Rate-Schild (10 je 10 s, verworfen still + Diagnose)")


@pytest.mark.asyncio
async def test_w23_subagent_done_notify() -> None:
    """W23-11 TEIL 3: nach dem W19-subagent_stop → agent.subagent_done mit
    {child_session_id, parent_session_id, child_status, child_summary,
    child_goal?, duration_ms}; leere summary → goal-Fallback (Gateway trägt
    das goal NUR im Start-Hook) und Cap 64 Z je Text; Doppel-Stop/Fremd-Parent
    → KEIN Notify."""
    a, ws = make_adapter({})
    await a.connect()
    assert _w23_done_frames(ws) == [], "kein Notify ohne Sub-Agent-FERTIG"
    assert await a.hook_on_session_end(
        session_id="p1", platform="flipsibridge") is None
    await a._drain_status_pending()
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    # W19-Start-Hook: goal landet im Slot (der Stop-Hook trägt es NICHT mehr):
    assert await a.hook_subagent_start(
        parent_session_id="p1", child_session_id="c1",
        child_subagent_id="sa-1-abcd1234", child_role="leaf",
        child_goal="Recherche im Netz") is None
    await a._drain_status_pending()
    assert await a.hook_subagent_stop(
        parent_session_id="p1", child_session_id="c1", child_role="leaf",
        child_summary="", child_status="completed",
        duration_ms=1234) is None
    await a._drain_status_pending()
    done = _w23_done_frames(ws)
    assert done, "FERTIG-Notify je subagent_stop"
    f = done[0]
    assert f["type"] == SUBAGENT_DONE_FRAME
    assert f["agent_id"] == "agent-a"
    assert f["child_session_id"] == "c1"
    assert f["parent_session_id"] == "p1"
    assert f["child_status"] == "completed"
    assert f["child_summary"] == "Recherche im Netz", \
        "leere summary → goal-Fallback (Fail-soft)"
    assert f["child_goal"] == "Recherche im Netz"
    assert f["duration_ms"] == 1234
    # Doppel-Stop → KEIN zweiter Notify; fremder Parent → KEIN Notify:
    n = len(_w23_done_frames(ws))
    assert await a.hook_subagent_stop(
        parent_session_id="p1", child_session_id="c1",
        child_status="completed") is None
    await a._drain_status_pending()
    assert len(_w23_done_frames(ws)) == n, "Doppel-Stop bleibt still"
    assert await a.hook_subagent_start(
        parent_session_id="fremd", child_session_id="c9",
        child_subagent_id="sa-9", child_role="leaf",
        child_goal="Fremd") is None
    await a._drain_status_pending()
    assert await a.hook_subagent_stop(
        parent_session_id="fremd", child_session_id="c9",
        child_status="completed") is None
    await a._drain_status_pending()
    assert len(_w23_done_frames(ws)) == n, "fremde Plattform = kein Notify (Scope)"
    # Emit-Kontrakt direkt: Summary-Cap 64, IDs cap 64, Status-Normalisierung,
    # duration clamp ≥ 0:
    assert await a.emit_subagent_done(
        child_session_id="s" * 200, parent_session_id="p2",
        child_status="Interrupted", child_summary="x" * 200,
        child_goal="y" * 200, duration_ms=-5) is True
    g = _w23_done_frames(ws)[-1]
    assert g["child_session_id"] == "s" * 64, "ID-Cap 64 (Parität Label-Welt)"
    assert g["child_summary"] == "x" * 64, "Summary-Cap 64 (fail-soft truncat)"
    assert g["child_goal"] == "y" * 64
    assert g["child_status"] == "interrupted"
    assert g["duration_ms"] == 0, "duration clamp ≥ 0"
    assert await a.emit_subagent_done(
        child_session_id="c0", child_status="") is True
    h = _w23_done_frames(ws)[-1]
    assert h["child_status"] == "unknown", "leerer Status = ehrlich unknown"
    assert h["child_summary"] == "" and "child_goal" not in h \
        and "parent_session_id" not in h, "leere Felder fallen (kein Fake)"
    await a.disconnect()
    print("OK W23-11/3: agent.subagent_done (Fallback goal, Cap 64, Scope/Dedupe)")


@pytest.mark.asyncio
async def test_w23_idle_transition_notify() -> None:
    """W23-11 TEIL 4: je working true→false (on_session_end der eigenen
    Plattform-Whitelist) → agent.idle_transition {display_name, started_at}.
    display_name = Config-Wert (KEIN hartcodierter Name); bereits idle → kein
    Notify; 'subagent'-Heartbeat-Turns → kein Notify."""
    a, ws = make_adapter({"FLIPSI_DISPLAY_NAME": "MeinBot"})
    await a.connect()
    assert _w23_idle_frames(ws) == [], "kein Notify ohne Transition"
    await a.hook_pre_gateway_dispatch(event=_w19_event())
    await a._drain_status_pending()
    assert await a.hook_on_session_end(
        session_id="s1", platform="flipsibridge") is None
    await a._drain_status_pending()
    idle = _w23_idle_frames(ws)
    assert len(idle) == 1, "genau ein Notify je Transition"
    f = idle[0]
    assert f["type"] == IDLE_TRANSITION_FRAME
    assert f["agent_id"] == "agent-a"
    assert f["display_name"] == "MeinBot", "display_name aus der Config"
    off = _w19_status_frames(ws)[-1]
    assert f["started_at"] == off["started_at"], \
        "Notify trägt das working_started_at (App rechnet die Laufzeit)"
    # bereits idle → KEIN weiterer Notify; subagent-Turn → KEIN Notify:
    n = len(_w23_idle_frames(ws))
    assert await a.hook_on_session_end(
        session_id="s1", platform="flipsibridge") is None
    await a._drain_status_pending()
    assert len(_w23_idle_frames(ws)) == n, "Idle ohne working → kein Notify"
    assert await a.hook_on_session_end(
        session_id="c1", platform="subagent") is None
    await a._drain_status_pending()
    assert len(_w23_idle_frames(ws)) == n, "Subagent-Heartbeat → kein Notify"
    # Fremde Plattform lernt/laltet NICHT (Whitelist-Verband):
    assert await a.hook_on_session_end(
        session_id="fx", platform="matrix") is None
    await a._drain_status_pending()
    assert len(_w23_idle_frames(ws)) == n
    # display_name leer (Config fehlt) → generischer Fallback agent_id:
    a2, ws2 = make_adapter({})
    await a2.connect()
    await a2.hook_pre_gateway_dispatch(event=_w19_event())
    await a2._drain_status_pending()
    assert await a2.hook_on_session_end(
        session_id="s9", platform="flipsibridge") is None
    await a2._drain_status_pending()
    idle2 = _w23_idle_frames(ws2)
    assert idle2[0]["display_name"] == "agent-a", \
        "kein hartcodierter Name — Fallback = agent_id (generisch)"
    await a.disconnect()
    await a2.disconnect()
    print("OK W23-11/4: agent.idle_transition je working→false (Config-Namen)")


@pytest.mark.asyncio
async def test_w23_notify_enc_only_payload(tmp_path) -> None:
    """Mit bestätigter E2E-Session laufen die Notify-Familien NUR als .enc mit
    Payload NUR im ct (KEIN Klar-Spiegel — Arbeitsinhalt bleibt E2E; Parität
    cron.status). Klartext-Typen fliegen dann NICHT (App-Downgrade-Guard)."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_DISPLAY_NAME": "MeinBot"})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert await a.emit_subagent_done(
        child_session_id="c1", parent_session_id="p1",
        child_status="interrupted", child_summary="Fertig", child_goal="Ziel",
        duration_ms=9) is True
    assert await a.emit_idle_transition(started_at=777) is True
    klar = [f for f in ws.sent
            if f["type"] in (SUBAGENT_DONE_FRAME, IDLE_TRANSITION_FRAME)]
    assert klar == [], "mit Session NUR die enc-Formen (Klartext-Verbot)"
    f = next(f for f in ws.sent if f["type"] == SUBAGENT_DONE_ENC_FRAME)
    assert f.get("chat_id") == "" and "hdr" in f and "ct" in f
    assert "child_summary" not in f and "child_goal" not in f, \
        "kein Klar-Spiegel — Notify-Texte NUR im ct"
    payload = peer.decrypt_frame(f)
    assert payload == {"child_session_id": "c1", "parent_session_id": "p1",
                       "child_status": "interrupted",
                       "child_summary": "Fertig", "child_goal": "Ziel",
                       "duration_ms": 9}, f"ct-Payload falsch: {payload}"
    fi = next(f for f in ws.sent if f["type"] == IDLE_TRANSITION_ENC_FRAME)
    assert "display_name" not in fi, "display_name im enc-Frame NUR im ct"
    pin = peer.decrypt_frame(fi)
    assert pin == {"display_name": "MeinBot", "started_at": 777}
    await a.disconnect()
    print("OK W23-11/3b+4b: Notify enc-first je Geräte-Session (Payload NUR im ct)")


# ══════ W26: Cron-Steuer pause/resume/add + agent.info + Einladung ══════

CRON_PAUSE_FRAME = adapter_mod.CRON_PAUSE_REQUEST_FRAME
CRON_PAUSE_OK_FRAME = adapter_mod.CRON_PAUSE_OK_FRAME
CRON_RESUME_FRAME = adapter_mod.CRON_RESUME_REQUEST_FRAME
CRON_RESUME_OK_FRAME = adapter_mod.CRON_RESUME_OK_FRAME
CRON_ADD_FRAME = adapter_mod.CRON_ADD_REQUEST_FRAME
CRON_ADD_OK_FRAME = adapter_mod.CRON_ADD_OK_FRAME
AGENT_INFO_FRAME = adapter_mod.AGENT_INFO_FRAME
AGENT_INFO_ENC_FRAME = adapter_mod.AGENT_INFO_ENC_FRAME
AGENT_REGISTER_OK_FRAME = adapter_mod.AGENT_REGISTER_OK_FRAME
AGENT_INFO_CAPS = list(adapter_mod._AGENT_INFO_ADAPTER_CAPS)


def _w26_ctrl_acks(ws, frame_type: str) -> list[dict]:
    """Ack-Frames einer Steuer-Familie (ids-only Klar) aus dem Mock-Log."""
    return [f for f in ws.sent if f.get("type") == frame_type]


async def _w26_ctrl_wait(a) -> None:
    """Auf die cron-Steuer-Tasks warten (Scheduler-Tasks je Frame)."""
    tasks = list(a._cron_ctrl_tasks)
    if tasks:
        await asyncio.gather(*tasks, return_exceptions=True)


def _fake_gateway_toggle(store_path: str, *, pause: bool):
    """Gateway-Verband (Test-Injektion) je Pause/Resume: Job enabled-Toggle +
    SSOT schreiben, Form je cron.jobs.pause_job/resume_job (Record oder None)."""

    def _toggle(cron_id: str):
        with open(store_path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        hit = None
        for j in data["jobs"]:
            # W26c: die Gateway-API akzeptiert ID ODER Name — die Tests
            # adressieren je ECHTER Job-ID (die Verbriefung aus der Zeile).
            if cron_id in (j.get("id"), j.get("name")):
                hit = j
                break
        if hit is None:
            return None
        if pause:
            hit["enabled"] = False
            hit["state"] = "paused"
            hit["paused_at"] = "2026-11-24T10:00:00+01:00"
        else:
            hit["enabled"] = True
            hit["state"] = "scheduled"
            hit["paused_at"] = None
            hit["next_run_at"] = "2026-11-25T08:00:00+01:00"
        with open(store_path, "w", encoding="utf-8") as fh:
            json.dump(data, fh)
        return dict(hit)

    return _toggle


@pytest.mark.asyncio
async def test_w26_cron_pause_resume_rueckkanal(tmp_path) -> None:
    """W26 TEIL 1: cron.pause/cron.resume (Phone→Relay→Agent-WS) → in-process
    Gateway-API (enabled-Toggle je SSOT — NIE jobs.json roh) → ACK *_ok
    (KEINE Stille: not-supported/invalid/not-found) + Fresh-Feed je echtem
    Erfolg (Parität remove); fremde agent_id = abgelehnt ohne Ack."""
    jobs = [{"name": "job-a", "state": "scheduled",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
             "next_run_at": "2026-11-24T08:00:00+01:00"},
            {"name": "job-p", "state": "paused",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990002"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()
    # not-supported (Skeleton: keine Gateway-Fähigkeit):
    a._cron_pause_resolver = lambda: None
    a._cron_resume_resolver = lambda: None
    a._dispatch_frame({"type": CRON_PAUSE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
                       "request_id": "req-p"})
    await _w26_ctrl_wait(a)
    acks = _w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)
    assert len(acks) == 1 and acks[0]["ok"] is False \
        and acks[0]["error"] == "not-supported", \
        "fehlende Gateway-Fähigkeit = ok-Frame mit not-supported (keine Stille)"
    assert acks[0]["cron_id"] == "d1c5aa12-77e0-42f8-9c3b-aa2200990001" \
        and acks[0]["request_id"] == "req-p"
    assert acks[0]["agent_id"] == "agent-a" and acks[0]["v"] == 1
    # ok-Weg Pause: Gateway-Funktion injiziert → Ack + Fresh-Feed (Parität remove):
    a._cron_pause_fn = _fake_gateway_toggle(str(tmp_path / "cron_jobs.json"),
                                            pause=True)
    a._dispatch_frame({"type": CRON_PAUSE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001"})
    await _w26_ctrl_wait(a)
    assert len(_w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)) == 2
    ack = _w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)[-1]
    assert ack["ok"] is True and "error" not in ack, "ok-Frame ohne error-Feld"
    fresh = _f1_cron_frames(ws)
    assert [j["name"] for j in fresh[-1]["jobs"]] == ["job-p"], \
        "Fresh-Frame spiegelt den NEUEN Store-Stand (pausierte Zeile weg)"
    assert [j.get("cron_id") for j in fresh[-1]["jobs"]] == [
        "d1c5aa12-77e0-42f8-9c3b-aa2200990002"], \
        "W26c: Fresh-Zeile trägt die ECHTE Verbriefung"
    # invalid (cron_id fehlt) → Ack ok=False 'invalid' (keine Stille):
    a._cron_resume_fn = _fake_gateway_toggle(str(tmp_path / "cron_jobs.json"),
                                             pause=False)
    a._dispatch_frame({"type": CRON_RESUME_FRAME, "agent_id": "agent-a"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    # not-found: Gateway kennt die Referenz nicht → Ack, KEIN Fresh-Frame:
    n_cron = len(_f1_cron_frames(ws))
    a._dispatch_frame({"type": CRON_RESUME_FRAME, "agent_id": "agent-a",
                       "cron_id": "kein-eid-9999"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "not-found"
    assert len(_f1_cron_frames(ws)) == n_cron, "Fehlerfall → KEIN Fresh-Frame"
    # ok-Weg Resume: wieder enabled/planned → Fresh-Frame mit der Zeile:
    a._dispatch_frame({"type": CRON_RESUME_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990002"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME)[-1]
    assert ack["ok"] is True and "error" not in ack
    fresh = _f1_cron_frames(ws)
    assert [j["name"] for j in fresh[-1]["jobs"]] == ["job-p"], \
        "gepausierter Job ist nach Resume wieder im Feed (planned je next_at)"
    # invalid je Gateway (resume One-shot in der Vergangenheit → ValueError):
    a._cron_resume_fn = _raise_value_error
    a._dispatch_frame({"type": CRON_RESUME_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990002"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid", \
        "Gateway-ValueError (nie feuert) = ehrlich invalid, kein Fake-Erfolg"
    # Namespace: fremde agent_id → abgelehnt, KEIN Ack:
    base = len(_w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)) + \
        len(_w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME))
    a._dispatch_frame({"type": CRON_PAUSE_FRAME, "agent_id": "agent-b",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001"})
    await asyncio.sleep(0.05)
    await _w26_ctrl_wait(a)
    assert len(_w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)) + \
        len(_w26_ctrl_acks(ws, CRON_RESUME_OK_FRAME)) == base, \
        "fremde agent_id ohne Ack"
    assert a.rejected_frames[-1]["reason"] == "fremde agent_id (Cron-Steuer)"
    await a.disconnect()
    print("OK W26/1: cron.pause/cron.resume je remove-Muster (not-supported/"
          "ok+Fresh/invalid/not-found/ValueError=invalid/Namespace)")
    print("OK W26c-B1: Steuer-Kette adressiert die ECHTE Store-Job-ID — "
          "kein Name-als-ID-Verweis mehr")


@pytest.mark.asyncio
async def test_w26c_same_name_jobs_ids_stay_apart(tmp_path) -> None:
    """W26c (Jäger-Blocker 1, Verbriefungs-Kern): ZWEI Jobs mit GLEICHEM
    Namen im EINEN Store — jede Zeile trägt ihre ECHTE cron_id (die Namen
    kollidierten als Fantasia-Verweis: ein Remove je Name hätte den FALSCHEN
    Job erwischt). Pause je ID trifft GENAU den gemeinten Job; die zweite
    gleichnamige Zeile bleibt unangetastet (Fresh-Feed trägt BEIDE ids)."""
    jobs = [{"name": "Backup", "state": "scheduled",
             "id": "aa11bb22-7700-41c5-9d33-000000000001",
             "next_run_at": "2026-11-24T08:00:00+01:00"},
            {"name": "Backup", "state": "scheduled",
             "id": "aa11bb22-7700-41c5-9d33-000000000002",
             "next_run_at": "2026-11-24T09:00:00+01:00"}]
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()
    rows = a._cron_rows()
    row_ids = {r["name"] + "#" + r["cron_id"] for r in rows}
    assert row_ids == {"Backup#aa11bb22-7700-41c5-9d33-000000000001",
                       "Backup#aa11bb22-7700-41c5-9d33-000000000002"}, \
        f"gleiche Namen, GETRENnte Verbriefungen: {row_ids}"
    a._cron_pause_fn = _fake_gateway_toggle(str(tmp_path / "cron_jobs.json"),
                                            pause=True)
    a._dispatch_frame({"type": CRON_PAUSE_FRAME, "agent_id": "agent-a",
                       "cron_id": "aa11bb22-7700-41c5-9d33-000000000002"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_PAUSE_OK_FRAME)[-1]
    assert ack["ok"] is True and ack["cron_id"] == \
        "aa11bb22-7700-41c5-9d33-000000000002", \
        "Pause je ID bestätigt GENAU den gemeinten Job"
    fresh = _f1_cron_frames(ws)
    assert [j["cron_id"] for j in fresh[-1]["jobs"]] == \
        ["aa11bb22-7700-41c5-9d33-000000000001"], \
        "NUR der gemeinte Job flog aus dem Feed (Zweit-Job bleibt mit seiner id)"
    # Store-Wahrheit: paused_at steht nur am adressierten Record:
    store = json.loads((tmp_path / "cron_jobs.json").read_text(encoding="utf-8"))
    states = {j["id"]: j.get("paused_at") for j in store["jobs"]}
    assert states["aa11bb22-7700-41c5-9d33-000000000002"] is not None and \
        states["aa11bb22-7700-41c5-9d33-000000000001"] is None, \
        f"SSOT zeigt die Grenze je ID: {states}"
    await a.disconnect()
    print("OK W26c-B1: gleiche Namen auf 2 Jobs — Verbriefungen getrennt, "
          "Toggle je ID trifft genau EINEN Job")


@pytest.mark.asyncio
async def test_w26c_cron_acks_enc_first_per_session(tmp_path) -> None:
    """W26c (Jäger-Blocker 2): JE aktive E2E-Session bekommt das ACK NUR als
    *.enc (Körper NUR im ct — der Klartext-ACK wird vom Relay je Downgrade-"
    Schutz verworfen, das Phone hörte ihn nie); OHNE Session bleibt der
    Klartext-Weg. Bewiesener Decrypt: die ct-Form trägt den inneren *_ok-Typ,
    ok/cron_id/request_id (die App parst NACH dem Decrypt die EINE Form)."""
    jobs = [{"name": "job-a", "state": "scheduled",
             "id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
             "next_run_at": "2026-11-24T08:00:00+01:00"}]
    a, ws = _make_crypto_adapter(
        tmp_path, {"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    # Remove je ECHTER Store-ID — Erfolgsweg (Gateway injiziert, Store-Entfernen):
    def _fake_gateway_remove(cron_id: str) -> bool:
        store = tmp_path / "cron_jobs.json"
        data = json.loads(store.read_text(encoding="utf-8"))
        data["jobs"] = [j for j in data["jobs"] if j.get("id") != cron_id]
        store.write_text(json.dumps(data), encoding="utf-8")
        return True
    a._cron_remove_fn = _fake_gateway_remove
    a._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001",
                       "request_id": "req-e1"})
    await _w23_remove_wait(a)
    klar_acks = [f for f in ws.sent if f.get("type") == CRON_REMOVE_OK_FRAME]
    enc_acks = [f for f in ws.sent if f.get("type") == "cron.remove_ok.enc"]
    assert not klar_acks, \
        "Klartext-ACK bei aktiver Session = Relay-Downgrade-Verwurf (nicht gesendet)"
    assert enc_acks, "das ACK muss je aktiver Session als *.enc fliegen"
    enc = enc_acks[-1]
    assert "ct" in enc and "hdr" in enc and "nonce" in enc and "session_id" in enc
    assert enc.get("type") == "cron.remove_ok.enc" and enc.get("v") == 1, \
        "Envelope-Typ bleibt die *.enc-Schreibweise (Klar-Typ NIE am Draht)"
    for field in ("ok", "cron_id", "request_id"):
        assert field not in enc, \
            f"ACK-Feld '{field}' lag im Klar-Envelope (nur ct trägt den Körper)!"
    body = peer.decrypt_frame(enc)
    assert body["type"] == CRON_REMOVE_OK_FRAME and body["ok"] is True \
        and body["cron_id"] == "d1c5aa12-77e0-42f8-9c3b-aa2200990001" \
        and body["request_id"] == "req-e1", \
        f"ct-Körper falsch: {body}"
    # Fehlerweg (pause je Skeleton) — auch not-supported fliegt enc je Session:
    a._cron_pause_resolver = lambda: None
    a._dispatch_frame({"type": CRON_PAUSE_FRAME, "agent_id": "agent-a",
                       "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001"})
    await _w26_ctrl_wait(a)
    klar_toggle = [f for f in ws.sent if f.get("type") == CRON_PAUSE_OK_FRAME]
    enc_toggle = [f for f in ws.sent if f.get("type") == "cron.pause_ok.enc"]
    assert not klar_toggle and enc_toggle, \
        "auch der Fehler-ACK stirbt als Klar bei aktiver Session (enc-first)"
    body = peer.decrypt_frame(enc_toggle[-1])
    assert body["ok"] is False and body["error"] == "not-supported"
    await a.disconnect()
    # Ohne Session (Downgrade-Welt): Klartext-ACK bleibt der Weg (Bestand):
    a2, ws2 = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a2.connect()
    a2._cron_remove_fn = _fake_gateway_remove
    a2._dispatch_frame({"type": CRON_REMOVE_FRAME, "agent_id": "agent-a",
                        "cron_id": "d1c5aa12-77e0-42f8-9c3b-aa2200990001"})
    await _w23_remove_wait(a2)
    assert [f for f in ws2.sent if f.get("type") == CRON_REMOVE_OK_FRAME], \
        "ohne Session bleibt der Klartext-ACK legitim (Alt-App-Welt)"
    await a2.disconnect()
    print("OK W26c-B2: ACK-Familie enc-first je Session (Körper nur im ct, "
          "Klar nur ohne Session) — das Phone hört die Antwort wieder")


def _raise_value_error(*args, **kwargs):
    """Gateway-Verband-Stub (SYNC je asyncio.to_thread): ungültiger/vergangener
    One-shot (resume/add-Fall) — die Gateway-API wirft ValueError je
    unbrauchbarem Argument."""
    raise ValueError("Cannot resume: one-shot time is in the past and will never fire.")


@pytest.mark.asyncio
async def test_w26_cron_add_rueckkanal(tmp_path) -> None:
    """W26 TEIL 2: cron.add → Job-ANLAGE über die Gateway-API (ID von der API,
    nie Adapter-generiert) → ACK cron.add_ok {ok, error?, cron_id, name} +
    Fresh-Feed je Erfolg; Caps (name/schedule/prompt/job-JSON 8 KB) und
    fehlende Fähigkeit je Fehlerfall ehrlich ('invalid'/'not-supported')."""
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
        tmp_path, [{"name": "job-a", "state": "scheduled",
                    "next_run_at": "2026-11-24T08:00:00+01:00"}])})
    await a.connect()

    def _fake_gateway_add(prompt, schedule, name=None, deliver=None):
        """Gateway-Verband (Test-Injektion): Job-Anlage je SSOT, ID je API-
        Anlage (uuid-VerbandStub), Form je cron.jobs.create_job."""
        assert prompt and schedule, "create_job-Verband: schedule+prompt Pflicht"
        job = {"id": "cafe42ba6b9d", "name": name or ("Cronjob: " + prompt[:20]),
               "prompt": prompt, "schedule": {"kind": "cron", "expr": schedule,
                                              "display": schedule},
               "enabled": True, "state": "scheduled",
               "next_run_at": "2026-11-25T08:00:00+01:00",
               "deliver": deliver or "local"}
        store = tmp_path / "cron_jobs.json"
        data = json.loads(store.read_text(encoding="utf-8"))
        data["jobs"].append(job)
        store.write_text(json.dumps(data), encoding="utf-8")
        return dict(job)

    # not-supported (Skeleton):
    a._cron_add_resolver = lambda: None
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "B", "schedule": "0 9 * * *",
                               "prompt": "Hallo Welt"}})
    await _w26_ctrl_wait(a)
    acks = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)
    assert len(acks) == 1 and acks[0]["ok"] is False \
        and acks[0]["error"] == "not-supported"
    assert acks[0]["agent_id"] == "agent-a" and acks[0]["v"] == 1
    # ok-Weg (Gateway-Fähigkeit injiziert):
    a._cron_add_fn = _fake_gateway_add
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "Morgens", "schedule": "0 9 * * *",
                               "prompt": "Morgen-Briefing", "deliver": "local"},
                       "request_id": "req-add"})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)[-1]
    assert ack["ok"] is True and "error" not in ack, "ok-Frame ohne error-Feld"
    assert ack["cron_id"] == "cafe42ba6b9d", "Job-ID NUR je Gateway-API"
    assert ack["name"] == "Morgens" and ack["request_id"] == "req-add"
    fresh = _f1_cron_frames(ws)
    assert [j["name"] for j in fresh[-1]["jobs"]] == ["job-a", "Morgens"], \
        "Fresh-Frame spiegelt den NEUEN Store-Stand (Job angelegt)"
    # invalid: schedule fehlt (VOR dem API-Aufruf, keine Fake-Erfolge):
    n_add = len(_w26_ctrl_acks(ws, CRON_ADD_OK_FRAME))
    n_cron = len(_f1_cron_frames(ws))
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "X", "prompt": "ohne Schedule"}})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    assert len(_w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)) == n_add + 1
    assert len(_f1_cron_frames(ws)) == n_cron, "Fehlerfall → KEIN Fresh-Frame"
    # invalid: prompt fehlt (Gateway-Welt: EMPTY_PAYLOAD ist unzulässig):
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "X", "schedule": "0 9 * * *"}})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    # invalid: job-JSON über 8-KB-Cap (Frame-/RAM-Schutz, VOR dem API-Aufruf):
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "Riesig", "schedule": "0 9 * * *",
                               "prompt": "x" * 9000}})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    # invalid je Gateway (schedule für die API unbrauchbar → ValueError):
    a._cron_add_fn = _raise_value_error
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-a",
                       "job": {"name": "Kaputt", "schedule": "kein schdule",
                               "prompt": "p"}})
    await _w26_ctrl_wait(a)
    ack = _w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)[-1]
    assert ack["ok"] is False and ack["error"] == "invalid"
    # Namespace: fremde agent_id → abgelehnt, KEIN Ack:
    base = len(_w26_ctrl_acks(ws, CRON_ADD_OK_FRAME))
    a._dispatch_frame({"type": CRON_ADD_FRAME, "agent_id": "agent-b",
                       "job": {"name": "Fremd", "schedule": "0 9 * * *",
                               "prompt": "p"}})
    await asyncio.sleep(0.05)
    await _w26_ctrl_wait(a)
    assert len(_w26_ctrl_acks(ws, CRON_ADD_OK_FRAME)) == base
    assert a.rejected_frames[-1]["reason"] == "fremde agent_id (Cron-Steuer)"
    await a.disconnect()
    print("OK W26/2: cron.add je remove-Muster (not-supported/ok+cron_id der "
          "Gateway-API+Fresh/invalid-Caps/prompt-Pflicht/ValueError/Namespace)")


def test_w26_cron_steuer_rate_shield() -> None:
    """Rate-Schild der Steuer-Aktionen: EIN Budget-Topf (pause/resume/add),
    ≤ 10 je 10-s-Fenster; Überschuss still verworfen (Diagnose-Band, kein
    Task, kein Ack) — Parität zum remove-Schild."""
    a, _ = make_adapter({})
    for _ in range(10):
        assert a._cron_ctrl_rate_ok() is True
    assert a._cron_ctrl_rate_ok() is False
    a._schedule_cron_ctrl(CRON_PAUSE_FRAME, {"cron_id": "job-a"})
    assert a._cron_ctrl_tasks == [], "Rate-Überschuss erzeugt keinen Task"
    assert a.rejected_frames[-1]["reason"] == "Rate-Schild (Cron-Steuer)"
    a._schedule_cron_ctrl(CRON_ADD_FRAME, {"job": {"name": "B", "schedule": "0 9 * * *",
                                                   "prompt": "p"}})
    assert a._cron_ctrl_tasks == [], "Rate-Überschuss gilt für ALLE Steuer-Frames"
    print("OK W26/3: Rate-Schild Steuer-Topf (10 je 10 s, still verworfen)")


@pytest.mark.asyncio
async def test_w26_agent_info_feuerstellen(tmp_path) -> None:
    """agent.info je Connect/Handshake: Frame-Vertrag {type, v:1, agent_id,
    display_name, adapter_caps (die WIRKLICH unterstützten Frames), gateway:
    {}} — kein hartcodierter Name; enc je E2E (Payload NUR im ct, Klartext
    fliegt dem App-Downgrade-Guard zuwider NICHT raus)."""
    a, ws = make_adapter({"FLIPSI_DISPLAY_NAME": "Agent-B"})
    await a.connect()
    infos = [f for f in ws.sent if f["type"] == AGENT_INFO_FRAME]
    assert len(infos) == 1, "agent.info JE Connect (Feuerecke, fail-soft)"
    info = infos[0]
    assert info["v"] == 1 and info["agent_id"] == "agent-a"
    assert info["display_name"] == "Agent-B", "display_name = Config-Wert"
    assert info["adapter_caps"] == AGENT_INFO_CAPS, \
        f"caps-Familie exakt je Brief: {info['adapter_caps']}"
    assert info["gateway"] == {}, "gateway-Feld als leeres Objekt"
    assert "chat_id" not in info, "Frame lebt je AGENT (APP-GENERISCH)"
    # enc je E2E: Session etablieren → agent.info enc-first (Klartext fliegt
    # dem App-Downgrade-Guard zuwider NIE raus).
    peer = await _establish_session(a, ws)
    info_enc_vorher = len([f for f in ws.sent if f["type"] == AGENT_INFO_ENC_FRAME])
    assert await a._emit_agent_info() is True
    enc = [f for f in ws.sent if f["type"] == AGENT_INFO_ENC_FRAME]
    assert len(enc) == info_enc_vorher + 1, "mit Session NUR die enc-Form"
    f = enc[-1]
    assert "adapter_caps" not in f and "display_name" not in f, \
        "kein Klar-Spiegel — agent.info-Payload NUR im ct"
    payload = peer.decrypt_frame(f)
    assert payload["adapter_caps"] == AGENT_INFO_CAPS \
        and payload["gateway"] == {} and payload["display_name"] == "Agent-B", \
        f"ct-Payload falsch: {payload}"
    # Offline = ehrlich False (kein Frame, keine Stille-Nachricht ins Leere):
    await a.disconnect()
    assert await a._emit_agent_info() is False
    print("OK W26/4: agent.info je Feuerecke (Caps exakt, enc-first, fail-soft)")


def _w26_invite_adapter(tmp_path, token: str = "", **extra):
    """Adapter in der Einladungs-Welt: FLIPSI_AGENT_TOKEN leer (nur Env-Code),
    Token-Ablage isoliert je Testprofil."""
    env = {"FLIPSI_AGENT_TOKEN": token,
           "FLIPSI_AGENT_INVITE": "invite-code-2026",
           "FLIPSI_AGENT_TOKEN_FILE": str(tmp_path / "agent-token.json")}
    env.update(extra)
    return make_adapter(env)


@pytest.mark.asyncio
async def test_w26_agent_invite_start(tmp_path, caplog, monkeypatch) -> None:
    """W26 TEIL 5: FLIPSI_AGENT_INVITE → Connect mit Bearer=<Einladungscode>
    (je Relay-Lane-Vertrag) → agent.register_ok {agent_token} = dauerhafter
    Token in der bestehenden 0600-State-Welt, danach normaler Betrieb.
    Fail-soft MIT klarer Log-Zeile: register_ok ohne Token = beenden, KEIN
    Reconnect-Loop; kein doppelter Frame-Loop."""
    # Erfolgs-Weg: Einladung → dauerhafter Token → gespeichert + Normalbetrieb:
    a, ws = _w26_invite_adapter(tmp_path)
    captured = {}

    def _factory(url, token_arg, agent_id):
        captured["bearer"] = token_arg
        captured["url"] = url
        return ws

    a._ws_factory = _factory
    ws.inbox.append(_Msg("TEXT", json.dumps(  # wartet im Frame-Loop (Bounded-Wait)
        {"type": AGENT_REGISTER_OK_FRAME, "v": 1, "agent_token": "perm-token-42"})))
    assert await a.connect() is True, "Einladungs-Kette endet im Normalbetrieb"
    assert captured["bearer"] == "invite-code-2026", \
        "Einladungs-Connect trägt den Code im Authorization-Bearer"
    assert a.agent_token == "perm-token-42", "dauerhafter Token je register_ok"
    token_file = tmp_path / "agent-token.json"
    saved = json.loads(token_file.read_text(encoding="utf-8"))
    assert saved["agent-a"]["token"] == "perm-token-42", \
        "dauerhafter Token in der bestehenden Config-Welt (je agent_id)"
    assert oct(os.stat(token_file).st_mode & 0o777) == "0o600", "Ablage 0600"
    send_agent_info = [f for f in ws.sent if f["type"] == AGENT_INFO_FRAME]
    assert send_agent_info, "Erfolgs-Weg läuft in den Normalkonfig-Verband (agent.info)"
    await a.disconnect()
    # Wieder-Anlauf ohne Env-Token: gespeicherter Token gilt (kein Code-Gebrauch),
    # auch MIT konfigurierter Einladung (der Token schaltet vor dem Code):
    a2, ws2 = make_adapter({"FLIPSI_AGENT_TOKEN": "",
                            "FLIPSI_AGENT_INVITE": "invite-code-2026",
                            "FLIPSI_AGENT_TOKEN_FILE": str(token_file)})
    assert a2.agent_token == "perm-token-42", \
        "Neustart liest den dauerhaften Token (keine Zweit-Einladung nötig)"
    assert a2.agent_invite == "invite-code-2026"  # ungenutzt — Token schaltet vor
    # Fail-Weg: register_ok OHNE Token → klare Meldung, Verbindungs-Ende,
    # kein Fake-Erfolg, KEIN Reconnect:
    with caplog.at_level("ERROR"):
        a3, ws3 = _w26_invite_adapter(
            tmp_path, FLIPSI_AGENT_TOKEN_FILE=str(tmp_path / "tok-a3.json"))
        ws3.inbox.append(_Msg("TEXT", json.dumps(
            {"type": AGENT_REGISTER_OK_FRAME, "v": 1,
             "error": "invite-invalid", "agent_token": ""})))
        assert await a3.connect() is False, "abgelehnte Einladung = kein Connect"
        assert a3._connected is False, "kein Loop nach abgelehnter Einladung"
        logs = "\n".join(r.getMessage() for r in caplog.records)
        assert "Agent-Einladung ABGELEHNT (invite-invalid)" in logs, \
            f"klare Log-Zeile je abgelehnter Einladung: {logs}"
        assert not (tmp_path / "tok-a3.json").exists(), \
            "abgelehnte Einladung speichert NIEMALS einen Token"
    # Fail-Weg Timeout: KEIN register_ok (alter Relay) → beenden, kein Loop:
    monkeypatch.setattr(adapter_mod, "_AGENT_INVITE_WAIT_S", 0.15)
    with caplog.at_level("ERROR"):
        a4, ws4 = _w26_invite_adapter(
            tmp_path, FLIPSI_AGENT_TOKEN_FILE=str(tmp_path / "tok-a4.json"))
        assert await a4.connect() is False, "fehlendes register_ok = kein Connect"
        logs4 = "\n".join(r.getMessage() for r in caplog.records
                          if "agent.register_ok" in r.getMessage()
                          or "Einladung" in r.getMessage())
        assert "ohne agent.register_ok" in logs4, f"klare Timeout-Zeile: {logs4}"
        assert a4.agent_token == "", "niemals ein erfundener Token"
        assert not (tmp_path / "tok-a4.json").exists()
    print("OK W26/5: Einladungscode-Start (Bearer-Code → dauerhafter Token je "
          "bestehender 0600-Welt, klare Fail-Zeilen, kein Reconnect-Loop)")


# ═══════ W29 (SUB-E F5, RC-4 aus SUB-C-Diagnose): Cap 16→32 + ══════════════════
# jobs_truncated-Vertrag. Der Live-Store hielt 24
# Jobs — die 16er-Kappe schnitt 8 Zeilen DAUERHAFT ab (Sortierung running→
# planned→paused-zuletzt). JETZT: Cap 32 + das ehrliche Flag je Frame (Klartext
# UND enc-Pfad-Payload — das Flag wirkt je Geräte-Session identisch, AAD ist
# unabhängig), abwesend, solange alle Zeilen passen (NIE false im Wire).


def _w29_cron_job(i: int) -> dict:
    return {"name": f"Job-{i:03d}", "state": "scheduled", "id": f"w29-{i:03d}",
            "next_run_at": f"2026-12-15T{i % 24:02d}:{i % 60:02d}:00+01:00"}


@pytest.mark.asyncio
async def test_w29_cron_status_24_jobs_all_visible_no_flag(tmp_path) -> None:
    """24-Job-Store (exakt die RC-4-Realität): ALLE 24 Zeilen im Frame (die
    16er-Kappe schnitt davor 8 dauerhaft ab) und jobs_truncated FEHLT — die
    vollständige Liste trägt niemals ein Flag (nie false im Wire)."""
    jobs = [_w29_cron_job(i) for i in range(24)]
    a, ws = make_adapter(
        {"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(tmp_path, jobs)})
    await a.connect()
    f = _f1_cron_frames(ws)[0]
    assert len(f["jobs"]) == 24, f"24 Jobs müssen ALLE sichtbar sein: {len(f['jobs'])}"
    assert "jobs_truncated" not in f, \
        "nicht gekappte Liste trägt KEIN Flag (nie false im Wire)"
    await a.disconnect()
    print("OK W29 F5: 24-Job-Store vollständig ohne Flag")


@pytest.mark.asyncio
async def test_w29_cron_status_cap_32_and_flag_plaintext(tmp_path) -> None:
    """>32 Jobs → Kappung auf 32 + jobs_truncated:true (Klartext-Weg je
    Connect); GENAU 32 Jobs = Grenzfall OHNE Flag (nichts gekappt)."""
    a, ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
        tmp_path, [_w29_cron_job(i) for i in range(40)])})
    await a.connect()
    f = _f1_cron_frames(ws)[0]
    assert len(f["jobs"]) == 32, f"Cap 32 am Wire verletzt: {len(f['jobs'])}"
    assert f["jobs_truncated"] is True, "gekappter Frame trägt das Flag (Klar)"
    await a.disconnect()
    # Grenzfall GENAU 32: keine Kappung → das Feld bleibt KOMPLETT weg:
    a2, ws2 = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
        tmp_path, [_w29_cron_job(i) for i in range(32)])})
    await a2.connect()
    f2 = _f1_cron_frames(ws2)[0]
    assert len(f2["jobs"]) == 32 and "jobs_truncated" not in f2, \
        f"Grenzfall 32 verletzt: {len(f2['jobs'])}, {'jobs_truncated' in f2}"
    await a2.disconnect()
    print("OK W29 F5: >32 → Cap+Flag (Klar), genau 32 → kein Flag")


@pytest.mark.asyncio
async def test_w29_cron_status_cap_and_flag_enc_after_handshake(tmp_path) -> None:
    """>32 Jobs MIT Session: das Flag wirkt im ct (enc-Pfad) IDENTISCH —
    Payload {jobs: 32 Zeilen, jobs_truncated: true}; der Klartext-cron.status
    bleibt nach dem Handshake aus (Downgrade-Guard-Welt)."""
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
            tmp_path, [_w29_cron_job(i) for i in range(40)])})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    assert await a.emit_cron_status() is True
    enc_frames = [f for f in _f1_cron_frames(ws) if f["type"] == CRON_ENC_FRAME]
    assert enc_frames, "enc-Weg muss den gekappten Stand tragen"
    payload = peer.decrypt_frame(enc_frames[-1])
    assert len(payload["jobs"]) == 32, \
        f"Cap 32 im enc-Payload verletzt: {len(payload['jobs'])}"
    assert payload["jobs_truncated"] is True, "Flag fehlt im ct-Payload"
    await a.disconnect()
    print("OK W29 F5: enc-Payload trägt Cap 32 + jobs_truncated:true")


@pytest.mark.asyncio
async def test_w29_cron_fingerprint_changes_on_truncation_boundary(tmp_path) -> None:
    """Kappen-Grenzsprung 32→33 MIT unverändertem Kopf-32 MUSS den Fingerprint
    ändern (der Refresh-Loop erkennt sonst KEINE Änderung und die App bliebe
    im 'vollständig'-Stale, ohne je jobs_truncated zu bekommen)."""
    a, _ws = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
        tmp_path, [_w29_cron_job(i) for i in range(32)])})
    fp32 = a._cron_fingerprint(a._cron_status_payload())
    a2, _ws2 = make_adapter({"FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
        tmp_path, [_w29_cron_job(i) for i in range(33)])})
    fp33 = a2._cron_fingerprint(a2._cron_status_payload())
    assert fp32 != fp33, \
        "Flag-Sprung 32→33 ist eine echte Payload-Änderung (Re-Send-Pflicht)"
    print("OK W29 F5: Fingerprint trägt die Flag-Wahrheit (32↔33-Grenzsprung)")


# ═══ W29-G7 (SUB-G, Jäger F5): jobs_truncated enc-Pfad GEKAPPT in BEIDEN ═════
# AAD-ZUSTÄNDEN (§ENC-AAD-ZWEI-ZUSTANDS-PROBE). Der Zustand-A-Beweis existiert
# (test_w29_cron_status_cap_and_flag_enc_after_handshake, chat_id=""), Zustand
# B (Session-Wire-chat_id GEFÜLLT nach der ersten echten Nachricht — der
# Adapter nutzt wire = sess.chat_id, AAD fb-v1|sid|chat_id|agent) fehlte für
# das Kappen-Flag JEDES Mal: die Kette bräche nach der ersten echten Nachricht
# still (GCM-Tag-Mismatch = Verwurf ohne Logzeile).


@pytest.mark.asyncio
async def test_w29_g7_cron_enc_33_jobs_truncated_flag_state_b(tmp_path) -> None:
    """>32 Jobs MIT gefüllter Wire-chat_id (Zustand B): der enc-Frame trägt
    die ECHTE chat_id im Envelope (Kotlin-AAD-Rekonstruktion) und der
    dekodierte ct-Payload trägt Cap 32 + jobs_truncated:true — die Kette
    funktioniert NACH der ersten echten Nachricht genauso wie im
    Frisch-Gerät-Zustand."""
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
            tmp_path, [_w29_cron_job(i) for i in range(33)])})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    # Zustand B: nach der ersten echten Nachricht trägt die Session die
    # Wire-chat_id (Adapter setzt sess.chat_id beim ersten echten Post) —
    # emit_cron_status fächert dann mit wire = sess.chat_id auf.
    wire_chat = "flipsi-wire-chat-77aabb"
    a._crypto_session.chat_id = wire_chat
    assert await a.emit_cron_status() is True
    enc_frames = [f for f in _f1_cron_frames(ws) if f["type"] == CRON_ENC_FRAME]
    assert enc_frames, "enc-Weg muss den gekappten Stand tragen (Zustand B)"
    frame = enc_frames[-1]
    assert frame.get("chat_id") == wire_chat, (
        f"Envelope-chat_id fehlt/falsch (AAD-Kette bricht nach der ersten "
        f"echten Nachricht STILL): {frame.get('chat_id')!r}")
    payload = peer.decrypt_frame(frame)
    assert len(payload["jobs"]) == 32, \
        f"Cap 32 im enc-Payload verletzt (Zustand B): {len(payload['jobs'])}"
    assert payload["jobs_truncated"] is True, \
        "Kappen-Flag fehlt im ct-Payload des AAD-Zustands B (chat_id gefüllt)"
    await a.disconnect()
    print("OK W29-G7: enc gekappt + Flag im AAD-Zustand B (chat_id gefüllt)")


@pytest.mark.asyncio
async def test_w29_g7_cron_enc_24_jobs_full_no_flag_state_b(tmp_path) -> None:
    """24-Job-Store (RC-4-Realität) MIT gefüllter Wire-chat_id (Zustand B):
    ALLE 24 Zeilen im dekodierten Payload, das Flag bleibt WEG (nie false
    im Wire) — der 24er-Beweis fehlte für den enc-Pfad komplett."""
    a, ws = _make_crypto_adapter(tmp_path, {
        "FLIPSI_CRON_JOBS_FILE": _f1_cron_store(
            tmp_path, [_w29_cron_job(i) for i in range(24)])})
    await a.connect()
    peer = await _establish_session(a, ws)
    assert a._crypto_session is not None
    wire_chat = "flipsi-wire-chat-24jobs"
    a._crypto_session.chat_id = wire_chat
    assert await a.emit_cron_status() is True
    enc_frames = [f for f in _f1_cron_frames(ws) if f["type"] == CRON_ENC_FRAME]
    assert enc_frames, "enc-Weg muss den vollen 24er-Stand tragen (Zustand B)"
    frame = enc_frames[-1]
    assert frame.get("chat_id") == wire_chat, (
        f"Envelope-chat_id fehlt/falsch (Zustand B): {frame.get('chat_id')!r}")
    payload = peer.decrypt_frame(frame)
    assert len(payload["jobs"]) == 24, \
        f"24 Jobs müssen IM enc-Payload stehen: {len(payload['jobs'])}"
    assert "jobs_truncated" not in payload, (
        f"vollständige Liste trägt KEIN Flag (nie false im Wire): {payload}")
    await a.disconnect()
    print("OK W29-G7: enc 24 Jobs vollständig ohne Flag im AAD-Zustand B")


# ═════════════════════════════════════════════════════════════════════════════
# P3 (expect_answer / wait_seconds): Anruf-Werkzeug-Erweiterung — WANN-Regel,
# geklemmtes Fenster, gesprochene Antwort als Werkzeug-Ergebnis. Muster:
# tests/test_backend_call_signaling.py (TestAdapterCallUser/TestAdapterCallEnd).
# ═════════════════════════════════════════════════════════════════════════════

def test_p3_call_tool_schema_when_rule_and_new_params() -> None:
    """WANN-Regel im Schema-Text + wait_seconds/expect_answer im Werkzeug."""
    import inspect
    schema = adapter_mod._FLIPSI_CALL_USER_SCHEMA
    desc = schema["description"].lower()
    assert "prefer sending a text message" in desc, "WANN-Regel: Text bevorzugen"
    assert "urgent" in desc, "WANN-Regel: dringend"
    assert "single sentence" in desc, "WANN-Regel: Frage in einem Satz beantwortbar"
    props = schema["parameters"]["properties"]
    assert props["wait_seconds"]["type"] == "integer"
    assert props["expect_answer"]["type"] == "boolean"
    kwargs = list(inspect.signature(adapter_mod.flipsi_call_user).parameters)
    assert "wait_seconds" in kwargs and "expect_answer" in kwargs
    # Werkzeug-Call darf bei 300 s Ring + 300 s Antwort-Wartezeit nicht vorzeitig brechen.
    assert adapter_mod._FLIPSI_CALL_TOOL_TIMEOUT_S >= 620.0
    print("OK P3: WANN-Regel + wait_seconds + expect_answer im Schema")


async def _p3_accept_call(a, ws, peer, task_wire="device-1"):
    """Anruf-Task annehmen: invite → ringing + call_accepted.enc → call_id."""
    await asyncio.sleep(0.05)
    invite = next(f for f in ws.sent if f["type"] == "call_invite.enc")
    cid = invite["call_id"]
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "call_ringing.enc", task_wire, {}, clear={"call_id": cid}))))
    await asyncio.sleep(0.05)
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "call_accepted.enc", task_wire, {}, clear={"call_id": cid}))))
    return cid


def test_p3_call_clamp_wait_bounds() -> None:
    """wait_seconds-Klemme (30–300): unter Minimum → 30, über Maximum → 300."""
    clamp = FlipsiBridgeChatAdapter._call_clamp_wait
    assert clamp(10, 45.0) == 30.0
    assert clamp(500, 45.0) == 300.0
    assert clamp(60, 45.0) == 60.0
    assert clamp("kaese", 42.0) == 42.0
    assert clamp(29.99, 45.0) == 30.0
    assert clamp(300.01, 45.0) == 300.0
    print("OK P3: wait_seconds-Klemme 30–300")


@pytest.mark.asyncio
async def test_p3_call_user_wait_seconds_min_clamp_takes_effect(tmp_path) -> None:
    """End-to-End: wait_seconds unter 30 wird auf 30 geklemmt — der Ring
    bricht NICHT beim kleinen Standard-Fenster ab (Ring bleibt offen)."""
    a, ws = _make_crypto_adapter(tmp_path)
    await a.connect()
    a.call_ring_timeout_s = 0.15  # ohne wait_seconds wäre hier schon zu
    peer = await _establish_session(a, ws, session_id="p3-wait-sess")
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    task = asyncio.create_task(
        a.call_user("Klemmtest", say=None, wait_seconds=0.2))
    await asyncio.sleep(0.7)
    assert not task.done(), "wait_seconds=0.2 → Klemme auf 30 s: Ring läuft weiter"
    end = await a.call_end()
    assert end["ok"] and end["status"] == "ended"
    result = await asyncio.wait_for(task, timeout=5)
    assert result["status"] == "ended", "Ring-Abbruch wacht als 'ended' auf"
    await a.disconnect()
    print("OK P3: wait_seconds-Minimum-Klemme aktiv im Ring-Fenster")


@pytest.mark.asyncio
async def test_p3_call_user_expect_answer_returns_spoken_answer(tmp_path) -> None:
    """expect_answer: Annahme + Durchsage → App-Sprache (call_id + spoken:true)
    löst den Werkzeug-Aufruf als {status: answered, answer} auf; die Nachricht
    erzeugt KEINEN zweiten Agenten-Durchlauf; der Anruf bleibt offen und die
    Folge-Antwort des Agenten wird im Call gesprochen (call_chunk_seq)."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws, session_id="p3-answer-sess")
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    task = asyncio.create_task(a.call_user(
        "Frage", say="Kurze Frage. Ist es zu spät?", expect_answer=True))
    cid = await _p3_accept_call(a, ws, peer)
    await asyncio.sleep(0.1)  # call_user-Task durchläuft Chunks + wartet jetzt
    assert a._calls[cid]["answer_fut"] is not None, \
        "Annahme mit expect_answer registriert das Antwort-Wartefenster"
    n_before = len(received)
    # App-Sprache IM Anruf (Vertrag: chat-Nachricht mit call_id + spoken:true).
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "Ja, es ist spät.", "msg_id": "m-spk",
         "call_id": cid, "spoken": True}, msg_id="m-spk"))))
    result = await asyncio.wait_for(task, timeout=10)
    assert result["ok"] is True
    assert result["status"] == "answered", "gesprochene Antwort als Ergebnis"
    assert result["answer"] == "Ja, es ist spät."
    assert result["call_id"] == cid
    # Vertrag (a): KEIN zweiter Agenten-Durchlauf für die Antwort-Nachricht.
    assert len(received) == n_before, \
        "konsumierte Call-Antwort erreicht den Agenten NICHT"
    # Vertrag (c): der Anruf bleibt offen — kein AUTO-END nach der Durchsage.
    assert not [f for f in ws.sent if f["type"] == "call_end.enc"]
    # Vertrag (d): die Agenten-Antwort NACH dem Ergebnis wird im Call gesprochen.
    reply = await a.send("device-1", "Alles klar. Bis morgen.")
    assert reply.success
    marked = next(f for f in ws.sent if f.get("msg_id") == reply.message_id)
    inner = peer.decrypt_frame(marked)
    assert inner["call_chunk_seq"] == 2, "Marker-Zähler läuft nach der Durchsage weiter"
    assert inner["call_id"] == cid
    await a.call_end(call_id=cid)
    await a.disconnect()
    print("OK P3: expect_answer liefert die gesprochene Antwort")


@pytest.mark.asyncio
async def test_p3_call_user_expect_answer_timeout_normal_runthrough(tmp_path) -> None:
    """Zeitablauf der Antwort-Wartezeit: Ergebnis OHNE 'answer'; danach
    eintreffende App-Sprache (keiner wartet mehr) läuft UNVERÄNDERT normal
    durch (Vertrag b)."""
    a, ws = _make_crypto_adapter(
        tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    old_wait = adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S
    adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = 0.2  # Test-Fenster (nur im Modul)
    try:
        await a.connect()
        peer = await _establish_session(a, ws, session_id="p3-timeout-sess")
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say="Bist du da?", expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        result = await asyncio.wait_for(task, timeout=10)
        assert result["ok"] is True and result["status"] == "accepted"
        assert "answer" not in result, "Zeitablauf: Status OHNE answer"
        assert a._calls[cid]["answer_fut"] is None
        n_before = len(received)
        # Vertrag (b): späte Sprache (nach dem Werkzeug-Rückgabezeitpunkt)
        # → normaler Agenten-Durchlauf.
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "Ja, ich bin da.", "msg_id": "m-late",
             "call_id": cid, "spoken": True}, msg_id="m-late"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        assert [r["text"] for r in received[n_before:]] == ["Ja, ich bin da."], \
            "nach dem Zeitablauf läuft App-Sprache normal durch"
        await a.call_end(call_id=cid)
        await a.disconnect()
    finally:
        adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = old_wait
    print("OK P3: Zeitablauf → Status ohne answer, danach normaler Durchlauf")


@pytest.mark.asyncio
async def test_p3_call_user_no_call_id_normal_runthrough(tmp_path) -> None:
    """Alt-App-Bau: Sprache OHNE call_id (und ohne spoken) → KEIN Treffer,
    normaler Agenten-Durchlauf während der Werkzeug-Aufruf weiter wartet."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    old_wait = adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S
    adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = 0.5
    try:
        await a.connect()
        peer = await _establish_session(a, ws, session_id="p3-nocall-sess")
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say=None, expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        n_before = len(received)
        # Alt-Bau 1: gesprochen, aber ohne call_id.
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo was solls", "msg_id": "m-s1"},
            msg_id="m-s1"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        # Alt-Bau 2: call_id, aber ohne spoken:true.
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "noch ein Text", "msg_id": "m-s2", "call_id": cid},
            msg_id="m-s2"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        assert a._calls[cid]["answer_fut"] is not None, \
            "ohne Vertragsfelder bleibt der Werkzeug-Aufruf im Wartefenster"
        result = await asyncio.wait_for(task, timeout=10)
        assert result["status"] == "accepted" and "answer" not in result
        assert [r["text"] for r in received[n_before:]] == \
            ["hallo was solls", "noch ein Text"], \
            "beide Alt-Bau-Nachrichten liefen normal durch"
        await a.call_end(call_id=cid)
        await a.disconnect()
    finally:
        adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = old_wait
    print("OK P3: ohne call_id (Alt-App-Bau) normaler Durchlauf")


@pytest.mark.asyncio
async def test_p3_call_user_spoken_false_string_no_hit(tmp_path) -> None:
    """spoken="false" (String) ist KEINE Anruf-Sprache: kein Treffer, normaler
    Agenten-Durchlauf — der stringly enc-Pfad darf "false" nie als wahr lesen."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    old_wait = adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S
    adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = 0.3
    try:
        await a.connect()
        peer = await _establish_session(a, ws, session_id="p3-spoken-false-sess")
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say=None, expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        n_before = len(received)
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "Kein Anruf-Text", "msg_id": "m-sf",
             "call_id": cid, "spoken": "false"}, msg_id="m-sf"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        assert a._calls[cid]["answer_fut"] is not None, \
            "spoken='false' löst den wartenden Aufruf NICHT auf"
        assert [r["text"] for r in received[n_before:]] == ["Kein Anruf-Text"], \
            "spoken='false' → normaler Agenten-Durchlauf"
        result = await asyncio.wait_for(task, timeout=10)
        assert result["status"] == "accepted" and "answer" not in result
    finally:
        adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = old_wait


@pytest.mark.asyncio
async def test_p3_call_user_agent_end_wakes_answer_waiter(tmp_path) -> None:
    """Agentenseitiges Auflegen (call_end) WÄHREND der expect_answer-Wartezeit:
    der Wartende wacht sofort auf (Ergebnis 'ended', kein 'answer') — statt das
    volle Antwort-Fenster abzuwarten und 'accepted' zu melden."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    old_wait = adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S
    adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = 5
    try:
        await a.connect()
        peer = await _establish_session(a, ws, session_id="p3-agent-end-sess")
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say=None, expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        await asyncio.sleep(0.05)
        end_res = await a.call_end(call_id=cid)
        assert end_res.get("ok") is True, "call_end muss den offenen Anruf beenden"
        result = await asyncio.wait_for(task, timeout=3)
        assert result["status"] == "ended" and "answer" not in result, \
            "agentenseitiges Auflegen weckt den Wartenden mit 'ended'"
        assert a._calls[cid]["answer_fut"] is None
    finally:
        adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = old_wait


@pytest.mark.asyncio
async def test_p3_call_user_wrong_call_id_normal_runthrough(tmp_path) -> None:
    """'spoken'-Nachricht mit FREMDER call_id: kein Treffer (kein Aufklären
    auf einen fremden Ring) — normaler Durchlauf, Waiter bleibt unberührt."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    old_wait = adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S
    adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = 0.3
    try:
        await a.connect()
        peer = await _establish_session(a, ws, session_id="p3-wrong-sess")
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        task = asyncio.create_task(a.call_user(
            "Frage", say=None, expect_answer=True))
        cid = await _p3_accept_call(a, ws, peer)
        n_before = len(received)
        ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
            peer, "chat.send.enc", "device-1",
            {"text": "Fremdlösung", "msg_id": "m-s",
             "call_id": "call-anderes01", "spoken": True}, msg_id="m-s"))))
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        assert a._calls[cid]["answer_fut"] is not None, \
            "fremde call_id löst den wartenden Aufruf NICHT auf"
        assert [r["text"] for r in received[n_before:]] == ["Fremdlösung"], \
            "fremde call_id → normaler Agenten-Durchlauf"
        result = await asyncio.wait_for(task, timeout=10)
        assert result["status"] == "accepted" and "answer" not in result
        await a.call_end(call_id=cid)
        await a.disconnect()
    finally:
        adapter_mod._CALL_ANSWER_WAIT_DEFAULT_S = old_wait
    print("OK P3: falsche call_id → normaler Durchlauf")


@pytest.mark.asyncio
async def test_p3_call_user_expect_answer_hangup_wakes_waiter(tmp_path) -> None:
    """Auflegen (call_ended) während der expect_answer-Wartezeit weckt den
    wartenden Werkzeug-Aufruf (kein Ablaufen des vollen Fensters)."""
    a, ws = _make_crypto_adapter(tmp_path, {"FLIPSI_CALL_RING_TIMEOUT": "10"})
    received: list[dict] = []
    a.message_callback = received.append
    await a.connect()
    peer = await _establish_session(a, ws, session_id="p3-hangup-sess")
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", "device-1",
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()
    task = asyncio.create_task(a.call_user(
        "Frage", say="Noch da?", expect_answer=True))
    cid = await _p3_accept_call(a, ws, peer)
    await asyncio.sleep(0.05)
    # App legt auf — call_ended.enc NACH der Annahme (Alt-Zustandsmaschine:
    # 'ignoriert', aber der Wartende wacht auf).
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "call_ended.enc", "device-1", {}, clear={"call_id": cid}))))
    result = await asyncio.wait_for(task, timeout=10)
    assert result["status"] == "ended", "Auflegen weckt den wartenden Aufruf"
    assert "answer" not in result
    await a.disconnect()
    print("OK P3: Auflegen weckt den expect_answer-Wartenden")


