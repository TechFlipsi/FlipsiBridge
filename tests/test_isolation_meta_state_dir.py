# -*- coding: utf-8 -*-
"""W33 (OFFEN vom 07.12.): Isolation des Chat-Ziel-Speichers des Adapters.

Ohne Override FLIPSI_META_STATE_DIR legt der Adapter die Chat-Ziele je Agent
unter ~/.flipsibridge/chat-state ab (LIVE-Ablage). Bewiesen am 07.12.: ein
Testlauf von tests/test_w29_composer_switch.py schrieb die Test-ID „agent-a“
mit chat-comp-002 in /root/.flipsibridge/chat-state/agent-a.chats.json; nach
Löschen erzeugte der nächste Lauf die Datei sofort wieder.

Erwartung: In Tests zeigt der Adapter immer in die pytest-Ablage — nie in die
Live-Ablage (dort leben nur echte Agenten: JARVIS/EDWIN/FRIDAY, je Konfig).
"""
import os
import sys

from pathlib import Path

sys.path.insert(0, str(
    Path(__file__).resolve().parent.parent / "contrib" / "hermes-chat-plugin"))
sys.modules.setdefault("gateway", None)

from test_adapter import make_adapter  # noqa: E402


def test_chat_state_verzeichnis_liegt_in_pytest_tmp():
    pfad = os.environ.get("FLIPSI_META_STATE_DIR", "")
    assert pfad, "FLIPSI_META_STATE_DIR ist in Tests nicht gesetzt (conftest.py)"
    live = os.path.join(os.path.expanduser("~"), ".flipsibridge")
    assert live not in pfad, pfad

    # Adapter ohne eigenes tmp_env-Override: der Env-Fallback (_cfg) greift.
    adapter, _ws = make_adapter({})
    state_path = adapter._chats_state_path()
    assert os.path.dirname(state_path) == pfad, state_path
    assert live not in state_path, state_path
