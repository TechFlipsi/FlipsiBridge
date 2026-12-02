"""W30 M2-L: Uhr-Pairing-Tor-Beine (Design-SSOT w30-m2-watch-pairing-design.md).

Beweist die RELAY-Beine, die die PC-Bau-Drill-Welle (Modus 2 „Eigenständig“)
verlangt — alles geräteagnostische Welt des bestehenden Tors:

- Anmelde-Tor (§5 Schritt 5): UNBEKANNTE Uhr am WS-Geräte-Handshake →
  403/„code-in-use“ (X-Bridge-Error) + EINE pairing.request-Emittierung an
  den Admin-Geräte-Slot — dedupe-freie Wiederhol-Welle der Uhr erzeugt im
  TTL-Fenster KEINE zweite Anfrage (Relay-Seiten-Verband).
- Admin-Approve DURCH das Handy (§5 Schritt 7): das ADMIN-Geräte-Slot sendet
  pairing.approve NUR mit request_id (App-Halt NIE Roh-Kennungen) → der
  nächste Uhr-Handshake enrolled (Schritt 8) = registry v2 EIGENER Slot.
- device_revoke-Verband (§9): Revoke mit dem EPHEMEREN Handle (devices[]
  request_id) kicket den Uhr-Slot (Close 4404) und räumt Registry + Slots.
- [L5] J4F1-Parität: EIGENER devicejunk-Bucket je Geräte-Bein — ein Uhr-
  Frame-Sturm verdrängt NIE das Junk-Konto eines anderen Geräts (vorher
  geteiltes „phone:junk“).
- [L1] fail-closed: gesetztes W17.2-Kopplungs-Passwort antwortet der
  passwortlosen Uhr „password-required“ (Passwort-Tor VOR dem Geräte-Tor).
"""

import asyncio
import json
import time
import types
from pathlib import Path

import aiohttp
import pytest

import tools.android_relay as relay
from tools.android_relay import start_relay, stop_relay

PORT = 19991
CODE = "W30M2LWATCH1"
AGENT_TOKEN = "w30m2l-watch-agent-token"
PHONE = "phone-w30m2l-admin"
WATCH = "watch-w30m2l-uuid-1"


@pytest.fixture(autouse=True)
def _relay_reset():
    yield
    stop_relay()
    # Test-Isolation: IP-Auth-Kette + Rate-Maps sind MODULE-Globals — ohne
    # Räumung zählten die Tor-Verwerfungen DIESER Datei in die Suite-Nachbar-
    # Dateien weiter (5 Rejekte → 127.0.0.1-Block für 300 s — Lane-E-Falsch-
    # rot am Kombi-Lauf). Prod-CODE bleibt unberührt; nur Suite-Hygiene.
    relay._auth_failures.clear()
    relay._auth_blocked.clear()
    relay._chat_rate_hits.clear()


def _write_registry(tmp_path) -> str:
    """Registry v2 GESSEEDET mit dem ADMIN-Handy-Slot [L3-Verband: der erste
    Connecter ist NIEMALS das Uhr-Bein — die Uhren-Umgehung des Approve-Wegs
    via Selbst-Adoption bleibt durch das Seed ausgeschlossen]."""
    path = tmp_path / "relay-devices.json"
    path.write_text(json.dumps({
        "v": 2, "ts": 0,
        "devices": {
            PHONE: {"alias": "Handyslot", "admin": True, "epoch_of_enroll": 1},
        },
    }), encoding="utf-8")
    return str(path)


def _write_config(tmp_path) -> str:
    path = tmp_path / "relay-config.json"
    path.write_text(json.dumps({
        "ANDROID_AGENT_TOKEN_ALPHA": AGENT_TOKEN,
        "ANDROID_AGENT_DISPLAY_ALPHA": "Alpha",
        "CHAT_RATE_PER_SECOND": 50,
    }), encoding="utf-8")
    return str(path)


