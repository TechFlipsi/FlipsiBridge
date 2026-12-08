"""W34 (Issue 9, Teil B): Klingeln hörbar, spürbar und überall sichtbar.

Regressionswächter über den Quelltext (Issue 9, Meldung brunopiras 0.20.1):
- das Haupt-Manifest erklärt VIBRATE + USE_FULL_SCREEN_INTENT und den
  nicht exportierten Empfänger CallActionReceiver mit beiden Aktions-
  Filtern (Sender/Empfänger-Parität mit CallRingRules);
- das play-Manifest entzieht USE_FULL_SCREEN_INTENT (Google Play hält die
  Erlaubnis ohne Klingel-/Wecker-Kernfunktion ohnehin beim Installieren
  zurück) — VIBRATE bleibt in beiden Fassungen;
- startCallRingNotification startet die App-Schleife CallRingtone.start
  VOR der POST_NOTIFICATIONS-Frühabweisung (Klingeln auch ohne Recht) und
  stopCallRingNotification beendet sie auf JEDEM Weg (CallRingtone.stop);
- die Klingel-Karte (CallRingingOverlay) liegt über ALLEN Registern
  (BridgeScreen, EIN Ort) und nicht mehr im Chat-Tab.

Die Android-Funktionen sind hier nicht lauffähig prüfbar (kein Bau); der
funktionale Beweis (Klingeltöne/-Vibration/Overlay am Emulator) steht auf
der Stand-PC-Sammelliste.
"""
import pathlib
import re

BRIDGE = pathlib.Path(__file__).resolve().parents[1] / "hermes-android-bridge"
APP = BRIDGE / "app" / "src"
CLIENT = APP / ("main/kotlin/com/hermesandroid/bridge/client")
MAIN_MANIFEST = APP / "main" / "AndroidManifest.xml"
PLAY_MANIFEST = APP / "play" / "AndroidManifest.xml"
RELAY = CLIENT / "RelayClient.kt"
RECEIVER = CLIENT / "CallActionReceiver.kt"
RINGTONE = CLIENT / "CallRingtone.kt"
RULES = BRIDGE / ("core/src/main/kotlin/com/hermesandroid/bridge/"
                  "client/CallRingRules.kt")
CHAT_SCREEN = APP / ("main/kotlin/com/hermesandroid/bridge/ui/chat/"
                     "ChatScreen.kt")
BRIDGE_SCREEN = APP / "main/kotlin/com/hermesandroid/bridge/ui/BridgeScreen.kt"

AKTION_ANNEHMEN = "com.hermesandroid.bridge.CALL_ACTION_ACCEPT"
AKTION_ABLEHNEN = "com.hermesandroid.bridge.CALL_ACTION_DECLINE"


def _body(src: str, name: str) -> str:
    """Funktionsrumpf von `fun name(` bis zur nächsten Funktion gleicher Ebene."""
    start = src.index(f"    private fun {name}(")
    rest = src[start + 1:]
    nxt = re.search(r"\n    (private )?fun \w+\(", rest)
    if nxt is None:
        raise AssertionError(f"keine folgende Funktion nach {name}")
    return src[start:start + 1 + nxt.start()]


def _code(body: str) -> str:
    """Nur Code, ohne Zeilenkommentare."""
    return "\n".join(line.split("//", 1)[0] for line in body.splitlines())


def test_main_manifest_explains_both_permissions():
    src = MAIN_MANIFEST.read_text(encoding="utf-8")
    assert "android.permission.VIBRATE" in src, \
        "VIBRATE fehlt — die Kanal-Vibration schwingt nicht (Issue 9)"
    assert "android.permission.USE_FULL_SCREEN_INTENT" in src, \
        "USE_FULL_SCREEN_INTENT fehlt — keine Vollbild-Karte (Issue 9)"


def test_main_manifest_declares_action_receiver():
    src = MAIN_MANIFEST.read_text(encoding="utf-8")
    receiver = re.search(
        r'<receiver\s+android:name="\.client\.CallActionReceiver"[^>]*>'
        r"(.*?)</receiver>", src, re.S,
    )
    assert receiver, "CallActionReceiver fehlt im Haupt-Manifest"
    assert 'android:exported="false"' in receiver.group(0), \
        "CallActionReceiver MUSS nicht exportiert sein"
    for action in (AKTION_ANNEHMEN, AKTION_ABLEHNEN):
        assert f'<action android:name="{action}"' in receiver.group(1), \
            f"Aktions-Filter {action} fehlt am Empfänger (Sender/Empfänger)"


