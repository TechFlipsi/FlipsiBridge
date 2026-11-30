"""W29 (30.11.2026): Komposer-Switch am Adapter — Fix-Beweis Z.2633.

Drill-Fund (VOLL-Drill, gegengelesen, PRE-EXISTING seit 93cd865):
`self._schedule(self._apply_composer_switch(chat_id))` — _apply_composer_switch
ist `def` (Rückgabe None), _schedule erwartet Coroutine → create_task(None)
→ TypeError. Die Per-Frame-Isolation in _read_ws_frames fängt den Absturz,
die Zustellung starb trotzdem still: JEDE Chat-Nachricht mit Composer-
Modellfeld (Chip M) kam nie am Agenten an.

Delta-Drill-Ersatz (Adapter-E2E, betroffene Fläche Z.2626–2637):
- chat.deliver mit model/effort am Frame → _composer_meta gesetzt.
- KEIN TypeError: _dispatch_frame läuft komplett durch (rot VOR dem Fix).
- /model-Wechsel VOR der Zustellung im message_callback (Reihenfolge).
- Zustellung selbst erfolgt + chat.read erst NACH der Verarbeitung (B4).
"""

import os
import sys

import pytest

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                     "..", "contrib", "hermes-chat-plugin")
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)

from test_adapter import make_adapter  # noqa: E402


def _deliver_frame(chat_id, text, msg_id, model=None, effort=None):
    """Klartext-Deliver-Frame (Legacy-Pfad) mit optionalen Chip-Feldern."""
    frame = {
        "type": "chat.deliver", "v": 1, "msg_id": msg_id,
        "agent_id": "agent-a", "chat_id": chat_id,
        "body": {"text": text},
    }
    if model is not None:
        frame["model"] = model
    if effort is not None:
        frame["effort"] = effort
    return frame


def test_composer_switch_no_typeerror_switch_before_delivery(tmp_path):
    """Chip-M-Nachricht: kein TypeError-Verwerfen, /model VOR Zustellung."""
    adapter, ws = make_adapter(
        {"FLIPSI_PHONE_PIN_FILE": str(tmp_path / "pins.json")})
    adapter._connected = True  # ohne frame_loop: nur Send + Drain im Test
    adapter._ws = ws           # Receipt-Send braucht das Send-Ziel
    seen = []
    adapter.message_callback = seen.append
    # VOR dem Fix: create_task(None) → TypeError wirft hier schon dispatch ab.
    # Dispatch am laufenden Loop: der chat.read-Send ist bare create_task
    # (nicht in _bg_tasks) → Loop-Ticks lassen den Task real senden; drain
    # holt zusätzlich alle _schedule-Sends.
    import asyncio

    async def _scenario():
        adapter._dispatch_frame(_deliver_frame(
            "chat-comp-001", "Hallo vom Komposer", "w29-comp-1",
            model="gpt-4o-mini", effort="high"))
        await adapter.drain_bg_tasks()
        for _ in range(3):
            await asyncio.sleep(0)

    asyncio.run(_scenario())
    # KEIN Verwerfen: Switch + Zustellung beide im Callback, VERBINDlich
    # in dieser Reihenfolge (der Chip schaltet das Modell der Chat-Sitzung,
    # bevor die eigene Nachricht den Agenten erreicht).
    assert len(seen) == 2, f"Switch + Zustellung im Callback, got {seen}"
    first = seen[0]
    assert first["text"] == "/model gpt-4o-mini --reasoning high", (
        f"/model-Wechsel zuerst im Callback, got {first}")
    assert str(first["message_id"]).startswith("composer-")
    second = seen[1]
    assert second["text"] == "Hallo vom Komposer", (
        f"Zustellung nach dem Switch, got {second}")
    assert second["envelope_type"] == "chat.deliver"
    # Stash geleert (pop), Applied-Tracking gesetzt (Retry-Verband).
    assert not adapter._composer_meta
    assert adapter._applied_composer.get("chat-comp-001") == ("gpt-4o-mini", "high")
    # Zustellung abgeschlossen: chat.read erst NACH der Verarbeitung (B4),
    # Send-Task am selben Loop geplant → Scenario oben hat ihn schon gedreht.
    read_frames = [f for f in ws.sent
                   if str(f.get("type", "")).startswith("chat.read")]
    assert read_frames, "chat.read nach der Verarbeitung gefeuert"


def test_no_composer_meta_no_switch_only_delivery(tmp_path):
    """Gegenprobe: Nachricht ohne Chip-Felder → NUR Zustellung, kein /model."""
    adapter, ws = make_adapter(
        {"FLIPSI_PHONE_PIN_FILE": str(tmp_path / "pins.json")})
    seen = []
    adapter.message_callback = seen.append
    adapter._dispatch_frame(_deliver_frame(
        "chat-comp-002", "Normale Nachricht", "w29-comp-2"))
    assert len(seen) == 1 and seen[0]["text"] == "Normale Nachricht"
    assert not adapter._composer_meta and not adapter._applied_composer
