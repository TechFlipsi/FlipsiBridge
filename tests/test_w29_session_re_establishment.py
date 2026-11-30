"""W29 P-0a (30.11.2026): E2E-Session-Re-Establishment — Relay + Adapter.

Root-Cause (Beweis 29.11.): Der Adapter hält E2E-Session-Keys nur IN-MEMORY —
Gateway-Neustart → Keys weg. Phone + Relay-Broker halten die Session weiter →
Adapter sendet ALLES in Klartext, der Relay-Downgrade-Guard verwirft → App
blind (113 Drops agent.status/cron.status am PROD). KEIN Klartext-Fallback.

Fix-Verband (diese Tests pinnen ihn In-Process, echte WS + echter Relay):
- agent.sessions: der Adapter meldet nach (Neu)Start seine bekannten
  Sessions (nach Restart = 0). Der Relay invalidiert die agent-seitig toten
  Broker-Sessions UND pusht den BENIGNEN crypto.session_reset (reason
  'agent-session-lost') an die Phones → App startet sofort crypto.hello
  (SIRS-01-Vertrag, SessionResetBehavior: kein MitM-Banner).
- §ENC-AAD-ZWEI-ZUSTANDS-PROBE: enc-Frames-Nachweis für BEIDE AAD-Zustände
  (vor/nach der ersten echten Nachricht: Session-Wire-chat_id leer/gefüllt)
  — der Neustart-Heilungs-Beweis reicht nur dann über die erste echte
  Nachricht hinaus.
- Streak-Heuristik (Same-Day-Pfad für ALT-Adapter): N Klartext-Drops bei
  aktiver E2E-Session → Invalidierung + Reset-Push, rate-limited (Cooldown).
"""

import json
import os as _w29_os
import sys as _w29_sys
import time

import pytest

from tools.android_relay import start_relay, stop_relay

_W29_SYS_PATH = _w29_os.path.join(
    _w29_os.path.dirname(_w29_os.path.abspath(__file__)),
    "..", "contrib", "hermes-chat-plugin")
if _W29_SYS_PATH not in _w29_sys.path:
    _w29_sys.path.insert(0, _W29_SYS_PATH)
_w29_sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402  (contrib/hermes-chat-plugin/adapter.py)


@pytest.fixture(autouse=True)
def _reset_relay():
    yield
    stop_relay()


# Fixe Agent-Identity (RFC-7748-Bob, Parität TestPh3CryptoE2E / SIRS-Fixtures).
IK_A_PRIV = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
IK_A_PUB = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
SPK_A_PRIV = "0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0"
SPK_A_PUB = "52a5524b0c32e8a47f239ab6ca8e42c3b9316a54cae4854ecdb5889311cc9a7e"


def _write_config(tmp_path, token):
    cfg = tmp_path / "relay-config.json"
    data = {
        "ANDROID_AGENT_TOKEN_ALPHA": token,
        "ANDROID_AGENT_DISPLAY_ALPHA": "Alpha",
        "CHAT_RATE_PER_SECOND": 50,
        "ANDROID_AGENT_IDENTITY_ALPHA": IK_A_PUB,
        "ANDROID_AGENT_PREKEY_ALPHA": SPK_A_PUB,
        "ANDROID_AGENT_FINGERPRINT_ALPHA":
            _ph3_adapter.fingerprint_of_pub(bytes.fromhex(IK_A_PUB)),
    }
    cfg.write_text(json.dumps(data), encoding="utf-8")
    return str(cfg)


async def _drain_phone_state_frame(ws, expected=1):
    frames = []
    for _ in range(expected):
        frame = await ws.receive_json(timeout=2)
        assert frame.get("type") == "relay.state", (
            f"erster Phone-Frame sollte relay.state sein, kam aber: {frame}")
        frames.append(frame)
    return frames[0]


async def _recv_until(ws, frame_type, timeout=6.0):
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        assert remaining > 0, f"Frame {frame_type!r} kam nicht"
        frame = await ws.receive_json(timeout=max(0.1, remaining))
        if frame.get("type") == frame_type:
            return frame