def test_action_strings_identical_in_rules_and_receiver():
    src_rules = RULES.read_text(encoding="utf-8")
    assert f'"{AKTION_ANNEHMEN}"' in src_rules, \
        "AKTION_ANNEHMEN-Literal fehlt an EINEM Ort (CallRingRules)"
    assert f'"{AKTION_ABLEHNEN}"' in src_rules, \
        "AKTION_ABLEHNEN-Literal fehlt an EINEM Ort (CallRingRules)"
    relay = RELAY.read_text(encoding="utf-8")
    assert "CallRingRules.AKTION_ANNEHMEN" in relay, \
        "Sender nutzt nicht die gemeinsame Annehmen-Zeichenkette"
    assert "CallRingRules.AKTION_ABLEHNEN" in relay, \
        "Sender nutzt nicht die gemeinsame Ablehnen-Zeichenkette"
    recv = RECEIVER.read_text(encoding="utf-8")
    assert "CallRingRules.AKTION_ANNEHMEN" in recv, \
        "Empfänger hört nicht auf die gemeinsame Annehmen-Zeichenkette"
    assert "CallRingRules.AKTION_ABLEHNEN" in recv, \
        "Empfänger hört nicht auf die gemeinsame Ablehnen-Zeichenkette"


def test_play_manifest_keeps_no_fullscreen_intent():
    src = PLAY_MANIFEST.read_text(encoding="utf-8")
    node = re.search(
        r'<uses-permission\s+android:name="'
        r'android\.permission\.USE_FULL_SCREEN_INTENT"[^/]*?/>', src, re.S,
    )
    assert node, \
        "play-Manifest nimmt USE_FULL_SCREEN_INTENT nicht heraus"
    assert 'tools:node="remove"' in node.group(0), \
        "Herausnahme MUSS tools:node=\"remove\" tragen"
    # Falls VIBRATE im play-Overlay auftaucht, dann NUR behalten — die
    # Kanal-Vibration braucht es in BEIDEN Fassungen.
    vibrate = re.search(
        r'<uses-permission[^>]*android\.permission\.VIBRATE[^>]*?/>', src, re.S,
    )
    if vibrate:
        assert 'tools:node="remove"' not in vibrate.group(0), \
            "play-Fassung darf VIBRATE nicht herausnehmen"


def test_relayclient_starts_loop_before_permission_gate():
    src = RELAY.read_text(encoding="utf-8")
    body = _body(src, "startCallRingNotification")
    code = _code(body)
    start_idx = code.index("CallRingtone.start(ctx)")
    gate_idx = code.index("POST_NOTIFICATIONS")
    assert start_idx < gate_idx, \
        "CallRingtone.start MUSS vor der POST_NOTIFICATIONS-Frühabweisung"
    assert "CallRingRules.kanalId(" in code, \
        "Kanal-Wahl fehlt (Schleifen- vs. Rückfall-Kanal, CallRingRules)"


def test_relayclient_stops_loop_on_every_end():
    src = RELAY.read_text(encoding="utf-8")
    code = _code(_body(src, "stopCallRingNotification"))
    assert "CallRingtone.stop()" in code, \
        "stopCallRingNotification beendet die Schleife nicht (Issue 9)"
    stop_idx = code.index("CallRingtone.stop()")
    assert "NotificationManager" not in code[:stop_idx], \
        "CallRingtone.stop muss VOR dem Manager-Rückfall-Return laufen"


def test_relayclient_notif_has_actions_and_timeout():
    src = RELAY.read_text(encoding="utf-8")
    body = _body(src, "startCallRingNotification")
    code = _code(body)
    assert "PendingIntent.getBroadcast(" in code, \
        "Karten-Aktionen ohne getBroadcast an den Empfänger"
    assert "CallActionReceiver::class.java" in code, \
        "Aktionen gehen nicht an den nicht exportierten Empfänger"
    assert code.count("addAction(") == 2, \
        f"2 Aktions-Knöpfe erwartet, gefunden {code.count('addAction(')}"
    assert "setTimeoutAfter(CallRules.RING_TIMEOUT_MS + 5000L)" in code, \
        "setTimeoutAfter-Sicherheitsnetz fehlt"


def test_relayclient_deletes_dead_channel():
    src = RELAY.read_text(encoding="utf-8")
    body = _body(src, "startCallRingNotification")
    assert 'deleteNotificationChannel("fb_call")' in body, \
        "alter Kanal fb_call wird nicht gelöscht (Totholz)"
    assert 'CALL_NOTIFY_CHANNEL' not in body, \
        "ausgemusterter fb_call-Kanal konstant noch im Ring-Verband"


def test_ringing_overlay_one_place_all_tabs():
    relay = RELAY.read_text(encoding="utf-8")
    assert "CALL_NOTIFY_ID" in relay  # Guard: Relay-Quelltext wirklich geladen
    screen = BRIDGE_SCREEN.read_text(encoding="utf-8")
    assert "CallRingingOverlay(" in screen, \
        "Klingel-Karte fehlt auf BridgeScreen-Ebene (über allen Registern)"
    chat = CHAT_SCREEN.read_text(encoding="utf-8")
    assert "CallRingingOverlay(" not in chat, \
        "Chat-Tab-Doppel der Klingel-Karte bleibt stehen (EIN-Ort-Regel)"


