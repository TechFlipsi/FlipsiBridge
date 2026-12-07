"""W33 Schritt 4 (Server): Byte-Zähler von _ByteBoundedDeque darf nicht driften.

Vor dem Fix verdrängte deque bei vollem maxlen intern den ältesten Eintrag,
ohne dass der Byte-Zähler davon Abzug bekam — self._bytes stieg dauerhaft
über den realen Inhalt. Invariante: der Zähler entspricht IMMER exakt der
Summe der _entry_bytes der Warteschlangen-Inhalte.
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from tools import android_relay as relay


def _expected(q) -> int:
    return sum(relay._entry_bytes(item) for item in q)


def test_append_über_maxlen_mit_zähler_driftet_nicht():
    q = relay._ByteBoundedDeque(
        maxlen=4, max_bytes=relay._CHAT_QUEUE_MAX_BYTES)
    for i in range(20):
        q.append((0.0, b"x" * 10))
    assert len(q) == q.maxlen
    assert q._bytes == _expected(q), (
        f"Zähler driftet: {q._bytes} != {_expected(q)}")


def test_extend_über_maxlen_mit_zähler_driftet_nicht():
    q = relay._ByteBoundedDeque(
        maxlen=4, max_bytes=relay._CHAT_QUEUE_MAX_BYTES)
    q.extend((0.0, b"y" * 7) for _ in range(9))
    assert len(q) == q.maxlen
    assert q._bytes == _expected(q), (
        f"Zähler driftet (extend): {q._bytes} != {_expected(q)}")


def test_extendleft_über_maxlen_mit_zähler_driftet_nicht():
    q = relay._ByteBoundedDeque(
        maxlen=4, max_bytes=relay._CHAT_QUEUE_MAX_BYTES)
    for i in range(9):
        q.extendleft([(0.0, b"z" * 5)])
    assert q._bytes == _expected(q), (
        f"Zähler driftet (extendleft): {q._bytes} != {_expected(q)}")
    # extendleft fügt links an (neueste vorn).
    assert q[0] == (0.0, b"z" * 5), (
        "extendleft muss links anfügen (neueste vorn)")


def test_budget_verdrängung_weiterhin_gewährt_fifo():
    q = relay._ByteBoundedDeque(maxlen=500, max_bytes=30)
    for i in range(10):
        q.append((0.0, b"a" * 12))
    assert len(q) == 1, "Bytes-Budget muss auf 1 Eintrag schrumpfen"
    assert q._bytes == _expected(q)
    assert q[0] == (0.0, b"a" * 12), "Der NEUE Eintrag muss bleiben (FIFO)"