class TestW29SessionReEstablishment:
    """P-0a: Neustart-Simulation → agent.sessions → Reset → frische
    Session → enc-Frames wieder zustellbar (BEIDE AAD-Zustände)."""

    PORT = 19960
    CODE = "W29CD01"
    TOKEN = "w29-agent-token-alpha"
    SESSION_ID = "w29-e2e-session-0001"

    @property
    def identity(self):
        return {"identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
                "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB}

    async def _handshake(self, session, base, headers, phone, agent,
                         session_id):
        """E2E-Handshake: hello → Agent → ack → Phone; liefert die
        AGENT-seitige Session (In-Memory-Keys des 'Adapters') zurück."""
        peer = _ph3_adapter.PhoneCryptoPeer("alpha", IK_A_PUB, SPK_A_PUB)
        hello = peer.make_hello(session_id)
        resp = await session.post(f"{base}/crypto_hello", json=hello,
                                 headers=headers)
        assert resp.status == 200
        hello_frame = await agent.receive_json(timeout=6)
        assert hello_frame["type"] == "crypto.hello"
        sess, ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
            hello_frame, self.identity)
        await agent.send_json(ack)
        await _recv_until(phone, "crypto.hello_ack", timeout=6)
        peer.consume_ack(ack)
        return peer, sess

    def test_adapter_restart_invalidates_and_re_establishes(
            self, tmp_path, monkeypatch):
        """E2E-Beweis (Flagship): Handshake → Adapter-Neustart-Simulation
        (In-Memory-Keys weg, agent.sessions count=0) → Phone kriegt den
        benignen Reset → frischer Handshake → enc-Frames NACHWEISBAR wieder
        zustellbar, in BEIDEN AAD-Zuständen (§ENC-AAD-ZWEI-ZUSTANDS-PROBE).
        """
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT)
        base = f"http://127.0.0.1:{self.PORT}"
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)

                # ── Zustand A: frische Session, KEINE echte Nachricht →
                # Session-Wire-chat_id LEER (AAD chat_id '').
                peer, sess = await self._handshake(
                    session, base, headers, phone, agent, self.SESSION_ID)
                assert getattr(sess, "chat_id", None) is None

                # enc-Nachweis Zustand A: agent.status.enc mit wire chat_id=''
                # (Parität adapter.emit_agent_status → _enc_fanout_frames:
                # wire = sess.chat_id or '').
                mirror_a = {"working": True, "started_at": int(time.time() * 1000),
                            "label": "Sucht im Web"}
                frame_a = sess.encrypt_frame(
                    "agent.status.enc", "", dict(mirror_a), clear=dict(mirror_a))
                await agent.send_json(frame_a)
                got_a = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert got_a["session_id"] == self.SESSION_ID
                assert got_a["chat_id"] == ""
                payload_a = peer.decrypt_frame(got_a)
                assert payload_a["working"] is True

                # ── ADAPTER-NEUSTART-Simulation: In-Memory-Keys weg
                # (Gateway-Prozess neu) — der neue Adapter-Prozess meldet
                # count=0 via agent.sessions (adapter._emit_agent_sessions).
                del sess
                await agent.send_json({
                    "type": "agent.sessions", "v": 1,
                    "agent_id": "alpha", "count": 0, "sessions": [],
                    "ts": int(time.time() * 1000)})

                # Relay invalidiert die tote Session + benigner Reset-Push.
                reset = await _recv_until(phone, "crypto.session_reset", timeout=6)
                assert reset["session_id"] == self.SESSION_ID
                assert reset["agent_id"] == "alpha"
                assert reset["reason"] == "agent-session-lost", (
                    "Reset MUSS benign sein (SIRS-01) — sonst riefe die App "
                    "MitM statt eines neuen Handshakes")

                # ── Phone (App-Vertrag: benign → sofortiger Neu-Handshake)
                # → frische Session.
                new_session_id = "w29-e2e-session-0002"
                peer2, sess2 = await self._handshake(
                    session, base, headers, phone, agent, new_session_id)

                # ── Zustand B: nach der ersten echten Nachricht trägt die
                # Session die Wire-chat_id (adapter setzt sess.chat_id beim
                # ersten echten Post) → AAD chat_id GEFÜLLT.
                wire_chat = "flipsi-phone-aabbccdd"
                sess2.chat_id = wire_chat
                mirror_b = {"working": False, "started_at": int(time.time() * 1000)}
                frame_b = sess2.encrypt_frame(
                    "agent.status.enc", wire_chat, dict(mirror_b),
                    clear=dict(mirror_b))
                await agent.send_json(frame_b)
                got_b = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert got_b["session_id"] == new_session_id
                assert got_b["chat_id"] == wire_chat, (
                    "Relay muss die Wire-chat_id im Klartext-Envelope "
                    "durchreichen (J4-Fund 1: Kotlin-AAD fb-v1|sid|chat_id|"
                    "agent_id) — sonst bricht die Kette nach der ersten "
                    "echten Nachricht STILL")
                payload_b = peer2.decrypt_frame(got_b)
                assert payload_b["working"] is False

                # enc-Nachweis Cron-Verband (zustellbar mit frischer Session,
                # payload NUR im ct — KEIN Klartext-Fallback):
                payload_c = {"jobs": [{"name": "taeglich", "status": "planned"}]}
                frame_c = sess2.encrypt_frame(
                    "cron.status.enc", wire_chat, dict(payload_c))
                await agent.send_json(frame_c)
                got_c = await _recv_until(phone, "cron.status.enc", timeout=6)
                assert got_c["session_id"] == new_session_id
                payload_c2 = peer2.decrypt_frame(got_c)
                assert payload_c2["jobs"][0]["name"] == "taeglich"

                # Streak-Zähler der Neu-Session unberührt: Invalidierung
                # räumt den Drop-Zähler des Agenten NICHT mit (nur Cooldown
                # schützt) — ein plaintext agent.status darf jetzt wieder
                # durch (keine Session mehr? NEIN — die frische lebt):
                # Downgrade-Guard verwirft weiterhin (enc-first bleibt).
                mirror_d = {"working": True, "started_at": int(time.time() * 1000)}
                frame_d = sess2.encrypt_frame(
                    "agent.status.enc", wire_chat, dict(mirror_d),
                    clear=dict(mirror_d))
                await agent.send_json(frame_d)
                got_d = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert peer2.decrypt_frame(got_d)["working"] is True

                await agent.close()
                await phone.close()

        asyncio.run(scenario())

    def test_agent_sessions_keeps_live_sessions_no_reset(
            self, tmp_path, monkeypatch):
        """agent.sessions mit der LIVE Session-ID = KEINE Invalidierung
        (gleicher Prozess nach Reconnect — In-Memory-Keys leben weiter):
        kein Reset-Push, enc-Kette bleibt unberührt."""
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT + 1)
        base = f"http://127.0.0.1:{self.PORT + 1}"
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 1}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 1}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)

                peer, sess = await self._handshake(
                    session, base, headers, phone, agent, self.SESSION_ID)

                # Reconnect-Signatur des SELBEN Prozesses: die Session-ID
                # wird gemeldet → der Relay diff't und behält sie.
                await agent.send_json({
                    "type": "agent.sessions", "v": 1,
                    "agent_id": "alpha", "count": 1,
                    "sessions": [self.SESSION_ID],
                    "ts": int(time.time() * 1000)})

                # KEIN Reset innerhalb 1,5 s; danch enc-Frame NACHWEISBAR
                # (Session lebt weiter — Invalidierung hätte sie getötet).
                saw_reset = False
                deadline = time.monotonic() + 1.5
                while time.monotonic() < deadline:
                    try:
                        frame = await phone.receive_json(timeout=0.5)
                    except asyncio.TimeoutError:
                        break
                    if frame.get("type") == "crypto.session_reset":
                        saw_reset = True
                        break
                assert not saw_reset, (
                    "agent.sessions mit LIVE Session-ID darf NIE einen "
                    "Reset-Push auslösen")

                mirror = {"working": True, "started_at": int(time.time() * 1000)}
                frame = sess.encrypt_frame(
                    "agent.status.enc", "", dict(mirror), clear=dict(mirror))
                await agent.send_json(frame)
                got = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert peer.decrypt_frame(got)["working"] is True

                await agent.close()
                await phone.close()

        asyncio.run(scenario())

    def test_agent_sessions_invalid_payload_fail_soft(
            self, tmp_path, monkeypatch):
        """Kaputter agent.sessions-Frame (count fehlt) = Verwurf + KEIN
            Crash (Guard-Aufrufer-Verband); die Session bleibt intakt."""
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT + 2)
        base = f"http://127.0.0.1:{self.PORT + 2}"
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 2}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 2}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)
                peer, sess = await self._handshake(
                    session, base, headers, phone, agent, self.SESSION_ID)

                # count fehlt → Verwurf (Warning), Agent-WS bleibt offen.
                await agent.send_json({
                    "type": "agent.sessions", "v": 1,
                    "agent_id": "alpha", "sessions": []})

                # Session UNBERÜHRT: enc-Frame liefert weiter.
                mirror = {"working": True, "started_at": int(time.time() * 1000)}
                frame = sess.encrypt_frame(
                    "agent.status.enc", "", dict(mirror), clear=dict(mirror))
                await agent.send_json(frame)
                got = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert peer.decrypt_frame(got)["working"] is True

                await agent.close()
                await phone.close()

        asyncio.run(scenario())


