"""W33 SE5: Art des Rahmens im AAD — Übergang (Hello/Hello-Ack 'aad_kind_v2')
und Rückfall fb-v1 (alte App-Versionen 0.20.0 und älter, alter Server,
Alt-Sessions).

OHNE die Korrektur rot: die Assertions auf das Akzeptanz-Feld 'aad_kind_v2'
im Hello/Hello-Ack sowie auf die Art-Bindung (ct als andere Art eingespielt
→ Entschlüsselung muss anhand der Art-AAD scheitern) schlagen fehl, weil
_enc_aad die Art nicht enthält und kein Ack-Feld existiert.

Parität: Kotlin PhoneCryptoPeerTest-Familie (PhoneCryptoPeerAadKindTest).
"""

import pathlib
import sys

import pytest

sys.path.insert(
    0, str(pathlib.Path(__file__).resolve().parent.parent / "contrib" / "hermes-chat-plugin"))
sys.modules.setdefault("gateway", None)

import adapter as A  # noqa: E402

AGENT_ID = "agent1"


def _fresh_identity() -> dict:
    """Identity als Hex-Strings (Parität Fixture-Test: respond_to_hello verlangt
    Hex-Strings, _hex32 weist Bytes ab)."""
    ik = A._x25519_gen()
    spk = A._x25519_gen()
    return {"identity_priv": ik[0].hex(), "identity_pub": ik[1].hex(),
            "prekey_priv": spk[0].hex(), "prekey_pub": spk[1].hex()}


def _new_peer() -> "A.PhoneCryptoPeer":
    ident = _fresh_identity()
    return A.PhoneCryptoPeer(AGENT_ID, ident["identity_pub"], ident["prekey_pub"])


def _pair(aad_kind: bool):
    """Phone-Peer + Agent-Session; aad_kind=False baut ein Hello OHNE
    Übergangs-Feld (simuliert App 0.20.0)."""
    ident = _fresh_identity()
    peer = A.PhoneCryptoPeer(AGENT_ID, ident["identity_pub"], ident["prekey_pub"])
    hello = peer.make_hello("sess-w33-aaad-0001")
    if not aad_kind:
        hello.pop("aad_kind_v2", None)
    sess, ack = A.AgentCryptoSession.respond_to_hello(hello, ident)
    peer.consume_ack(ack)
    return peer, sess


def test_aad_format_v1_und_v2_kind():
    # W33 SE5: fb-v1 unverändert (Rückfall), fb-v2 bindet die Art.
    assert A._enc_aad("s1", "c1", "a1") == b"fb-v1|s1|c1|a1"
    assert (A._enc_aad("s1", "c1", "a1", "call_invite")
            == b"fb-v2|s1|c1|a1|call_invite")
    assert A._frame_kind("call_request.enc") == "call_invite"
    assert A._frame_kind("call_ringing.enc") == "call_signal"
    assert A._frame_kind("chat.backfill.enc") == "history"
    assert A._frame_kind("chat.reply.enc") == "chat"  # Relay-Umbenennung unschädlich


def test_uebergang_beide_seiten_nutzen_art_aad():
    peer, sess = _pair(aad_kind=True)
    assert peer.aad_kind_v2 is True and sess.aad_kind_v2 is True
    assert A._frame_kind("call_invite.enc") == "call_invite"

    # Einladung: Roundtrip; umgebaute Art call_invite → call_signal MUSS fallen.
    invite = peer.encrypt_frame("call_invite.enc", "chat-w33-000001", {"call_id": "k1"})
    assert sess.decrypt_frame(dict(invite)) == {"call_id": "k1"}
    umbau1 = dict(invite, type="call_ringing.enc")
    with pytest.raises(A.CryptoFrameError):
        sess.decrypt_frame(umbau1)

    # Signal: Roundtrip; umgebaute Art call_signal → call_invite MUSS fallen.
    signal = sess.encrypt_frame("call_ringing.enc", "chat-w33-000001", {"call_id": "k2"})
    assert peer.decrypt_frame(dict(signal)) == {"call_id": "k2"}
    umbau2 = dict(signal, type="call_invite.enc")
    with pytest.raises(A.CryptoFrameError):
        peer.decrypt_frame(umbau2)

    # Verlauf: chat.backfill bleibt gebunden; chat.reply.enc → chat.event.enc
    # (Relay-Umbenennung, beide = 'chat') entschlüsselt WEITERHIN.
    backfill = sess.encrypt_frame("chat.backfill.enc", "chat-w33-000001", {"entries": []})
    assert peer.decrypt_frame(dict(backfill)) == {"entries": []}
    reply = peer.encrypt_frame("chat.send.enc", "chat-w33-000001", {"text": "hi"})
    reply_urnannt = dict(reply, type="chat.event.enc")
    assert sess.decrypt_frame(reply_urnannt) == {"text": "hi"}


