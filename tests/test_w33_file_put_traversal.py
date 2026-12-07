"""W33-Prüfer-Fund: android_file_put muss Pfad-Sprünge schon vor dem Senden abweisen.

Ohne die Prüfung wird ein Pfad mit führendem Schrägstrich oder mit ".."-Glied
an das Handy gesendet; die App wehrt ihn dort zwar ab (DeviceFiles), das
Werkzeug soll aber dieselbe Regel haben wie android_file_get und _delete.
"""
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "tools"))

import android_tool  # noqa: E402


def test_file_put_weist_pfadspruenge_vor_dem_senden_ab(monkeypatch):
    gesendet = []
    monkeypatch.setattr(
        android_tool, "_post",
        lambda *a, **k: gesendet.append(a) or {"ok": True},
    )
    for boeser_pfad in ("../x.txt", "/sdcard/x.txt", "Download/../../x.txt"):
        antwort = json.loads(android_tool.android_file_put("aGVsbG8=", boeser_pfad))
        assert "error" in antwort, boeser_pfad
    assert gesendet == []


def test_file_put_laesst_relativen_pfad_durch(monkeypatch):
    monkeypatch.setattr(android_tool, "_post", lambda *a, **k: {"ok": True})
    antwort = json.loads(android_tool.android_file_put("aGVsbG8=", "Download/hallo.txt"))
    assert antwort == {"ok": True}