class TestW29PlaintextStreakHeuristic:
    """P-0a Same-Day-Pfad: Klartext-Drops bei aktiver E2E-Session zählen
    je Agent; N=10 → Invalidierung + benigner Reset-Push; Cooldown =
    Rate-Limit (kein zweiter Reset-Sturm im Fenster)."""

    PORT = 19965
    CODE = "W29CD02"
    TOKEN = "w29-agent-token-beta"
    SESSION_ID = "w29-e2e-session-0003"

    @property
    def identity(self):
        return {"identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
                "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB}

    async def _handshake(self, session, base, headers, phone, agent,
                         session_id):
        """E2E-Handshake (Parität zur Re-Establishment-Klasse): hello →
        Agent → ack → Phone; liefert Phone-Peer + AGENT-Session zurück."""
        peer = _ph3_adapter.PhoneCryptoPeer("alpha", IK_A_PUB, SPK_A_PUB)
        hello = peer.make_hello(session_id)
        resp = await session.post(f"{base}/crypto_hello", json=hello,
                                 headers=headers)
        assert resp.status == 200
        hello_frame = await agent.receive_json(timeout=6)
        assert hello_frame["type"] == "crypto.hello"
        sess, ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
            hello_frame, self.identity)
        await agent.send_json(ack)
        await _recv_until(phone, "crypto.hello_ack", timeout=6)
        peer.consume_ack(ack)
        return peer, sess

    def test_streak_triggers_reset_and_cooldown_rate_limits(
            self, tmp_path, monkeypatch):
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT)
        base = f"http://127.0.0.1:{self.PORT}"
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)

                peer, _sess = await self._handshake(
                    session, base, headers, phone, agent, self.SESSION_ID)

                # ALT-Adapter-Simulation: N-1 Klartext-agent.status-Drops
                # (Downgrade-Guard verwirft, Streak zählt) — noch KEIN Reset.
                def status_frame():
                    return {"type": "agent.status", "v": 1, "agent_id": "alpha",
                            "working": True,
                            "started_at": int(time.time() * 1000)}

                for i in range(9):
                    await agent.send_json(status_frame())
                reset = None
                deadline = time.monotonic() + 1.5
                while time.monotonic() < deadline:
                    try:
                        frame = await phone.receive_json(timeout=0.4)
                    except asyncio.TimeoutError:
                        break
                    if frame.get("type") == "crypto.session_reset":
                        reset = frame
                        break
                assert reset is None, (
                    "9 Drops (< Schwelle 10) dürfen NOCH keinen Reset auslösen")

                # 10. Drop = Schwelle → Invalidierung + benigner Reset-Push.
                await agent.send_json(status_frame())
                reset = await _recv_until(phone, "crypto.session_reset", timeout=6)
                assert reset["session_id"] == self.SESSION_ID
                assert reset["reason"] == "agent-session-lost"

                # Heilungsnachweis (Parität SIRS-01: 'Cleartext bis zur
                # nächsten hello erlaubt'): nach der Invalidierung ist der
                # Downgrade-Guard OFFEN (keine Session mehr) → Klartext-
                # Status kommt an der App an — die Blindheit ist beendet,
                # OHNE Klartext-Fallback für enc-Pflicht-Frames.
                await agent.send_json(status_frame())
                got = await _recv_until(phone, "agent.status", timeout=6)
                assert got["working"] is True

                # ── Cooldown-Beweis (Reset-DoS-Gegenmittel): FRISCHER
                # Handshake (Session 2), dann 15 weitere Klartext-Drops —
                # der Streak würde die Schwelle erneut reißen, der Cooldown
                # blockt die zweite Invalidierung im 60-s-Fenster.
                new_session_id = "w29-e2e-session-0004"
                peer2, sess2 = await self._handshake(
                    session, base, headers, phone, agent, new_session_id)
                for _ in range(15):
                    await agent.send_json(status_frame())
                saw_second = False
                deadline = time.monotonic() + 1.5
                while time.monotonic() < deadline:
                    try:
                        frame = await phone.receive_json(timeout=0.4)
                    except asyncio.TimeoutError:
                        break
                    if frame.get("type") == "crypto.session_reset":
                        saw_second = True
                        break
                assert not saw_second, (
                    "Cooldown verletzt — Invalidierung darf im 60-s-Fenster "
                    "nicht erneut feuern (Reset-DoS-Gegenmittel)")

                # Und die frische Session ÜBERLEBT den Drop-Sturm: enc-Frame
                # (Label-Wechsel = Transition, geht durch den Dedup-Band)
                # nachweisbar am Phone.
                mirror = {"working": True, "started_at": int(time.time() * 1000),
                          "label": "Cooldown-Probelauf"}
                enc = sess2.encrypt_frame(
                    "agent.status.enc", "", dict(mirror), clear=dict(mirror))
                await agent.send_json(enc)
                got_enc = await _recv_until(phone, "agent.status.enc", timeout=6)
                assert got_enc["session_id"] == new_session_id
                assert peer2.decrypt_frame(got_enc)["working"] is True

                await agent.close()
                await phone.close()

        asyncio.run(scenario())


