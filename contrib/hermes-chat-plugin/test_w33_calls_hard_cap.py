"""W33-E1: Harte Obergrenze der Call-Map (contrib/hermes-chat-plugin/adapter.py).

Befund: Die Räumung in _call_register entfernt nur beendete Anrufe
(_CALLS_TERMINAL). Bleibt die App bei einem angenommenen Anruf hängen
(call_ended fehlt dauerhaft, Zustand „accepted"), bricht die FIFO-Schleife
(`if victim is None: break`) und _calls wächst ohne Obergrenze.

Fix (diese Tests belegen Rot vor / Grün nach der Korrektur):
- Ab dem Vierfachen von _CALLS_CAP (_CALLS_HARD_CAP) wird der älteste
  laufende Eintrag (kleinstes „started") entfernt, mit logger.warning
  (nur gekürzte Anruf-Kennung, keine geheimen Inhalte).
- Kein anderer Zustand/Ablauf ändert sich:
  (b) knapp unter der Grenze wird nichts Laufendes entfernt,
  (c) ein beendeter Eintrag wird (FIFO-Cap) vor den laufenden entfernt.
"""

import logging
import os
import sys

import pytest

_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)))
if _PATH not in sys.path:
    sys.path.insert(0, _PATH)
sys.modules.setdefault("gateway", None)
import adapter as _adapter  # noqa: E402
from test_adapter import make_adapter  # noqa: E402

_CALLS_CAP = _adapter._CALLS_CAP
_CALLS_HARD_CAP = 4 * _CALLS_CAP  # Fix ergänzt diese Grenze im Adapter


def _fill_running(a, n, prefix):
    """n laufende Anrufe (ringing) deterministisch registrieren; „started"
    wird je Eintrag gestaffelt, damit der Älteste eindeutig ist."""
    ids = [f"{prefix}-{i:04d}" for i in range(n)]
    for i, cid in enumerate(ids):
        a._call_register(cid, None, None)
        a._calls[cid]["started"] = float(i)
    return ids


def _make(tmp_path):
    return make_adapter({
        "FLIPSI_IDENTITY_FILE": str(tmp_path / "agent-identity.json"),
    })


class TestW33E1CallsHardCap:
    def test_a_hard_cap_entfernt_aeltesten_laufenden(self, tmp_path, caplog):
        """(a) 4×_CALLS_CAP laufende Einträge + ein weiterer: die Map bleibt
        an der harten Grenze, der älteste laufende Eintrag ist weg, Warnung."""
        a, _ws = _make(tmp_path)
        ids = _fill_running(a, _CALLS_HARD_CAP, "w33e1a")
        assert a._calls["w33e1a-0000"]["state"] == "ringing"

        with caplog.at_level(logging.WARNING, logger="flipsibridge.chat"):
            a._call_register("w33e1a-NEU", None, None)

        assert "w33e1a-NEU" in a._calls, "neuer Anruf ist registriert"
        assert "w33e1a-0000" not in a._calls, "ältester laufender ist verdrängt"
        assert len(a._calls) == _CALLS_HARD_CAP, \
            "Map bleibt an der harten Grenze (4×_CALLS_CAP)"
        assert a._calls["w33e1a-0001"]["state"] == "ringing", \
            "jüngere laufende Einträge bleiben"
        assert any("verdrängt" in rec.message and "w33e1a-0000" in rec.message
                   for rec in caplog.records), \
            "Warnung mit gekürzter Anruf-Kennung ist geloggt"

    def test_b_knapp_unter_grenze_nichts_entfernt(self, tmp_path):
        """(b) 4×_CALLS_CAP−1 laufende Einträge: Register eines weiteren
        Anrufs entfernt KEINEN laufenden Eintrag."""
        a, _ws = _make(tmp_path)
        ids = _fill_running(a, _CALLS_HARD_CAP - 1, "w33e1b")

        a._call_register("w33e1b-NEU", None, None)

        assert "w33e1b-NEU" in a._calls
        for cid in ids:
            assert cid in a._calls, \
                f"knapp unter der Grenze bleibt {cid} unangetastet"
        assert len(a._calls) == _CALLS_HARD_CAP

    def test_c_beendeter_wird_vor_laufenden_entfernt(self, tmp_path):
        """(c) FIFO-Cap unverändert: ein beendeter Eintrag wird vor den
        laufenden Anrufen entfernt (kein laufender weicht)."""
        a, _ws = _make(tmp_path)
        running = _fill_running(a, _CALLS_CAP - 1, "w33e1c")
        a._call_register("w33e1c-TOT", None, None)
        a._calls["w33e1c-TOT"]["state"] = "ended"
        assert len(a._calls) == _CALLS_CAP

        a._call_register("w33e1c-NEU", None, None)

        assert "w33e1c-TOT" not in a._calls, \
            "beendeter Eintrag wird zuerst entfernt"
        assert "w33e1c-NEU" in a._calls, "neuer Anruf ist registriert"
        for cid in running:
            assert cid in a._calls, \
                f"laufender Anruf {cid} wird NICHT verdrängt"
        assert len(a._calls) == _CALLS_CAP
