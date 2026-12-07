"""W33 (Schritt 4, B1-Sweep): periodischer Registry-Sweep unter devices_lock.

Vor dem Fix griff der Daemon-Faden direkt auf das Live-Dict zu (ohne
Geräte-Sperre), während device_revoke/Anbindung dasselbe Verzeichnis im
devices_lock-kritischen Abschnitt ändern → Rennlauf.
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools import android_relay as relay  # noqa: F401  (Import-Smoke)

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _src() -> str:
    return open(os.path.join(REPO, "tools", "android_relay.py"),
                encoding="utf-8").read()


def test_periodischer_sweep_läuft_unter_geräte_sperre():
    src = _src()
    block = src.split("def _periodic_registry_sweep")[1].split(
        "threading.Thread(target=_periodic_registry_sweep")[0]
    assert "run_coroutine_threadsafe" in block, (
        "Sweep-Kern muss auf dem Ereignisschleifen-Faden laufen "
        "(devices_lock ist asyncio.Lock)")
    kern = src.split("async def _registry_sweep_locked")[1].split(
        "threading.Thread(target=_periodic_registry_sweep")[0]
    assert "async with (state.devices_lock or _NoAsyncLock())" in kern, (
        "Sweep UND Persist müssen im devices_lock-kritischen Abschnitt laufen")
    assert "_registry_sweep(state.device_registry)" in kern
    assert "_store_device_registry(state.device_registry)" in kern


def test_kein_direkter_live_dict_griff_mehr_im_daemon_faden():
    src = _src()
    block = src.split("def _periodic_registry_sweep")[1].split(
        "async def _registry_sweep_locked")[0]
    assert "_registry_sweep(state.device_registry)" not in block, (
        "Daemon-Faden darf das Verzeichnis nicht mehr sperrenfrei lesen")
    assert "_store_device_registry(state.device_registry)" not in block, (
        "Persist gehört in den gesperrten Abschnitt")
    # Fail-soft bleibt: Timeout + Ausnahme-Ring gefangen, kein Relay-Tod.
    assert "timeout=300" in block and "fail-soft" in block