class TestW29AdapterSessionsEmit:
    """Adapter-Seite: _emit_agent_sessions meldet die In-Memory-Wahrheit
    (Mock-WS genügt hier — der Relay-Weg ist oben In-Process bewiesen)."""

    def _make_adapter(self):
        # _cfg liest Lowercase-Keys (extra.get(env_var.lower()))
        adapter = _ph3_adapter.FlipsiBridgeChatAdapter({
            "flipsi_relay_url": "ws://127.0.0.1:1/x",
            "flipsi_agent_token": "t",
            "flipsi_agent_id": "alpha",
            "flipsi_allowed_devices": "",
        })
        sent = []

        class _FakeWS:
            async def send_str(self, raw):
                sent.append(json.loads(raw))

        adapter._ws = _FakeWS()
        adapter._connected = True
        return adapter, sent

    def test_fresh_adapter_reports_zero_sessions(self):
        """Neustart-Fall: leere Session-Map → count=0, sessions=[]."""
        import asyncio

        adapter, sent = self._make_adapter()
        asyncio.run(adapter._emit_agent_sessions())
        assert len(sent) == 1
        env = sent[0]
        assert env["type"] == "agent.sessions"
        assert env["agent_id"] == "alpha"
        assert env["count"] == 0
        assert env["sessions"] == []

    def test_adapter_with_session_reports_it(self):
        """Laufender Prozess: etablierte Session wird mit ihrer ID gemeldet
        (der Relay behält sie dann — kein falscher Reset je Reconnect)."""
        import asyncio

        adapter, sent = self._make_adapter()
        hello = {
            "type": "crypto.hello", "v": 1,
            "session_id": "sess-emit-0001", "agent_id": "alpha",
            "ik_pub": "11" * 32, "ek_pub": "22" * 32, "spk_pub": "33" * 32,
        }
        # respond_to_hello baut die Session; wir legen sie in die Map, wie
        # es _handle_crypto_hello tut (device_key = Registry-Anker).
        sess, _ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
            hello, {"identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
                    "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB})
        adapter._crypto_sessions["device-1"] = sess
        adapter._crypto_session = sess

        asyncio.run(adapter._emit_agent_sessions())
        assert len(sent) == 1
        env = sent[0]
        assert env["type"] == "agent.sessions"
        assert env["count"] == 1
        assert env["sessions"] == ["sess-emit-0001"]

    def test_emit_is_fail_soft_without_ws(self):
        """Ohne WS wirft die Meldung NIE (fail-soft, Verband connect())."""
        import asyncio

        adapter, _ = self._make_adapter()

        class _BrokenWS:
            async def send_str(self, raw):
                raise RuntimeError("WS tot")

        adapter._ws = _BrokenWS()
        asyncio.run(adapter._emit_agent_sessions())  # darf nicht werfen

    def test_relay_allowlist_and_dispatch_wired(self):
        """EMIT-ALLOWLIST-GEGENCHECK: agent.sessions steht in der Relay-
        Allowlist UND hat einen Dispatch-Zweig (Allowlist ≠ Zustellung!)."""
        import inspect
        from tools import android_relay

        assert "agent.sessions" in android_relay._AGENT_FRAME_TYPES
        src = inspect.getsource(android_relay._on_agent_message)
        assert 'msg_type == "agent.sessions"' in src, (
            "agent.sessions ohne Dispatch-Zweig — der Frame stirbt im "
            "Presence-Fall-Through STILL (ALLOWLIST ≠ ZUSTELLUNG)")
        # EIGENER Rate-Bucket (nie geteilt mit chat.reply):
        hsrc = inspect.getsource(android_relay._handle_agent_sessions)
        assert "agentsessions:" in hsrc, (
            "agent.sessions braucht einen EIGENEN Rate-Bucket "
            "(RELAY-FRAME-GUARDS (a))")

    def test_report_cap_live_coupled_to_sessions_cap(self, monkeypatch):
        """W29-G8 (SUB-G, Jäger D3): Report-Cap = LIVE die Map-Cap —
        9 Sessions bei erhöhtem B3_SESSIONS_CAP (9) werden ALLE gemeldet
        (count == len == 9), statt an der alten hartkodierten 8er-Kappe
        still zu kappen (count=9, ids=8 → Relay-Über-Invalidierung)."""
        import asyncio

        monkeypatch.setattr(_ph3_adapter, "B3_SESSIONS_CAP", 9)
        adapter, sent = self._make_adapter()
        for i in range(9):
            hello = {
                "type": "crypto.hello", "v": 1,
                "session_id": f"sess-live-{i:02d}", "agent_id": "alpha",
                "ik_pub": "11" * 32, "ek_pub": "22" * 32, "spk_pub": "33" * 32,
            }
            sess, _ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
                hello, {"identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
                        "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB})
            adapter._crypto_sessions[f"device-{i}"] = sess

        asyncio.run(adapter._emit_agent_sessions())
        assert len(sent) == 1
        env = sent[0]
        assert env["count"] == 9, env
        assert len(env["sessions"]) == 9, (
            f"LIVE-Kopplung verletzt: nur {len(env['sessions'])} von 9 "
            "gemeldet — eine gekappte Liste (count != len) über-"
            "invalidiert am Relay lebende Sessions (Jäger D3)")
        assert env["sessions"][0] == "sess-live-00"

        # Gegenprobe Default-Welt (Cap 8): 8 Sessions → vollständig gemeldet:
        monkeypatch.setattr(_ph3_adapter, "B3_SESSIONS_CAP", 8)
        adapter2, sent2 = self._make_adapter()
        for i in range(8):
            hello = {
                "type": "crypto.hello", "v": 1,
                "session_id": f"sess-def-{i:02d}", "agent_id": "alpha",
                "ik_pub": "11" * 32, "ek_pub": "22" * 32, "spk_pub": "33" * 32,
            }
            sess, _ack = _ph3_adapter.AgentCryptoSession.respond_to_hello(
                hello, {"identity_priv": IK_A_PRIV, "identity_pub": IK_A_PUB,
                        "prekey_priv": SPK_A_PRIV, "prekey_pub": SPK_A_PUB})
            adapter2._crypto_sessions[f"device-{i}"] = sess
        asyncio.run(adapter2._emit_agent_sessions())
        env2 = sent2[0]
        assert env2["count"] == 8 and len(env2["sessions"]) == 8, env2

    def test_downgrade_guards_count_streak(self):
        """Streak-Zähler hängt an ALLEN Downgrade-Guards (Stichprobe über
        den Quelltext): die Guard-Helfer-Nutzung statt des nackten
        _agent_has_e2e_session-Direktaufrufs."""
        import pathlib
        text = pathlib.Path(
            _w29_os.path.join(_w29_os.path.dirname(_w29_os.path.abspath(
                __file__)), "..", "tools", "android_relay.py")
        ).read_text(encoding="utf-8")
        assert "async def _plaintext_drop_guarded" in text
        # Die zwei HTTP-Routen + die WS-Guards laufen alle durch den Helfer:
        assert text.count("if await _plaintext_drop_guarded(") >= 14, (
            "Downgrade-Guards müssen durch _plaintext_drop_guarded zählen")
        assert "if await _agent_has_e2e_session(state, agent_id):" not in text, (
            "verbleibende Direktaufrufe zählten nicht in den Streak")


class TestW29AgentOfflinePush:
    """P-3b (§W19-Verband): Agent-WS weg → ehrlicher working=false-Stand +
    Sub-Slot-Entlass an bereits VERBUNDENE Geräte (Offline-Lüge geschlossen).

    Frame-Vertrag aus dem ECHTEN App-Code gelesen (AgentStatusRules):
    working=false ohne sub = Haupt-Status 'fertig'; sub + end=true entfernt
    den Slot je sub.id. Kein neuer Frame-Typ — Handler + Dispatch existieren.
    """

    PORT = 19970
    CODE = "W29CD03"
    TOKEN = "w29-agent-token-gamma"

    def test_offline_pushes_working_false_and_slot_ends(
            self, tmp_path, monkeypatch):
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT)
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)

                # Agent arbeitet: Haupt-Status working=true (Label-Verband)
                # + EIN offener Sub-Agent-Slot.
                await agent.send_json({
                    "type": "agent.status", "v": 1, "agent_id": "alpha",
                    "working": True, "started_at": int(time.time() * 1000),
                    "label": "Sucht im Web"})
                got = await _recv_until(phone, "agent.status", timeout=6)
                assert got["working"] is True
                sub_id = "sub-abc123"
                await agent.send_json({
                    "type": "agent.status", "v": 1, "agent_id": "alpha",
                    "working": True, "started_at": int(time.time() * 1000),
                    "sub": {"id": sub_id, "name": "Code Aufgaben"}})
                got = await _recv_until(phone, "agent.status", timeout=6)
                assert got["sub"]["id"] == sub_id

                # Agent-WS stirbt (Crash/Restart) → ehrlicher Offline-Stand
                # an das VERBUNDENE Gerät: Presence zuerst, dann working=false
                # (Haupt) + Slot-Entlass (sub + end=true).
                await agent.close()
                state_frame = await _recv_until(phone, "relay.state", timeout=6)
                alpha = next(a for a in state_frame.get("agents", [])
                             if a.get("agent_id") == "alpha")
                assert alpha.get("online") is False

                main = await _recv_until(phone, "agent.status", timeout=6)
                assert main["working"] is False, (
                    "Offline-Lüge: das Gerät darf nach dem Agent-Tod NICHT "
                    "'arbeitet …' weiter anzeigen")
                assert "sub" not in main

                end = await _recv_until(phone, "agent.status", timeout=6)
                assert end["sub"]["id"] == sub_id, (
                    "offene Sub-Slots müssen je end=true entlassen werden")
                assert end["end"] is True

                # Kein weiterer Status-Frame nach dem ehrlichen Stand.
                saw_more = False
                deadline = time.monotonic() + 1.0
                while time.monotonic() < deadline:
                    try:
                        frame = await phone.receive_json(timeout=0.4)
                    except asyncio.TimeoutError:
                        break
                    if frame.get("type") == "agent.status":
                        saw_more = True
                        break
                assert not saw_more

                await phone.close()

        asyncio.run(scenario())

    def test_offline_without_work_sends_no_status_frames(
            self, tmp_path, monkeypatch):
        """Agent war nie als arbeitend gemeldet (kein Band, keine Slots) →
        KEIN synthetischer Status-Push (nur Presence)."""
        import asyncio
        import aiohttp

        monkeypatch.setenv("ANDROID_RELAY_CONFIG",
                           _write_config(tmp_path, self.TOKEN))
        start_relay(pairing_code=self.CODE, port=self.PORT + 1)
        headers = {"Authorization": f"Bearer {self.CODE}"}

        async def scenario():
            async with aiohttp.ClientSession() as session:
                phone = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 1}/ws", headers=headers)
                await _drain_phone_state_frame(phone)
                agent = await session.ws_connect(
                    f"ws://127.0.0.1:{self.PORT + 1}/agent_ws",
                    headers={"Authorization": f"Bearer {self.TOKEN}"})
                await _recv_until(phone, "relay.state", timeout=6)
                await agent.close()
                await _recv_until(phone, "relay.state", timeout=6)
                saw_status = False
                deadline = time.monotonic() + 1.0
                while time.monotonic() < deadline:
                    try:
                        frame = await phone.receive_json(timeout=0.4)
                    except asyncio.TimeoutError:
                        break
                    if frame.get("type") == "agent.status":
                        saw_status = True
                        break
                assert not saw_status, (
                    "ohne je gesehenen Arbeitsstand gibt es nichts ehrlich "
                    "zu räumen — kein Push")
                await phone.close()

        asyncio.run(scenario())