def test_rueckfall_alte_app_ohne_hello_feld():
    # App 0.20.0: Hello ohne 'aad_kind_v2' → beide Seiten fb-v1, kein Ack-Feld.
    peer, sess = _pair(aad_kind=False)
    assert peer.aad_kind_v2 is False and sess.aad_kind_v2 is False
    nachricht = peer.encrypt_frame("chat.send.enc", "chat-w33-000001", {"text": "alt"})
    assert sess.decrypt_frame(dict(nachricht)) == {"text": "alt"}
    # fb-v1-Frame trägt die Art bewusst NICHT: Art-Umbau läuft an der
    # Legacy-Bindung vorbei (dokumentierte Lücke bleibt in Alt-Sessions).
    # Zweiter, FRISHER Frame (Replay-Schutz würde denselben Frame sonst
    # ohnehin fangen) mit umgebautem Typ — fb-v1 entschlüsselt ihn weiter.
    frisch = peer.encrypt_frame("chat.send.enc", "chat-w33-000001", {"text": "alt"})
    assert sess.decrypt_frame(dict(frisch, type="call_ringing.enc")) == {"text": "alt"}


def test_rueckfall_alter_server_ohne_ack_feld():
    # Neues Phone + alter Server: respond_to_hello liefert zwar das Ack-Feld,
    # die ACK-Seite des alten Servers enthält es NICHT (hier: Feld entfernen,
    # exakt wie das Ack eines 0.20.0-kompatiblen Servers aussieht).
    ident = _fresh_identity()
    peer2 = A.PhoneCryptoPeer(AGENT_ID, ident["identity_pub"], ident["prekey_pub"])
    hello = peer2.make_hello("sess-w33-aaad-0002")
    sess2, ack = A.AgentCryptoSession.respond_to_hello(hello, ident)
    ack.pop("aad_kind_v2")
    peer2.consume_ack(ack)
    assert peer2.aad_kind_v2 is False
    # Phone auf fb-v1 zurückgefallen: Frame entschlüsselt NUR mit fb-v1-AAD,
    # der Art-AAD-Pfad (v2-Session) würde den ct verwerfen.
    nachricht = peer2.encrypt_frame("chat.send.enc", "chat-w33-000002", {"text": "alt-srv"})
    assert sess2.aad_kind_v2 is True  # Agent-Session wäre auf v2 geblieben
    sess2.aad_kind_v2 = False
    assert sess2.decrypt_frame(dict(nachricht)) == {"text": "alt-srv"}
    sess2.aad_kind_v2 = True
    with pytest.raises(A.CryptoFrameError):
        sess2.decrypt_frame(dict(nachricht))


def test_wahrwert_hello_zeichenfolge_zaehlt_nicht():
    # Zeichenfolge "abc" ist KEIN echter Wahr-Wert — fb-v1 bleibt.
    ident = _fresh_identity()
    peer = A.PhoneCryptoPeer(AGENT_ID, ident["identity_pub"], ident["prekey_pub"])
    hello = peer.make_hello("sess-w33-aaad-0003")
    hello["aad_kind_v2"] = "abc"
    sess, ack = A.AgentCryptoSession.respond_to_hello(hello, ident)
    peer.consume_ack(ack)
    assert sess.aad_kind_v2 is False and peer.aad_kind_v2 is False


def test_wahrwert_ack_zahl_zaehlt_nicht():
    # Zahl 1 im hello_ack ist KEIN echter Wahr-Wert — Phone fällt auf fb-v1.
    ident = _fresh_identity()
    peer = A.PhoneCryptoPeer(AGENT_ID, ident["identity_pub"], ident["prekey_pub"])
    hello = peer.make_hello("sess-w33-aaad-0004")
    sess, ack = A.AgentCryptoSession.respond_to_hello(hello, ident)
    ack.pop("aad_kind_v2")
    ack["aad_kind_v2"] = 1
    peer.consume_ack(ack)
    assert peer.aad_kind_v2 is False
