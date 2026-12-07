"""W33 (Schritt 4, apk_latest): Prüfsumme im Hilfsfaden + Größe aus Handle.

Vor dem Fix: _sha256_file(path) lief synchron auf der Ereignisschleife (großes
APK blockierte ALLE Verbindungen) und Content-Length kam aus einer getrennten
Zweitlesung (getsize) — Größe/Inhalt/Hash konnten auseinanderlaufen.
"""

import hashlib
import inspect
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools import android_relay as relay


def test_sha_aus_handle_liefert_gleiche_prüfsumme_wie_pfadlauf():
    import tempfile
    data = bytes(range(256)) * 1000
    with tempfile.NamedTemporaryFile(delete=False) as tf:
        tf.write(data)
        tf.flush()
        try:
            with open(tf.name, "rb") as fh:
                via_handle = relay._sha256_stream(fh)
            via_path = relay._sha256_file(tf.name)
            assert via_handle == via_path
            assert via_handle == hashlib.sha256(data).hexdigest()
        finally:
            os.unlink(tf.name)


def test_apk_latest_rechnet_prüfsumme_im_hilfsfaden():
    src = open(os.path.join(os.path.dirname(os.path.dirname(
        os.path.abspath(__file__))), "tools", "android_relay.py"),
        encoding="utf-8").read()
    block = src.split("async def apk_latest")[1].split("app.router.add_get")[0]
    assert "run_in_executor(None, _sha256_stream, fh)" in block
    assert "_sha256_file(path)" not in block, (
        "apk_latest darf die Prüfsumme nicht mehr synchron rechnen")
    assert "os.fstat(fh.fileno()).st_size" in block, (
        "Content-Length muss aus dem geöffneten Handle kommen (fstat)")
    assert "os.path.getsize" not in block, (
        "getrennte Zweitlesung (getsize) ist entfernt")


def test_sha_stream_ist_normalfunktion_für_run_in_executor():
    """Der Chunk-Lauf ist ein blockierender Normalfaden-Job — _sha256_stream
    darf keine Coroutine sein (passt zu run_in_executor(None, ...))."""
    assert not inspect.iscoroutinefunction(relay._sha256_stream)