class TestW29G6StreakAging:
    """W29-G6 (SUB-G, Jäger F3/deepseek): der Klartext-Streak ALTERT —
    Alt-Drops verfallen über _PLAINTEXT_DROP_WINDOW_S, statt EWIG zu
    zählen (vorher: 9 Übergangs-Drops + EIN Randfall-Monat später riss
    die Voll-Invalidierung). Der Reset bei der Invalidierung selbst
    existiert (Z. _note_plaintext_downgrade_drop) — J2-D2 (mistral,
    'Cooldown ohne Reset') ist damit FALSCHBEFUND, nur dokumentiert."""

    def _state(self):
        import asyncio
        from tools.android_relay import _RelayState
        state = _RelayState(pairing_code="W29G6CD", port=19999)
        # broker_lock wird erst von start_relay() belegt — der Unit-Weg
        # (kein Server) setzt ihn selbst, _invalidate_agent_sessions
        # braucht ihn unter dem Schwellen-Wurf.
        state.broker_lock = asyncio.Lock()
        return state

    def test_nine_drops_then_long_pause_single_drop_no_invalidation(self):
        """9 Drops, Pause > Fenster, 1 Drop → KEINE Invalidierung: der
        Streak startet neu (count 9 → verfallen → 1)."""
        import asyncio
        from tools.android_relay import (
            _note_plaintext_downgrade_drop as note,
            _PLAINTEXT_DOWNGRADE_STREAK, _PLAINTEXT_DROP_WINDOW_S,
        )
        state = self._state()
        agent_id = "alpha"
        assert _PLAINTEXT_DOWNGRADE_STREAK >= 10

        async def scenario():
            for _ in range(_PLAINTEXT_DOWNGRADE_STREAK - 1):
                await note(state, agent_id, "agent.status")
            assert state.agent_plaintext_drops[agent_id] == _PLAINTEXT_DOWNGRADE_STREAK - 1
            assert state.agent_downgrade_invalidate_ts.get(agent_id, 0.0) == 0.0, (
                "9 Drops (< Schwelle) dürfen die Invalidierung noch nicht feuern")
            # Pause: der letzte Drop liegt länger als das Fenster zurück …
            state.agent_plaintext_drop_ts[agent_id] = (
                time.monotonic() - _PLAINTEXT_DROP_WINDOW_S - 10.0)
            # … ein EINZELNER neuer Drop startet den Streak NEU:
            await note(state, agent_id, "cron.status")
            assert state.agent_plaintext_drops[agent_id] == 1, (
                "Alt-Drops müssen nach dem Fenster verfallen (Streak = Burst)")
            assert state.agent_downgrade_invalidate_ts.get(agent_id, 0.0) == 0.0, (
                "verfallener Streak + 1 Drop darf KEINE Invalidierung reißen")

        asyncio.run(scenario())

    def test_dense_burst_still_invalidates(self):
        """Gegenprobe: DICHTE Drops (innerhalb des Fensters) reißen die
        Schwelle weiter — die Invalidierung selbst (der echte Session-
        Verlust) bleibt sofort wirksam."""
        import asyncio
        from tools.android_relay import (
            _note_plaintext_downgrade_drop as note,
            _PLAINTEXT_DOWNGRADE_STREAK,
        )
        state = self._state()
        agent_id = "beta"

        async def scenario():
            for _ in range(_PLAINTEXT_DOWNGRADE_STREAK):
                await note(state, agent_id, "agent.status")
            assert state.agent_downgrade_invalidate_ts[agent_id] > 0.0, (
                "dichter Burst muss die Invalidierung feuern (Burst-Semantik)")
            assert state.agent_plaintext_drops[agent_id] == 0, (
                "Zähler-Reset bei der Invalidierung existiert (J2-D2-FALSCH-"
                "BEFUND: der Cooldown-Return allein lässt den Streck NICHT "
                "nachladen — die Schwelle räumt den Zähler)")

        asyncio.run(scenario())