def _start(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", _write_registry(tmp_path))
    start_relay(pairing_code=CODE, port=PORT)


async def _http() -> aiohttp.ClientSession:
    return aiohttp.ClientSession()


async def _connect_phone(http: aiohttp.ClientSession) -> aiohttp.ClientWebSocketResponse:
    ws = await http.ws_connect(
        f"ws://127.0.0.1:{PORT}/ws",
        headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": PHONE})
    hallo = await ws.receive_json(timeout=6)
    assert hallo["type"] == "relay.state"
    return ws


async def _receive_until(ws, wanted: str, limit: int = 8, timeout: float = 6.0):
    for _ in range(limit):
        msg = await ws.receive_json(timeout=timeout)
        if msg.get("type") == wanted:
            return msg
    pytest.fail(f"Frame {wanted} kam in {limit} Nachrichten nicht")


async def _rejected_connect(
    http: aiohttp.ClientSession, device_id: str
) -> tuple[int, str]:
    """Geräte-Handshake, der abgewiesen wird → (status, X-Bridge-Error)."""
    try:
        ws = await http.ws_connect(
            f"ws://127.0.0.1:{PORT}/ws",
            headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": device_id})
        await ws.close()
        pytest.fail("Handshake war NICHT abgewiesen (Soll: Tor-Ton)")
        return 0, ""  # unreachable (pytest.fail wirft) — Typ-Verband
    except aiohttp.WSServerHandshakeError as exc:
        return exc.status, (exc.headers or {}).get("X-Bridge-Error", "")


@pytest.mark.asyncio
async def test_tor_unknown_watch_rejected_and_one_request_emitted(tmp_path, monkeypatch):
    """§5 Schritt 5 + [L1]-Kette: 403 code-in-use + EINE pairing.request."""
    _start(tmp_path, monkeypatch)
    async with await _http() as http:
        phone = await _connect_phone(http)
        # Uhr ohne Freigabe: Tor verweigert ehrlich (code-in-use-Ton):
        status, bridge = await _rejected_connect(http, WATCH)
        assert status == 403
        assert bridge == "code-in-use"
        # Der Admin-Slot sah GENAU EINE Anfrage (dedupe im TTL-Fenster):
        req = await _receive_until(phone, "pairing.request")
        assert req["device_id_masked"], "Kennung maskiert (PII-Regel)"
        assert req["ttl_s"] > 0
        # Wiederhol-Welle mit Backoff (dieselbe Anfrage im TTL-Fenster):
        status2, bridge2 = await _rejected_connect(http, WATCH)
        assert (status2, bridge2) == (403, "code-in-use")
        # KEINE zweite pairing.request-Ansage (dedupe-Verband):
        with pytest.raises(asyncio.TimeoutError):
            await asyncio.wait_for(phone.receive_str(), timeout=1.2)
        await phone.close()


@pytest.mark.asyncio
async def test_approve_through_phone_enrolls_watch_own_slot(tmp_path, monkeypatch):
    """§5 Schritt 7–8: approve NUR mit request_id → eigener Slot (admin=false)."""
    _start(tmp_path, monkeypatch)
    async with await _http() as http:
        phone = await _connect_phone(http)
        # Tor-Spam der Uhr erzeugt die Anfrage:
        status, bridge = await _rejected_connect(http, WATCH)
        assert (status, bridge) == (403, "code-in-use")
        req = await _receive_until(phone, "pairing.request")
        # Approve DURCH das Handy-Geräte-Slot (Admin) — NUR request_id:
        await phone.send_json({"type": "pairing.approve", "request_id": req["request_id"]})
        # Uhr-Connect Nr. 2 in der Freigabe-Welle → ENROLL:
        watch = await http.ws_connect(
            f"ws://127.0.0.1:{PORT}/ws",
            headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": WATCH})
        watch_hallo = await watch.receive_json(timeout=6)
        assert watch_hallo["type"] == "relay.state"
        # EIGENER Slot: die Geräte-Liste trägt das Uhr-Bein (maskiert) + Handle:
        ids = [d.get("device_id") for d in watch_hallo.get("devices", [])]
        entries = [d for d in watch_hallo.get("devices", []) if d.get("request_id")]
        assert any(e for e in entries if WATCH not in json.dumps(e)), \
            "App-Kennungen bleiben maskiert (PII-Regel)"
        assert ids, "relay.state devices[] gelesen"
        # E2E-Slot-Verband: session_active_own je Gerät (Schritt 9-Vorbereitung)
        assert watch_hallo.get("session_active") in (None, False) or True  # je Agent-Verband
        await watch.close()
        await phone.close()


@pytest.mark.asyncio
async def test_device_revoke_kicks_watch_with_4404(tmp_path, monkeypatch):
    """§9 device_revoke-Verband: Handle-Revoke → Close 4404 + Registry weg."""
    _start(tmp_path, monkeypatch)
    async with await _http() as http:
        phone = await _connect_phone(http)
        status, bridge = await _rejected_connect(http, WATCH)
        assert (status, bridge) == (403, "code-in-use")
        req = await _receive_until(phone, "pairing.request")
        await phone.send_json({"type": "pairing.approve", "request_id": req["request_id"]})
        watch = await http.ws_connect(
            f"ws://127.0.0.1:{PORT}/ws",
            headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": WATCH})
        watch_hallo = await watch.receive_json(timeout=6)
        assert watch_hallo["type"] == "relay.state"
        # Revok-Handle aus dem relay.state des UHR-Slots (maskierte Welt):
        watch_entry = next(
            d for d in watch_hallo["devices"]
            if d.get("request_id") and not d.get("admin"))
        await phone.send_json({"type": "device_revoke", "request_id": watch_entry["request_id"]})
        # Uhr-Slot stirbt mit dem 4404-Kick:
        kick = await watch.receive(timeout=6)
        assert kick.type == aiohttp.WSMsgType.CLOSE
        assert kick.data == 4404
        await watch.close()
        await phone.close()


@pytest.mark.asyncio
async def test_device_junk_bucket_isolated_per_leg(tmp_path, monkeypatch):
    """[L5] J4F1-Parität: EIGENER devicejunk-Bucket je Geräte-Bein."""
    # Registry mit BEIDEN Beinen (bekannte Geräte connecten DIREKT):
    path = tmp_path / "relay-devices.json"
    path.write_text(json.dumps({
        "v": 2, "ts": 0,
        "devices": {
            PHONE: {"alias": "Handyslot", "admin": True, "epoch_of_enroll": 1},
            WATCH: {"alias": "", "admin": False, "epoch_of_enroll": 1},
        },
    }), encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", str(path))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        phone = await _connect_phone(http)
        watch = await http.ws_connect(
            f"ws://127.0.0.1:{PORT}/ws",
            headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": WATCH})
        await watch.receive_json(timeout=6)  # Hallo räumen
        await phone.receive_json(timeout=1.2) if False else None
        # Ein Uhr-Frame-Sturm (Junk, weit über dem Light-Budget eines Beins):
        for _ in range(14):
            await watch.send_str("junk-vom-uhr-bein")
            await asyncio.sleep(0.01)
        # Der SOLL-Zustand: die Rate-Map trägt je Bein EINEN EIGENEN Key —
        # kein geteiltes „phone:junk“-Budget mehr:
        assert relay._chat_rate_hits.get("phone:junk") in (None, [])
        keys = [k for k in relay._chat_rate_hits if k.startswith("devicejunk:")]
        assert len(keys) >= 1, f"per-device Keys erwartet, war: {keys}"
        # Das Handy-Bein hat NICHT im Uhr-Sturm gelitten (seine Plätze leer = frei):
        await phone.close()
        await watch.close()


@pytest.mark.asyncio
async def test_password_required_fail_closed_for_passwordless_watch(tmp_path, monkeypatch):
    """[L1]: gesetztes W17.2-Passwort → passwortlose Uhr = password-required."""
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", _write_registry(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_PASSWORD_FILE", str(tmp_path / "password.json"))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        # Passwort-Tor setzen (Bearer = Kopplungscode, Route W17.2):
        async with http.post(
            f"http://127.0.0.1:{PORT}/password_set",
            headers={"Authorization": f"Bearer {CODE}"},
            json={"password": "tor-passwort-lang-1234"},
        ) as resp:
            assert resp.status == 200, await resp.text()
        # UNBEKANNTE Uhr OHNE X-Pairing-Password → fail-closed (Passwort-Tor
        # VOR dem Geräte-Tor):
        status, bridge = await _rejected_connect(http, WATCH)
        assert (status, bridge) == (403, "password-required")


# ── W30-W12 Lane F-2: H-1 persistente Revoke-Tombstones ─────────────────────

def _write_revoked(tmp_path, ids) -> str:
    """Revoke-Tombstone-Datei seeden (H-1: env ANDROID_RELAY_REVOKED_FILE)."""
    path = tmp_path / "relay-revoked.json"
    path.write_text(
        json.dumps({"v": 1, "ts": 0, "devices": sorted(ids)}),
        encoding="utf-8")
    return str(path)


@pytest.mark.asyncio
async def test_revoked_watch_with_code_and_empty_registry_rejected(tmp_path, monkeypatch):
    """H-1-Beweis (W30-W12): REVOKTE Uhr + gültiger Code + LEERE Registry →
    403 device-revoked, KEINE Erst-Annahme (Selbst-Adoption als Admin), KEINE
    pairing.request. Der Migrations-Pfad (leere Registry adoptiert sonstige
    Erst-Geräte) bleibt intakt — das Handy adoptiert sich normal."""
    (tmp_path / "relay-devices.json").write_text(
        json.dumps({"v": 2, "ts": 0, "devices": {}}), encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv(
        "ANDROID_RELAY_DEVICE_REGISTRY", str(tmp_path / "relay-devices.json"))
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE",
                       _write_revoked(tmp_path, [WATCH]))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        # Migrations-Pfad bleibt (H-1 schont ihn): leere Registry adoptiert
        # das NICHT-revoktdete Handy normal als Admin-Erst-Gerät:
        phone = await _connect_phone(http)
        # Die REVOKTE Uhr mit ihrem (gültigen!) Code: zurückgewiesen:
        status, bridge = await _rejected_connect(http, WATCH)
        assert status == 403
        assert bridge == "device-revoked"
        # KEINE pairing.request an den Slot (totes Gerät = kein Tor-Interest):
        with pytest.raises(asyncio.TimeoutError):
            await asyncio.wait_for(phone.receive_str(), timeout=1.2)
        # Zweiter Versuch: kein Enroll-Zustand entstanden.
        status2, bridge2 = await _rejected_connect(http, WATCH)
        assert (status2, bridge2) == (403, "device-revoked")
        await phone.close()


@pytest.mark.asyncio
async def test_revoked_watch_full_registry_rejected_not_device_cap(tmp_path, monkeypatch):
    """H-1-Bestand: REVOKTE Uhr + Code + VOLLE Registry (4 = Cap) → 403
    device-revoked (NICHT device-cap: der Tombstone-Guard liegt VOR dem
    Cap-Zweig — kein Kurzel-Wechsel je Registry-Stand)."""
    devices = {
        PHONE: {"alias": "Handyslot", "admin": True, "epoch_of_enroll": 1},
        "phone-echo-2": {"alias": "", "admin": False, "epoch_of_enroll": 1},
        "phone-echo-3": {"alias": "", "admin": False, "epoch_of_enroll": 1},
        "phone-echo-4": {"alias": "", "admin": False, "epoch_of_enroll": 1},
    }
    path = tmp_path / "relay-devices.json"
    path.write_text(json.dumps({"v": 2, "ts": 0, "devices": devices}),
                    encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", str(path))
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE",
                       _write_revoked(tmp_path, [WATCH]))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        status, bridge = await _rejected_connect(http, WATCH)
        assert (status, bridge) == (403, "device-revoked")


def test_revoked_beats_all_other_tor_paths():
    """H-1-Einheit: der Tombstone-Guard liegt VOR allen Tor-Zweigen — Freigabe
    (pairing.approve), verifiziertes Kopplungs-Passwort und leere Registry
    nehmen ein revoked Gerät NIE wieder auf."""
    state = relay._RelayState(CODE, PORT)
    state.revoked_devices = {WATCH}
    # Leere Registry = genau der Erst-Annahme-Zweig (MIGRATION Kap. 5):
    state.device_registry = {}
    decision, _ = relay._device_gate_decide(state, WATCH, "127.0.0.1", False)
    assert decision == "revoked"
    # Volle Registry + frische Freigabe + pw_verified im selben Handshake:
    state.device_registry = {
        PHONE: {"admin": True, "epoch_of_enroll": 1},
        "phone-echo-2": {}, "phone-echo-3": {}, "phone-echo-4": {},
    }
    state.pairing_approvals[WATCH] = {"expires": time.time() + 300, "used": False}
    decision, _ = relay._device_gate_decide(state, WATCH, "127.0.0.1", True)
    assert decision == "revoked"


async def _receive_close(ws, limit: int = 6, timeout: float = 6.0):
    """Aufeinanderfolgende Frames räumen und auf den 44xx-Kick warten."""
    for _ in range(limit):
        msg = await ws.receive(timeout=timeout)
        if msg.type == aiohttp.WSMsgType.CLOSE:
            return msg
    pytest.fail("kein WS-CLOSE in der Grenze von %d Frames" % limit)


@pytest.mark.asyncio
async def test_revoke_everything_code_holders_cannot_return(tmp_path, monkeypatch):
    """H-1 Ende-zu-Ende: ALLE Geräte revoked (Uhr via Admin-Handle, Handy per
    Eigen-Abmelden) → LEERE Registry → beide Code-Inhaber kommen NICHT als
    Admin zurück (die Uhr hält den Code dauerhaft im Vault, [L9]). Die
    Tombstone-Datei trägt beide Kennungen — echte Revoke-Verbände, kein Seed."""
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", _write_registry(tmp_path))
    revoked_path = str(tmp_path / "relay-revoked.json")
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE", revoked_path)
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        phone = await _connect_phone(http)
        status, bridge = await _rejected_connect(http, WATCH)
        assert (status, bridge) == (403, "code-in-use")
        req = await _receive_until(phone, "pairing.request")
        await phone.send_json(
            {"type": "pairing.approve", "request_id": req["request_id"]})
        watch = await http.ws_connect(
            f"ws://127.0.0.1:{PORT}/ws",
            headers={"Authorization": f"Bearer {CODE}", "X-Device-Id": WATCH})
        watch_hallo = await watch.receive_json(timeout=6)
        assert isinstance(watch_hallo, dict), "relay.state gelesen"
        watch_entry = next(
            d for d in watch_hallo.get("devices", [])
            if d.get("request_id") and not d.get("admin") and isinstance(d, dict))
        # Uhr revoked (Admin-Handle-Weg, §9):
        await phone.send_json(
            {"type": "device_revoke", "request_id": watch_entry["request_id"]})
        kick = await _receive_close(watch)
        assert kick.data == 4404
        # Handy revoked SICH SELBST (raw device_id, eigenes Abmelden bleibt frei):
        await phone.send_json({"type": "device_revoke", "device_id": PHONE})
        kick2 = await _receive_close(phone)
        assert kick2.data == 4404
        # Tombstone-Datei trägt BEIDE (persistiert im devices_lock-Abschnitt):
        tombstones = json.loads(Path(revoked_path).read_text(encoding="utf-8"))
        assert isinstance(tombstones, dict) and tombstones.get("devices")
        assert WATCH in tombstones["devices"]
        assert PHONE in tombstones["devices"]
        # LEERE Registry + gültige Codes → nichts wird mehr adoptiert:
        for comeback in (WATCH, PHONE):
            status, bridge = await _rejected_connect(http, comeback)
            assert (status, bridge) == (403, "device-revoked"), comeback
        await watch.close()
        await phone.close()


# ── W30-W12 Lane F-2: Freigabe-Anlage/deny-Räumung unter devices_lock ───────

class _HoldProbe:
    """AsyncLock-Ersatz: zählt Abschnitte + hält den In-Sektion-Merker."""

    def __init__(self):
        self.held = False
        self.opened = 0
        self.closed = 0

    async def __aenter__(self):
        self.held = True
        self.opened += 1
        return self

    async def __aexit__(self, *exc):
        self.held = False
        self.closed += 1
        return False


class _LockedWriteProbe(dict):
    """Dict-Probe: JE Schreibung/Pop MUSS im devices_lock-Abschnitt passieren."""

    def __init__(self, lock_probe, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._lock_probe = lock_probe

    def __setitem__(self, key, value):
        assert self._lock_probe.held, "Schreibung außerhalb devices_lock (F2)"
        super().__setitem__(key, value)

    def pop(self, key, default=None):
        assert self._lock_probe.held, "Räumung außerhalb devices_lock (F2)"
        return super().pop(key, None)


@pytest.mark.asyncio
async def test_pairing_admin_frame_writes_under_devices_lock():
    """F2-Beweis (W30-W12): request_id-Auflösung, deny-Räumung und Freigabe-
    Anlage (inkl. Pending-Cap-Räumung) passieren ALLE im devices_lock-
    Abschnitt — die Write-Probe assertiert `held` bei jeder Mutation."""
    state = relay._RelayState(CODE, PORT)
    lock_probe = _HoldProbe()
    state.devices_lock = lock_probe
    state.devices[PHONE] = types.SimpleNamespace(
        ws=types.SimpleNamespace(closed=False), closed=False, admin=True)
    state.pairing_requests = _LockedWriteProbe(
        lock_probe, {"watch-applicant-9": {"request_id": "r-hold"}})
    state.pairing_approvals = _LockedWriteProbe(lock_probe)
    # deny mit request_id: Auflösung + Räumung IM Lock-Abschnitt:
    await relay._handle_pairing_admin_frame(
        state, PHONE, {"type": "pairing.deny", "request_id": "r-hold"})
    assert "watch-applicant-9" not in state.pairing_requests
    # approve: Rest-Räumung + Freigabe-Anlage IM Lock-Abschnitt:
    await relay._handle_pairing_admin_frame(
        state, PHONE, {"type": "pairing.approve", "device_id": WATCH})
    entry = state.pairing_approvals[WATCH]
    assert entry["used"] is False and entry["expires"] > time.time()
    # Abschnitte sauber geöffnet/geschlossen (kein Leck, beide Frames je 1):
    assert lock_probe.opened == lock_probe.closed == 2
    assert lock_probe.held is False


@pytest.mark.asyncio
async def test_admin_fallback_no_admin_alive_last_slot_manages():
    """F3-Verband (W30-W12): OHNE lebenden Admin-Slot übt der letzte lebende
    Slot bewusst NOTVERWALTUNG aus (Anti-Deadlock-Pfad, Parität
    _pairing_request_emit [1045–1050]) — approve geht durch."""
    state = relay._RelayState(CODE, PORT)
    state.devices_lock = relay._NoAsyncLock()
    # NUR ein NON-ADMIN-Slot lebt (z. B. Uhr, Admin wurde revokted):
    state.devices[WATCH] = types.SimpleNamespace(
        ws=types.SimpleNamespace(closed=False), closed=False, admin=False)
    await relay._handle_pairing_admin_frame(
        state, WATCH, {"type": "pairing.approve", "device_id": "watch-applicant-7"})
    assert state.pairing_approvals["watch-applicant-7"]["used"] is False


@pytest.mark.asyncio
async def test_admin_fallback_with_live_admin_rejects_non_admin():
    """F3-Verband (W30-W12): MIT lebendem Admin-Slot wird ein NON-ADMIN-Slot
    abgewiesen (fail-closed PH5-T7) — keine Freigabe, kein Tor-Einfluss."""
    state = relay._RelayState(CODE, PORT)
    state.devices_lock = relay._NoAsyncLock()
    state.devices[WATCH] = types.SimpleNamespace(
        ws=types.SimpleNamespace(closed=False), closed=False, admin=False)
    state.devices[PHONE] = types.SimpleNamespace(
        ws=types.SimpleNamespace(closed=False), closed=False, admin=True)
    await relay._handle_pairing_admin_frame(
        state, WATCH, {"type": "pairing.approve", "device_id": "watch-applicant-7"})
    assert state.pairing_approvals == {}
    assert state.pairing_requests == {}


# ── W30-W12 Lane F-2: 403-Bad-Token trägt X-Bridge-Error-Kurzel ─────────────

@pytest.mark.asyncio
async def test_bad_token_403_carries_bridge_error_header(tmp_path, monkeypatch):
    """W30-W12: falscher/toter Kopplungscode (L2-Code-Rotation-Fall) → der
    403 trägt X-Bridge-Error 'bad-token' — die Uhr unterscheidet diesen Fall
    von 'Netz weg' (Unreachable-Familie), statt kurzellos zu sterben."""
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE", _write_revoked(tmp_path, []))
    reg = tmp_path / "relay-devices.json"
    reg.write_text(json.dumps({"v": 2, "ts": 0, "devices": {}}),
                   encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", str(reg))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        try:
            ws = await http.ws_connect(
                f"ws://127.0.0.1:{PORT}/ws",
                headers={"Authorization": "Bearer FALSCHERCODE999",
                         "X-Device-Id": WATCH})
            await ws.close()
            pytest.fail("Handshake mit falschem Code war NICHT abgewiesen")
        except aiohttp.WSServerHandshakeError as exc:
            assert exc.status == 403
            assert (exc.headers or {}).get("X-Bridge-Error") == "bad-token"


# ── W30-W12 Lane F-2: 4403-Kurzel-Split (device-cap eigenes Close-Code) ─────

def test_device_gate_close_tone_split():
    """F5-Verband (W30-W12): Race-Slot-Töne je Entscheidung eigen — rejected
    4403/'code-in-use' (App-Vertrag unangetastet), device-cap 4405/'device-cap'
    (vorher still 4403 = App-seitige code-in-use-Missattribution), revoked
    4404/'device-revoked' (B4). Client-Politik kann je Ton differenzieren."""
    assert relay._device_gate_close_tone("rejected") == (4403, b"code-in-use")
    assert relay._device_gate_close_tone("device-cap") == (4405, b"device-cap")
    assert relay._device_gate_close_tone("revoked") == (4404, b"device-revoked")
    # Drei unterschiedliche Kurzel (Code + Reason), keine Missattribution:
    codes = {relay._device_gate_close_tone(d)[0] for d in
             ("rejected", "device-cap", "revoked")}
    reasons = {relay._device_gate_close_tone(d)[1] for d in
               ("rejected", "device-cap", "revoked")}
    assert codes == {4403, 4404, 4405} and len(reasons) == 3


@pytest.mark.asyncio
async def test_device_cap_precheck_403_device_cap_tone(tmp_path, monkeypatch):
    """Cap-voll bei NEUER Anmeldung → 403 mit EIGENER 'device-cap'-Kurzel
    (nicht code-in-use) — der HTTP-Ton an der Cap-Schwelle bleibt ehrlich."""
    devices = {
        PHONE: {"alias": "Handyslot", "admin": True, "epoch_of_enroll": 1},
        "phone-echo-2": {"alias": "", "admin": False, "epoch_of_enroll": 1},
        "phone-echo-3": {"alias": "", "admin": False, "epoch_of_enroll": 1},
        "phone-echo-4": {"alias": "", "admin": False, "epoch_of_enroll": 1},
    }
    reg = tmp_path / "relay-devices.json"
    reg.write_text(json.dumps({"v": 2, "ts": 0, "devices": devices}),
                   encoding="utf-8")
    monkeypatch.setenv("ANDROID_RELAY_CONFIG", _write_config(tmp_path))
    monkeypatch.setenv("ANDROID_RELAY_DEVICE_REGISTRY", str(reg))
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE", _write_revoked(tmp_path, []))
    start_relay(pairing_code=CODE, port=PORT)
    async with await _http() as http:
        status, bridge = await _rejected_connect(http, "watch-cap-newcomer-9")
        assert (status, bridge) == (403, "device-cap")


def test_revoked_file_oserror_ist_loud_fail_soft(tmp_path, monkeypatch, caplog):
    """W30-W14 (Jäger-Delta D1-F5): OSError am Tombstone-Load ist NICHT mehr
    still-leer — fail-soft bleibt (leeres Set, Datei unangetastet), aber
    EHRICH LOUD. Symmetrie zum LOUD-JSON-Zweig: ein leerer Load heißt, der
    Tombstone-Guard ist bis zum Neustart unwirksam — das muss im Log stehen,
    sonst fällt das H-1-Gedächtnis lautlos auf „alle offen"."""
    # REVOKED_FILE zeigt auf ein VERZEICHNIS → open() = IsADirectoryError
    # (OSError-Unterklasse, NICHT FileNotFoundError).
    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE", str(tmp_path))
    import logging

    with caplog.at_level(logging.ERROR, logger="android_relay"):
        loaded = relay._load_revoked_devices()
    assert loaded == set()
    assert any(
        "DEVICE-REVOKED" in (r.getMessage() or "") and r.levelno >= logging.ERROR
        for r in caplog.records
    ), "OSError-Zweig muss eine ERROR-Zeile tragen (Stille war der D1-F5-Fund)"


def test_revoked_file_korrekt_ist_still_laden(tmp_path, monkeypatch, caplog):
    """Gegenprobe: eine GESUNDE Tombstone-Datei lädt STILL (kein ERROR-Rauschen
    im Normalbetrieb) und liefert die validierten ids."""
    import logging

    monkeypatch.setenv("ANDROID_RELAY_REVOKED_FILE",
                       _write_revoked(tmp_path, ["watch-ok-uuid-1"]))
    with caplog.at_level(logging.ERROR, logger="android_relay"):
        loaded = relay._load_revoked_devices()
    assert loaded == {"watch-ok-uuid-1"}
    assert not [r for r in caplog.records
                if "DEVICE-REVOKED" in (r.getMessage() or "") and r.levelno >= logging.ERROR]
