"""W33 / P1 c — Isolation der chat_id-Merk-Datei des Adapters.

Ohne eigene Angabe legt der Adapter die Merk-Datei neben der Identität an
(/root/.flipsibridge/phone-chat-ids.json). Am 07.12.2026 schrieb ein Testlauf
die Test-Geräte device-b4a/device-b4b dorthin; der nächste Lauf las sie wieder,
und der Test „rehandshake_keeps_chat_id_for_calls“ schlug fehl.
Erwartung: In Tests zeigt FLIPSI_PHONE_CHAT_ID_FILE immer in die pytest-Ablage.
"""
import os


def test_phone_chat_id_store_lies_in_pytest_tmp(tmp_path_factory):
    pfad = os.environ.get("FLIPSI_PHONE_CHAT_ID_FILE", "")
    assert pfad, "FLIPSI_PHONE_CHAT_ID_FILE ist in Tests nicht gesetzt (conftest.py)"
    assert str(tmp_path_factory.getbasetemp()) in pfad, pfad