class TestW29G4HelloInFlightGrace:
    """W29-G4 (SUB-G, Jäger F2/deepseek): der agent.sessions-Diff darf
    Hello-in-Flight-Sessions NICHT invalidieren — eine UNBESTÄTIGTE
    Session (hello gespoolt/gesendet, hello_ack noch nicht verarbeitet)
    kann der Adapter noch gar nicht kennen: der Relay flusht die Agent-
    Queue beim Reconnect VOR dem Message-Loop, der Connect-Bericht läuft
    also VOR der hello_ack-Verarbeitung. Grace = nur_acked (In-Flight-
    Definition), plus Count-vs-Liste-Gate (konsistente Meldung sonst
    fail-safe ohne Diff)."""

    def _state(self):
        import asyncio
        from tools.android_relay import _RelayState
        state = _RelayState(pairing_code="W29G4CD", port=19998)
        state.broker_lock = asyncio.Lock()
        return state

    def _session(self, state, sid, acked, device_id):
        state.crypto_sessions[sid] = {
            "agent_id": "alpha", "device_id": device_id,
            "ts": time.time(), "acked": acked,
        }

    def _report(self, state, count, sessions):
        import asyncio
        from tools.android_relay import _handle_agent_sessions
        asyncio.run(_handle_agent_sessions(
            state, "alpha",
            {"type": "agent.sessions", "v": 1, "agent_id": "alpha",
             "count": count, "sessions": sessions}))

    def test_inflight_hello_survives_restart_report(self):
        """Kern-Race: gespoolter hello im Broker (UNBESTÄTIGT), Adapter-
        Restart-Bericht (count=0) — die alte BESTÄTIGTE Session fliegt
        (P0a-Kernfall bleibt), die junge in-flight-Session bleibt."""
        state = self._state()
        self._session(state, "sess-old-acked", True, "devA")
        self._session(state, "sess-new-inflight", False, "devB")
        self._report(state, 0, [])
        assert "sess-old-acked" not in state.crypto_sessions, (
            "bestätigte, nicht mehr gemeldete Session muss invalidiert "
            "bleiben (P0a-Kernfall)")
        assert "sess-new-inflight" in state.crypto_sessions, (
            "Hello-in-Flight-Grace verletzt: der Adapter kann die junge "
            "Session noch nicht kennen — der Diff riss sie beim Reconnect "
            "STILL (Phone verliert E2E, Handshake-Churn)")

    def test_inflight_survives_partial_report_too(self):
        """Bericht meldet die BESTÄTIGTE weiter (keep): beide leben —
        die unbestätigte bleibt trotz fehlender Meldung (Grace)."""
        state = self._state()
        self._session(state, "sess-old-acked", True, "devA")
        self._session(state, "sess-new-inflight", False, "devB")
        self._report(state, 1, ["sess-old-acked"])
        assert "sess-old-acked" in state.crypto_sessions
        assert "sess-new-inflight" in state.crypto_sessions

    def test_inconsistent_count_list_no_diff(self):
        """Jäger-F2/D3-Gate: count != len(sessions) (gekappte Meldung) →
        KEIN Diff — Über-Invalidierung ist fail-safe verboten."""
        state = self._state()
        for i in range(8):
            self._session(state, f"sess-{i:02d}", True, f"dev{i}")
        self._session(state, "sess-08", False, "dev8")
        # count=9, aber nur 8 IDs gemeldet (D3-Report-Kappungs-Welt):
        self._report(state, 9, [f"sess-{i:02d}" for i in range(8)])
        assert len(state.crypto_sessions) == 9, (
            "inkonsistente Meldung darf NICHTS invalidieren — alle 9 "
            "Sessions (auch die 8 bestätigten, nicht gemeldeten) bleiben")


class TestW29G1TargetedResetUnit:
    """W29-G1 (SUB-G, Jäger minimax Fund 1) — isolierter Runtime-Proof am
    State: der Reset-Push einer invalidierten Session läuft GEZIELT an das
    Gerät der Session (targets statt Broadcast). Vorher: die Session war VOR
    dem Push gepoppt → das session_id-Routing fand sie nie → Broadcast an
    ALLE Geräte — ein UNBETEILIGTES Gerät räumte seine LEBENDE Session ab
    (App: cryptoSessions.remove(agentId) + Ungelesen-Sweep) UND der Reset
    wurde PERSISTENT in JEDE Gerät-Outbox gespoolt."""

    def _state(self):
        import asyncio
        from tools.android_relay import _RelayState
        state = _RelayState(pairing_code="W29G1CD", port=19997)
        state.broker_lock = asyncio.Lock()
        return state

    def _fake_device(self, state, device_id):
        from tools.android_relay import _PhoneSlot

        class _FakeWS:
            def __init__(self):
                self.sent = []
                self.closed = False

            async def send_json(self, frame):
                self.sent.append(frame)

            def force_close(self):
                self.closed = True

        ws = _FakeWS()
        state.devices[device_id] = _PhoneSlot(ws, device_id)
        return ws

    def _session(self, state, sid, device_id, acked=True):
        state.crypto_sessions[sid] = {
            "agent_id": "alpha", "device_id": device_id,
            "ts": time.time(), "acked": acked,
        }

    def _report(self, state, count, sessions):
        import asyncio
        from tools.android_relay import _handle_agent_sessions
        asyncio.run(_handle_agent_sessions(
            state, "alpha",
            {"type": "agent.sessions", "v": 1, "agent_id": "alpha",
             "count": count, "sessions": sessions}))

    def test_reset_reaches_only_the_dead_sessions_device(self):
        """2 Geräte / 1 Agent: Reset für devA/sessA geht NUR an devA —
        devB (lebende, gemeldete Session) bekommt KEINEN Reset."""
        state = self._state()
        fake_a = self._fake_device(state, "dev-a")
        fake_b = self._fake_device(state, "dev-b")
        self._session(state, "sess-a", "dev-a")
        self._session(state, "sess-b", "dev-b")
        # Adapter meldet NUR sess-b (sess-a ist agent-seitig tot):
        self._report(state, 1, ["sess-b"])
        resets_a = [f for f in fake_a.sent if f.get("type") == "crypto.session_reset"]
        resets_b = [f for f in fake_b.sent if f.get("type") == "crypto.session_reset"]
        assert len(resets_a) == 1, (
            f"devA muss den Reset für SEINE tote Session bekommen: {fake_a.sent}")
        assert resets_a[0]["session_id"] == "sess-a"
        assert resets_a[0]["device_id"] == "dev-a"
        assert resets_a[0]["reason"] == "agent-session-lost"
        assert not resets_b, (
            f"BROADCAST-Rückfall: devB (lebende Session) bekam den Reset "
            f"für devA mit: {fake_b.sent}")
        # Broker-Wahrheit: die tote Session weg, die gemeldete bleibt:
        assert "sess-a" not in state.crypto_sessions
        assert "sess-b" in state.crypto_sessions

    def test_reset_without_device_discarded_not_broadcast(self, caplog):
        """Session OHNE device_id (Legacy-Eintrag): Reset-Push VERWORFEN +
        Warnung — KEIN Broadcast an alle Geräte (Steuer-Reset ist nie
        Broadcast-Rahmenwert)."""
        import logging
        state = self._state()
        fake_a = self._fake_device(state, "dev-a")
        fake_b = self._fake_device(state, "dev-b")
        self._session(state, "sess-legacy", None)
        with caplog.at_level(logging.WARNING, logger="android_relay"):
            self._report(state, 0, [])
        assert "sess-legacy" not in state.crypto_sessions, (
            "die invalidierte Session muss aus dem Broker geräumt bleiben")
        assert not fake_a.sent and not fake_b.sent, (
            f"ohne Ziel-Gerät darf KEIN Reset an irgendjemanden gehen "
            f"(Verwurf statt Broadcast): A={fake_a.sent} B={fake_b.sent}")
        assert any("ohne Ziel-Gerät" in rec.getMessage()
                   for rec in caplog.records), (
            "der Verwurf muss sichtbar warnen (Betriebs-Blindheit)")


