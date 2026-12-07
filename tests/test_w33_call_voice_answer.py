"""W33 — expect_answer: Tondatei im Anruf gilt als Antwort (Issue-9-Rest).

Befund (W33, am Code gegenlesen): expect_answer (call_user) wartet NUR auf
Chat-Sprache (chat.send.enc mit call_id + spoken:true, _consume_call_answer).
Die App sendet die Nutzersprache im aktiven Call ABER als chat.media.enc
(kind 'voice', Dateiname CallRules.callAudioName = '<call_id>-turnNNN.m4a',
RelayClient.sendCallAudio) — der wartende Aufruf lief daher Zeitablauf,
obwohl die Antwort längst hochgeladen war.

Fix (nur Adapter): Media kind 'voice' mit callAudioName-Dateiname und passender
chat_id konsumiert die wartende answer-future mit dem Media-Text als Antwort
(kein eigener Agenten-Durchlauf — Parität _consume_call_answer). Normale
Sprachnachrichten (anderer Dateiname) bleiben unverändert.
"""

import asyncio
import base64
import hashlib
import json
import os
import sys

import pytest

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                     "..", "contrib", "hermes-chat-plugin")
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)
import adapter as _ph3_adapter  # noqa: E402
from test_adapter import (  # noqa: E402
    make_adapter,
    _establish_session,
    _Msg,
    _phone_frame,
)

from tests.test_backend_call_signaling import await_task  # noqa: E402


async def _bind_chat(a, ws, peer, wire_chat="device-1"):
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "chat.send.enc", wire_chat,
        {"text": "hallo", "msg_id": "m-bind"}, msg_id="m-bind"))))
    await asyncio.sleep(0.05)
    await a.drain_bg_tasks()


def _call_voice_chat_frame(peer, wire_chat, call_id, blob, msg_id="mm-1",
                           name=None):
    """chat.media.enc: EIN Chunk (total=1), kind voice, callAudioName-Format
    wie die App (RelayClient.sendCallAudio → CallRules.callAudioName)."""
    if name is None:
        name = f"{call_id}-turn000.m4a"
    mid = "media-" + hashlib.sha256(name.encode()).hexdigest()[:16]
    payload = {"media_id": mid, "seq": 0, "total": 1,
               "data": base64.b64encode(blob).decode(),
               "sha256": hashlib.sha256(blob).hexdigest()}
    clear = {"media_id": mid, "seq": 0, "total": 1, "kind": "voice",
             "name": name, "mime": "audio/mp4", "size": len(blob),
             "msg_id": msg_id}
    return _phone_frame(peer, "chat.media.enc", wire_chat, payload,
                        clear=clear, msg_id=msg_id)


async def _accept_call(a, ws, peer, cid, wire_chat="device-1"):
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "call_ringing.enc", wire_chat, {}, clear={"call_id": cid}))))
    await asyncio.sleep(0.05)
    ws.inbox.append(_Msg("TEXT", json.dumps(_phone_frame(
        peer, "call_accepted.enc", wire_chat, {}, clear={"call_id": cid}))))
    await asyncio.sleep(0.05)


class TestCallVoiceFileAnswer:
    @pytest.mark.asyncio
    async def test_tondatei_mit_anrufkennung_list_als_antwort(self, tmp_path):
        a, ws = make_adapter({
            "FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json"),
            "FLIPSI_CALL_RING_TIMEOUT": "10",
        })
        await a.connect()
        peer = await _establish_session(a, ws, session_id="w33-call-sess-1")
        await _bind_chat(a, ws, peer)
        received: list = []
        a.message_callback = received.append
        task = asyncio.create_task(a.call_user(
            "Frage stellen", say="Wie ist dein Name?", expect_answer=True,
            wait_seconds=60))
        await asyncio.sleep(0.05)
        invite = next(f for f in ws.sent if f["type"] == "call_invite.enc")
        cid = invite["call_id"]
        await _accept_call(a, ws, peer, cid)
        # App-Verband: Nutzersprache im ACTIVE-Call = chat.media.enc, kind
        # 'voice', Name '<call_id>-turnNNN.m4a' (RelayClient.sendCallAudio).
        blob = b"audio-bytes-w33"
        ws.inbox.append(_Msg("TEXT", json.dumps(_call_voice_chat_frame(
            peer, "device-1", cid, blob, msg_id="mm-w33"))))
        result = await asyncio.wait_for(task, timeout=10)
        assert result["ok"] is True
        assert result["status"] == "answered", \
            "Tondatei mit passender Anrufkennung muss die Antwort liefern"
        assert "Sprachnachricht" in result["answer"]
        assert f"{cid}-turn000.m4a" in result["answer"]
        # Kein eigener Agenten-Durchlauf (Parität _consume_call_answer):
        # der konsumierte Media-Text geht NICHT in die Gateway-Pipeline.
        assert received == [], \
            f"konsumierte Call-Tondatei darf kein Gateway-Deliver erzeugen: {received}"
        # Read-Receipt für den abschließenden Chunk (Chip-Kette ehrlich).
        reads = [f for f in ws.sent if f.get("type") == "chat.read.enc"
                 and f.get("msg_id") == "mm-w33"]
        assert reads, "chat.read.enc für die konsumierte Tondatei fehlt"
        await asyncio.sleep(0.05)
        await a.drain_bg_tasks()
        await a.disconnect()

    @pytest.mark.asyncio
    async def test_normale_sprachnachricht_zahlt_nicht(self, tmp_path):
        """Negativ-Gatter: normale Sprachnachricht (anderer Dateiname, ohne
        Anrufkennung) löst KEINE wartende Antwort aus — nur callAudioName."""
        a, ws = make_adapter({
            "FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json"),
        })
        # Kein wartender Anruf: Helper ist eh fail-soft → False.
        assert a._consume_call_voice_answer("device-1", "memo-123.m4a", "x", "m1") is False
        assert a._consume_call_voice_answer("device-1", "call-abc12345-turn00.m4a", "x", "") is False
        # Korrumpierter call_id-Anteil (zu kurz für _CALL_ID_RE) → False.
        assert a._consume_call_voice_answer("device-1", "ab-turn000.m4a", "x", "m1") is False
        await a.disconnect()