def test_callringtone_loop_contract():
    src = RINGTONE.read_text(encoding="utf-8")
    assert "RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)" in src
    assert "Settings.System.DEFAULT_RINGTONE_URI" in src
    assert "USAGE_NOTIFICATION_RINGTONE" in src
    assert "CONTENT_TYPE_SONIFICATION" in src
    assert "player.isLooping = true" in src, \
        "Schleife (isLooping) fehlt — der Kanal klingelt nur EINMAL"
    # Gegenleser-Befund 08.12.: MediaPlayer.setLooping gibt es seit API 1
    # (minSdk 26) — ein Versions-Gate hätte die Schleife auf API 26/27 stumm
    # gemacht, obwohl start() „läuft“ meldet und der stumme Kanal gewählt wird.
    assert "VERSION_CODES.P" not in src, (
        "isLooping darf NICHT hinter einer Versions-Prüfung stehen"
    )
    # Sicherheits-Stopp: endet kein Klingel-Endeweg (Annehmen, Ablehnen,
    # Zeitablauf, Ende, Trennen), muss die Schleife hinter dem Klingel-Fenster
    # von selbst enden — sonst klingelt es, bis die App beendet wird.
    assert "CallRules.RING_TIMEOUT_MS + 15_000L" in src, (
        "Sicherheits-Stopp der Ton-Schleife fehlt"
    )
    assert "removeCallbacks" in src, (
        "Sicherheits-Stopp wird beim Beenden nicht zurückgenommen"
    )
    assert "fun stop()" in src, "Stop-Weg fehlt (Annahme/Ablehnen/Timeout/Ende)"


MAIN_ACTIVITY = APP / "main/kotlin/com/hermesandroid/bridge/MainActivity.kt"


def test_call_card_is_shown_over_the_lock_screen():
    """Befund am Emulator (08.12., Displaysperre eingeschaltet): Die Vollbild-
    Meldung startete die App, sie blieb aber hinter der Sperre — zu sehen war nur
    die Meldung. Die App darf die Karte über der Sperre zeigen, solange der
    Anruf klingelt oder läuft, und muss sich danach zurückziehen."""
    main = MAIN_ACTIVITY.read_text(encoding="utf-8")
    assert main.count("anrufUeberSperreZulassen(intent)") == 2, (
        "Die Freigabe muss beim Start (onCreate) und bei erneuter Zustellung "
        "(onNewIntent) gesetzt werden"
    )
    erlauben = _body(main, "anrufUeberSperreZulassen")
    zurueck = _body(main, "anrufUeberSperreZurueckziehen")
    assert "setShowWhenLocked(true)" in erlauben and "setTurnScreenOn(true)" in erlauben
    # W34 (Sicherheits-Prüfung vor dem Release): Das Zusatzfeld im Aufruf kann jede App
    # setzen. Die Freigabe gilt deshalb nur, während tatsächlich ein Anruf klingelt.
    assert "callSession.value?.phase" in erlauben and "CallRules.Phase.RINGING" in erlauben
    assert "setShowWhenLocked(false)" in zurueck
    # Die Aufrufe gibt es erst ab Android 8.1 (minSdk 26): Versions-Prüfung nötig.
    assert "Build.VERSION_CODES.O_MR1" in erlauben
    assert "Build.VERSION_CODES.O_MR1" in zurueck
    # Die Freigabe gilt nur für den Anruf: ohne Klingeln und ohne laufenden
    # Anruf wird sie zurückgenommen.
    assert "CallRules.Phase.RINGING" in main and "CallRules.Phase.ACTIVE" in main
    assert ".putExtra(EXTRA_ANRUF_KARTE, true)" in RELAY.read_text(encoding="utf-8")


def test_accepted_call_hides_chat_behind_the_lock_screen():
    """W34 (Sicherheits-Prüfung vor dem Release): Auf einem gesperrten Gerät darf
    nach dem Annehmen nicht der Chat über der Sperre stehen. Die App muss dann
    hinter die Sperre zurück und zum Entsperren auffordern (je Anruf höchstens
    einmal)."""
    main = MAIN_ACTIVITY.read_text(encoding="utf-8")
    start = main.index("LaunchedEffect(anruf?.phase)")
    effect = main[start:main.index("anruf?.callId)", start) + 40]
    assert "phase == CallRules.Phase.ACTIVE" in effect
    assert "geraetGesperrt()" in effect and "anrufHinterSperreFordertEntsperren(anruf?.callId)" in effect
    fordern = _body(main, "anrufHinterSperreFordertEntsperren")
    assert "setShowWhenLocked(false)" in fordern
    assert "requestDismissKeyguard" in fordern
    assert "entsperrenGefordertFuer == callId" in fordern
    assert "KeyguardManager).isKeyguardLocked" in main