class TestW29G9DeliverSendTimeout:
    """W29-G9 (SUB-G, Jäger F4, PRE-EXISTING — bewusst GEFIXT): _deliver_locked
    sendete UN GEBUNDEN unter dem broker_lock — ein steckender Consumer
    hielt den GESAMTEN Broker endlos (HoL: Session-Broker, Live-Delivery und
    Spool-Flush am selben Lock; der Replay-Fix d138a76 band nur einen der
    drei Wege). Jetzt: wait_for + force_close (Parität zum Replay-Pfad),
    großzügiger Timeout _PHONE_DELIVER_SEND_TIMEOUT_S = 5 s (Mobil-Netz)."""

    def _state(self):
        import asyncio
        from tools.android_relay import _RelayState
        state = _RelayState(pairing_code="W29G9CD", port=19996)
        state.broker_lock = asyncio.Lock()
        return state

    def _stuck_ws(self, state, device_id):
        import asyncio
        from tools.android_relay import _PhoneSlot

        class _StuckWS:
            def __init__(self):
                self.sent = []
                self.closed = False
                self.force_closed = 0

            async def send_json(self, frame):
                # steckender Socket: druckt NIE (Volldruck-Verstopfung)
                await asyncio.sleep(3600)

            def force_close(self):
                self.force_closed += 1
                self.closed = True

        ws = _StuckWS()
        state.devices[device_id] = _PhoneSlot(ws, device_id)
        return ws

    def _live_ws(self, state, device_id):
        import asyncio
        from tools.android_relay import _PhoneSlot

        class _LiveWS:
            def __init__(self):
                self.sent = []
                self.closed = False

            async def send_json(self, frame):
                self.sent.append(frame)

            def force_close(self):
                self.closed = True

        ws = _LiveWS()
        state.devices[device_id] = _PhoneSlot(ws, device_id)
        return ws

    def test_stuck_socket_times_out_forces_close_spool_stays(self, monkeypatch):
        import asyncio
        from tools import android_relay as relay
        monkeypatch.setattr(relay, "_PHONE_DELIVER_SEND_TIMEOUT_S", 0.05)
        state = self._state()
        stuck = self._stuck_ws(state, "dev-stuck")

        async def scenario():
            delivered = await relay._deliver_locked(
                state, {"type": "chat.event", "v": 1, "msg_id": "m1"},
                spool=True, targets=["dev-stuck"])
            return delivered

        started = time.monotonic()
        delivered = asyncio.run(scenario())
        elapsed = time.monotonic() - started
        assert elapsed < 2.0, (
            f"steckender Socket blockierte {elapsed:.1f}s — HoL des ganzen "
            "Brokers (vor dem Fix: unbegrenzt)")
        assert stuck.force_closed == 1 and stuck.closed, (
            "Timeout MUSS den steckenden Socket force-closen (fail-secure)")
        assert delivered is False, "an den steckenden Socket ging nichts raus"
        # Spool-Verlust ausgeschlossen: der Outbox-Eintrag bleibt (Reconnect-
        # Flush liefert nach) — SEC-W1 W1C-1-Verband.
        bucket = state.device_outbox.get("dev-stuck")
        assert bucket, "Outbox-Bucket muss existieren"
        assert any(msg.get("msg_id") == "m1" for _ts, msg in bucket), (
            "der Timeout darf das Frame NICHT aus der Outbox nehmen")

    def test_stuck_device_does_not_starve_neighbors(self, monkeypatch):
        """HoL-Heilung: der steckende Consumer blockiert die Zustellung an
        das NACHBAR-Gerät nicht mehr (Broadcast läuft weiter)."""
        import asyncio
        from tools import android_relay as relay
        monkeypatch.setattr(relay, "_PHONE_DELIVER_SEND_TIMEOUT_S", 0.05)
        state = self._state()
        stuck = self._stuck_ws(state, "dev-stuck")
        neighbor = self._live_ws(state, "dev-ok")
        frame = {"type": "chat.event", "v": 1, "msg_id": "m2"}

        async def scenario():
            # targets=None → Broadcast an ALLE bekannten Geräte:
            return await relay._deliver_locked(state, frame, spool=True)

        delivered = asyncio.run(scenario())
        assert delivered is True, "der NACHBAR muss beliefert werden"
        assert neighbor.sent and neighbor.sent[0]["msg_id"] == "m2", (
            "HoL: der steckende Socket darf die Nachbar-Zustellung nicht "
            "verhungern lassen")
        assert neighbor.closed is False
        assert stuck.closed is True, "der Stecker selbst wird geschlossen"


class TestW29B1FlushPhoneOutboxSendTimeout:
    """W29-B1 (Jäger W29-B1, PRE-EXISTING — bewusst GEFIXT): _flush_phone_outbox
    sendete UN GEBUNDEN unter dem broker_lock — der DRITTE HoL-Weg am selben
    Lock (Replay-Fix d138a76 band den Session-Broker, G9/_deliver_locked die
    Live-Delivery, der Flush-Loop blieb offen). Jetzt: wait_for
    (_PHONE_DELIVER_SEND_TIMEOUT_S, Parität zum Live-Pfad) + force_close +
    Rest INKLUSIVE des aktuellen Frames zurück in die Queue (Queue-Verbatim,
    kein Spool-Verlust — Zustellung über den Reconnect-Flush)."""

    def _state(self):
        import asyncio
        from tools.android_relay import _RelayState
        state = _RelayState(pairing_code="W29B1CD", port=19997)
        state.broker_lock = asyncio.Lock()
        return state

    @staticmethod
    def _stuck_ws_cls():
        import asyncio

        class _StuckWS:
            def __init__(self):
                self.sent = []
                self.force_closed = 0
                self.closed = False
                self.stuck_after = 0  # 0 = sofort steckend; N = erst ab N+1. Send

            async def send_json(self, frame):
                if self.stuck_after == 0 or len(self.sent) >= self.stuck_after:
                    # steckender Socket: druckt NIE (Volldruck-Verstopfung) —
                    # der Frame ist danach NIE 'rausgegangen'.
                    await asyncio.sleep(3600)
                self.sent.append(frame)

            def force_close(self):
                self.force_closed += 1
                self.closed = True

        return _StuckWS

    def _seed(self, state, device_id=None, n=3):
        from tools import android_relay as relay
        bucket = (relay._device_bucket(state, device_id)
                  if device_id is not None else state.fallback_outbox)
        for i in range(n):
            bucket.append((time.time(), {
                "type": "chat.event.enc", "v": 1, "msg_id": f"m{i}"}))
        return bucket

    def _slot(self, state, device_id, ws):
        from tools.android_relay import _PhoneSlot
        state.devices[device_id] = _PhoneSlot(ws, device_id)

    def test_stuck_socket_times_out_force_close_queue_verbatim(self, monkeypatch):
        import asyncio
        from tools import android_relay as relay
        monkeypatch.setattr(relay, "_PHONE_DELIVER_SEND_TIMEOUT_S", 0.05)
        state = self._state()
        ws = self._stuck_ws_cls()()
        self._slot(state, "dev-stuck", ws)
        self._seed(state, "dev-stuck", n=3)

        started = time.monotonic()
        asyncio.run(relay._flush_phone_outbox(state, "dev-stuck"))
        elapsed = time.monotonic() - started
        assert elapsed < 2.0, (
            f"steckender Socket blockierte den Flush {elapsed:.1f}s — "
            "HoL am broker_lock (vor dem Fix: unbegrenzt)")
        assert ws.force_closed == 1 and ws.closed, (
            "Timeout MUSS den steckenden Socket force-closen (fail-secure)")
        # Queue-Verbatim: Rest INKLUSIVE des aktuellen Frames bleibt, FIFO-
        # Reihenfolge erhalten (Spool-Verlust ausgeschlossen).
        bucket = state.device_outbox.get("dev-stuck")
        assert [msg for _ts, msg in bucket] == [
            {"type": "chat.event.enc", "v": 1, "msg_id": "m0"},
            {"type": "chat.event.enc", "v": 1, "msg_id": "m1"},
            {"type": "chat.event.enc", "v": 1, "msg_id": "m2"},
        ], f"gespoolte Frames verloren/re-sortiert: {bucket}"

    def test_live_prefix_drains_timeout_requeues_current_and_rest(
            self, monkeypatch):
        import asyncio
        from tools import android_relay as relay
        monkeypatch.setattr(relay, "_PHONE_DELIVER_SEND_TIMEOUT_S", 0.05)
        state = self._state()
        ws = self._stuck_ws_cls()()  # m0 läuft, ab m1 steckend
        ws.stuck_after = 1
        self._slot(state, "dev-stuck", ws)
        self._seed(state, "dev-stuck", n=3)

        asyncio.run(relay._flush_phone_outbox(state, "dev-stuck"))
        assert [msg for msg in ws.sent if msg.get("msg_id")] == [
            {"type": "chat.event.enc", "v": 1, "msg_id": "m0"}], (
            "nur das Live-Front darf rausgehen")
        assert ws.force_closed == 1, "steckender Socket wird force-closed"
        bucket = state.device_outbox.get("dev-stuck")
        assert [msg.get("msg_id") for _ts, msg in bucket] == ["m1", "m2"], (
            "Timeout-Zweig muss INKLUSIVE des aktuellen Frames (m1) und den "
            "Rest (m2) zurücklegen — FIFO erhalten")

    def test_fallback_bucket_path_same_binding(self, monkeypatch):
        """Parität: der Fallback-Bucket-Weg (device_id=None, state.phone_ws)
        trägt denselben Timeout + Re-Queue-Verbatim."""
        import asyncio
        from tools import android_relay as relay
        monkeypatch.setattr(relay, "_PHONE_DELIVER_SEND_TIMEOUT_S", 0.05)
        state = self._state()
        ws = self._stuck_ws_cls()()
        state.phone_ws = ws
        self._seed(state, device_id=None, n=2)

        started = time.monotonic()
        asyncio.run(relay._flush_phone_outbox(state))
        elapsed = time.monotonic() - started
        assert elapsed < 2.0, "Fallback-Weg: unbegrenztes Await nach dem Fix"
        assert ws.force_closed == 1 and ws.closed
        remaining = [msg.get("msg_id") for _ts, msg in state.fallback_outbox]
        assert remaining == ["m0", "m1"], (
            f"Fallback-Verbatim: beide Frames bleiben gespoolt, got {remaining}")

    def test_flush_send_source_is_bound(self):
        """Statischer Spiegel-Beweis: der Flush-Loop ruft NOCH immer den ts-
        Refresh UND ist jetzt wait_for-gebunden an _PHONE_DELIVER_SEND_TIMEOUT_S."""
        import inspect
        from tools import android_relay as relay
        src = inspect.getsource(relay._flush_phone_outbox)
        assert "_refresh_enc_frame_ts" in src, "ts-Refresh bleibt (J3)"
        assert "asyncio.wait_for" in src, "Send ist wait_for-gebunden (B1)"
        assert "_PHONE_DELIVER_SEND_TIMEOUT_S" in src, (
            "Parität zum Live-Pfad: derselbe Timeout-Horizont")
        assert "force_close" in src, "Timeout → force_close (fail-secure)"
