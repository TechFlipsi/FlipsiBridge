# W30 M2 — Uhr-Pairing am Handy (Modus 2 „EIGENSTÄNDIG") — Design

Stand: 30.11.2026 (W30, Lane L). Basis: `docs/ROADMAP-WEAROS-v3.md` §2/§3/§5, `docs/w30-wear-sync-contract.md` (M1-Vertrag, unverändert). Alle Code-Stellen am echten Baum gelesen (`tools/android_relay.py`, `hermes-android-bridge/`); nichts geraten. KEIN Bau — nur GO-Pflicht-Design. Keine Geheimnisse in diesem Dokument (nur Datei-/Frame-Pfade).

## 1. Ziel + Abhak (Roadmap wörtlich)

Konfig-Transfer + Key-Erzeugung auf der Uhr, **Fingerprint-Abgleich am Handy-Bildschirm**, Uhr paired als eigenes Gerät mit voller E2E, läuft ohne Handy (eigenes WLAN/eSIM). Jederzeit umschaltbar.
Abhak: **Uhr paired als eigener Slot ohne Uhr-Tipp-Arbeit**; Handy weg (Flugmodus) → Uhr weiter funktionsfähig (Modus 2); Handy-Suite 722 grün unverändert. Risiko-Gate Roadmap §7: „Slot-Annahme: als Erstes in M2 verifizieren."
Voraussetzung: `:core`-Extraktion (Roadmap v1 M1-Abhak „Handy-Suite 722 Tests grün, unverändert" ist das Gate) — die Uhr-App braucht RelayClient/Crypto/Identity aus `:core`.

## 2. Verifizierter Ist-Baum (zitiert, nicht erfunden)

| # | Thema | Echte Stelle (Beweis) |
|---|-------|----------------------|
| 1 | Geräte-Registry v2: `relay-devices.json` `{v:2, devices:{device_id: entry}}` (alias/admin/epoch_of_enroll/enrolled_at/last_seen); Cap Default **4**, hart max 8; bekannte Geräte connecten DIREKT (eigener Slot, Reconnect ersetzt nur ihren eigenen) | `tools/android_relay.py` B1-Block (Registry-Loader + `_device_gate_decide`, „Unbekannte Geräte passieren das ANMELDE-TOR") |
| 2 | Anmelde-Tor: `{"type":"pairing.request","v":1,"request_id","device_id_masked","ip","ts","ttl_s"}` an ADMIN-Slots; `{"type":"pairing.approve", device_id\|request_id}` → Freigabe **TTL 600 s, einmalig** (`_PAIRING_TTL_SECONDS`, env [60..600]); deny räumt Anfrage; Non-Admin-Approve fail-closed; sonst 403/4403 `code-in-use` + IP-Rate-Chain; Cap-voll → `device-cap` | `tools/android_relay.py` `_pairing_request_open/_pairing_request_emit/_handle_pairing_admin_frame`, WS-Handshake-Gate |
| 3 | Kopplungs-Passwort (W17.2): `X-Pairing-Password`-Header **nur für NEU-Enroll** unbekannter Geräte; `pairing_password.json` (0600); Routen `/password_set//password_clear//password_status` (Bearer-gated) | `tools/android_relay.py` Passwort-Tor am WS-Handshake |
| 4 | `relay.state` `devices[]`: **maskierte** Kennung, alias, online, admin, last_seen, `request_id` (B4-Revoke-Handle); `device_revoke` (NUR Admin) → Close 4404 `device-revoked` + `device.revoked`-Broadcast | `tools/android_relay.py` `_send_phone_state`/`_handle_phone_device_revoke` |
| 5 | App-Tor-Draht: `PairingFrameRules.parse/approveFrame/denyFrame` — App sendet **NUR request_id**, hält nie Roh-Kennungen | `client/PairingFrameRules.kt` |
| 6 | Handy-WS-Handshake: Bearer-Code + `X-Device-Id: PairingManager.deviceId()` (UUID, Prefs+Vault-Spiegel) | `client/RelayClient.kt` (Handshake), `auth/PairingManager.kt` `deviceId()` |
| 7 | Key-Publish je Gerät: `POST /key_publish {ik_pub, spk_pub, device_id}`; Identity X25519 IK+PreKey, AndroidKeyStore-versiegelt, Fingerprint-Hex | `client/RelayClient.kt` key_publish (`PairingManager.deviceId()`-SSOT), `crypto/IdentityStore.kt` |
| 8 | Fingerprint: `CryptoEngine.fingerprintOfPub` = HKDF-SHA256(salt=SHA256("flipsi-fp"), info="fb-agent-fp"); Anzeige `fingerprintDisplay` 8 Gruppen à 8 Hex; **dieselbe Ableitung serverseitig** (Agent-FP aus `ik_pub`, SEC-W1) und adapterseitig (`fingerprint_of_pub/fingerprint_display`, B2-Pin) | `crypto/CryptoEngine.kt`, `tools/android_relay.py` (HKDF-Verband), `contrib/hermes-chat-plugin/adapter.py` (Pin-Fluss) |
| 9 | Onboarding-FP-Abgleich am Handy (zwei Quellen, ein Wert): Telefon-FP ⊔ Agenten-FP | `ui/onboarding/OnboardingScreens.kt` (FP-Schritt) |
| 10 | DevicesCard = bestehende Geräte-Verwaltung: devices[]-Liste, 2-stufiges Revoke, Rename (`pairing.device_alias`), **Anmelde-Tor-Panel mit alias-Suggest** | `ui/settings/DevicesCard.kt` |
| 11 | Uhr-Transport: `WearTransport`-Interface; Handy-Wahl Debug+Settings.Global `wear_drill_tcp` → `TcpServerTransport`, sonst `DataLayerTransportPhone`; Uhr `WearTransportFactory.pick` (Drill: 10.0.2.2, Port je Setting) | `wearcontract/WearTransport.kt`, `wear/WearSyncRules.kt`, `wear/WearTransportFactory.kt` |
| 12 | M1-Engine: `WearSyncEngine` spiegelet Chat; `onFrameJson` verwirft unbekannte Typen (additiv toleranter Router); PIN-Spiegel `P2WPinConfig(active,hashBase64,saltBase64,iterations)` über `AppLockManager.exportForWear()` je `pinEpoch`-Sprung | `wear/WearSyncEngine.kt`, `security/AppLockManager.kt`, `wearcontract/WearFrames.kt` |
| 13 | Uhr-App hat HEUTE **keinen** Relay-Code (nur `:wearcontract` + play.services.wearable) | `wear/build.gradle.kts`, `wear/src/main/kotlin/.../wear/*` |
| 14 | B6-Verband für frische Geräte: je `hello_ack` bei leerem Verlauf → `chat.backfill_request`, Antwort `chat.backfill.enc` (K ≤ 200) | `client/RelayClient.kt` (B5/B6-Handler) |

## 3. Handy-UI-Einstieg (KEIN-DOPPEL-Prüfung)

Bestand in `SettingsHome` (Kartenfolge): pairingBanner, legacyGroups, permissions, assistant, assistantPkg, calls, **devices** (DevicesCard), agentInvites. Verboten wäre ein zweites Approve-/Revoke-/Device-Liste-Panel.

**Design:** NEUE Karte „Uhr" (`WearCard`) in `SettingsHome` direkt NACH der Geräte-Karte (item-Verband wie bestehend, zugeklappt STD). Inhalt, KEINE Duplikat-Verwaltung:
- Status-Zeile (keine Uhr / „Mitgelt" / „Eigenständig (eigenes Netz)" — Roadmap §5-Wort).
- Button „Uhr eigenständig einrichten" — startet den geführten Fluss (§5).
- Fortschritt im Fluss: Schritte-Liste (Konfig → Schlüssel erzeugt / Fingerprint / Freigabe / Slot / E2E), Status-Stand lebt aus `RelayClient.pairingFrame` (bestehender StateFlow, KEIN zweites Tor-Handling) + `w2p_pair_event`-Events.
- Fingerprint-Block (§5 Schritt 6): Uhr-FP groß in Code-Schrift (`fingerprintDisplay`-Form).
**Bewusst NICHT in die Uhr-Karte:** Approve/Deny-Buttons, Revoke, Rename, Alias — das bleibt exakt in DevicesCard/Anmelde-Tor (bestehende Verdrahtung `RelayClient.pairingFrame` + `approveFrame(request_id)` + `pairing.device_alias`). Die Uhr-Karte verlinkt nur. Damit: KEIN-DOPPEL gesichert.
Strings: neue IDs ×3 Locales (Verband M1-Vertrag §5: DE-Basis wie App).

## 4. Neue :wearcontract-Frames (Feld-Verträge, Gson, `type`-Diskriminator)

Vertragsform parität bestehendem `WearFrames.kt` (data class + `TYPE`-Konstante im Companion). Regeln/Validierung in NEU `wearcontract/WearPairingRules.kt` (JVM-testbar, Form wie `PinVerifyRules`). Frames sind ADDITIV — bestehende **9 Typen** [L8] (4 W2P: `w2p_text`/`w2p_voice_send`/`w2p_playback_req`/`w2p_read_up` + 5 P2W: `p2w_chat_snapshot`/`p2w_chat_delta`/`p2w_voice_ready`/`p2w_pin_config`/`p2w_offline`) und Feldnamen bleiben unverändert; `WearSyncEngine.onFrameJson` verwirft heute Unbekanntes schon ehrlich (Beweis #12). **Zustell-Pflicht [L6]:** jeder NEUE Frame-Typ braucht einen `when`-Branch in `WearFrameRouter.fromJson` UND `WearSyncEngine.onFrameJson` (heute `else -> null`, Beweis `WearFrameRouter.kt:46-47`) — sonst stille Verwerfung am Live-Verband (ALLOWLIST ≠ ZUSTELLUNG); Tests mit Router-Verzweigungs-Asserts (§11).

Handy → Uhr (P2W, konfig-seitig):
- `P2WPairConfig(type="p2w_pair_cfg", relayUrl: String, pairingCodeB64: String?, agentId: String, alias: String)`
  - `relayUrl` = Handy-Server-Stand (`PairingManager` KEY_SERVER_URL-Welt, `relay_url.v1`-Vault-Pfad-Norm — nur Name, kein Wert im Doc).
  - `pairingCodeB64` = Bearer-Kopplungscode, Base64 (RFC 4648, Norm wie `WearPinConfig.hashBase64`), damit JSON-konfliktfrei. **Geheimnis** — Vertrauensbasis siehe §9 + Uhren-Vault-Regel [L9]; Feld null, wenn Handy keines hält (fail: Uhr bricht mit `cfg_invalid` ab).
  - **KEIN `pairingPasswordB64` — BESCHLUSS [L1] (fail-closed, Option a):** das W17.2-PW-Tor enrolled mit verifiziertem Passwort UNBEKANNTE Geräte DIREKT (Beweis `android_relay.py:2102-2106`); träfe das Passwort über das Frame die Uhr, könnte sich eine revokierte Uhr mit dem gehaltenen Passwort selbst neu enrollen (= `device_revoke` untergraben). Ohne Passwort im Frame hält Revocation: Enroll läuft NUR über known/approval — unbekanntes Gerät mit Code allein wird am Geräte-Tor rejected → approve-Weg (§5 Schritt 5–8). Ist am Handy ein W17.2-Passwort GESETZT, antwortet das WS-Tor der passwortlosen Uhr fail-closed `password-required` (Passwort-Tor VOR dem Geräte-Tor, Beweis `android_relay.py:4317-4348`) → Uhr meldet `W2PPairEvent{connect_denied, detail=password-required}`; Kopplung dann erst nach Passwort-Leerung (`password_clear`, Admin-Bearer) bzw. am passwortlosen Server. Pflicht-Zweitfaktor NUR auf Sirs expliziten Wunsch (eigene Nachwelle).
  - `agentId` = Uhr-Anker (der fixierte Spiegel-Agent der M1-Engine — gleiche Nomenklatur wie RelayClient agents).
  - Validierung (WearPairingRules): URL non-blank; Code dekodierbares Base64, wenn present; agentId non-blank → sonst REASON-Kurzel wie PinVerifyRules-Form. (Passwort-Validierung entfällt mit [L1].)
- `P2WMode(type="p2w_mode", mode: String)` — Konstanten `MODE_MIRROR="mirror"`, `MODE_OWN="own"`. Der Umschalter (§6). Bestehende `P2WPinConfig` bleibt unverändert in GEGENBEIDEN Modi im Link (PIN bleibt Handy-gepflegt, Roadmap §3).

Uhr → Handy (W2P, Fortschritt/Ergebnis):
- `W2PKeyPresent(type="w2p_key_present", deviceId: String, ikPubHex: String, spkPubHex: String)`
  - `deviceId` = UHREN-EIGENE UUID (auf der Uhr erzeugt, Vault-Spiegel-Norm `PairingManager.deviceId()` — Beweis #6; **nicht** vom Handy vorgegeben).
  - Hex-Norm identisch zum `/key_publish`-Body (Beweis #7). **Nur Pubs** — private Keys verlassen die Uhr nie (IdentityStore-Verband).
- `W2PPairEvent(type="w2p_pair_event", step: String, ok: Boolean, detail: String?)` — Schritt-Konstanten (WearPairingRules): `cfg_received`, `cfg_invalid`, `keys_generated`, `connect_try`, `connect_denied`, `enrolled`, `session_active`. `detail` = strukturierte Relay-Fehlkurzel (`code-in-use`/`device-cap`/`password-required`/`password-invalid` — exakt die `X-Bridge-Error`-Familie, Beweis #2/#3), nie Schlüssel-/Code-Werte.

**Rate/Cap der 4 neuen Frames [L5]** (Parität J4F1): die Uhr-Beine zum Relay bekommen EIGENE Rate-Buckets — NIEMALS `chat_event`/`chat.reply`-Buckets teilen (Beweis `android_relay.py:2686`: ein geteiltes Bucket verdrängt live Chat-Frames); je `W2PPairEvent`-Step ein eigener Rate-/Cap-Satz; `w2p_key_present` max 1 je Guide-Welle; außerhalb der Guide-Welle sendet die Uhr keinen dieser Frames.

Bewusst KEIN neues Frame: Fingerprint (Handy leitet FP selbst aus `ikPubHex` ab), Approve (läuft Handy↔Relay über bestehenden Tor-Draht, Beweis #5), Alias (bestehendes `pairing.device_alias`, Beweis #10), Backfill/Chat-Verkehr (bestehende Relay-Frames, Beweis #14).

## 5. Ablauf Ende-zu-Ende (Handy führt, Uhr tippt nie)

Voraussetzungen: Handy-Slot mit relay verbunden, `:core`-Extraktion geschehen, Uhr-App mit M1-Verband läuft (Link aktiv). Zahlen in Klammern = Beweis-Stelle aus §2.

1. **Start (Handy):** Uhr-Karte → „Uhr eigenständig einrichten". Handy prüft Link (`WearTransport.isConnected` über `WearConnectAware`-Rand); ohne Link: ehrlicher Abbruch-Hinweis.
2. **Konfig (Handy→Uhr):** `P2WMode(mode="own")` + `P2WPairConfig` über den M1-Transport (DataLayer-Prod bzw. TCP-Drill am Emulator-Paar, Beweis #11 — Auswahl-Regel der M1-Engine unverändert). `pairingPasswordB64` fließt NIE ins Frame — BESCHLUSS [L1]: kein Passwort-Transfer, Enroll läuft nur über approve.
3. **Uhr-Schlüssel (auf der Uhr):** Watch-Pairing-Engine (NEU, `:wear`) validiert cfg → erzeugt auf der Uhr: Gerät-UUID (`deviceId`-Vault-Norm) + X25519-Identity/PreKey aus `:core` (`CryptoEngine.x25519Generate`), Versiegelung AndroidKeyStore (Wear OS 5 trägt Keystore; IdentityStore-Verband `:core`). Sends `W2PPairEvent{keys_generated}`.
4. **Uhr→Handy:** `W2PKeyPresent{deviceId, ikPubHex, spkPubHex}`. Handy leitet `fpUhr = CryptoEngine.fingerprintOfPub(fromHex(ikPubHex))` ab und **persistiert deviceId NICHT** (nur im Guide-Fluss im Speicher; Roh-Kennungen bleiben Relay-Welt).
5. **Uhr-Connect Nr. 1:** Uhren-Relay-Client (`:core`-RelayClient, kompakt: WS + key_publish + `/key_get` + `/crypto_hello` + Chat-Frames) startet mit Bearer-Code + `X-Device-Id: <uhr-deviceId>`. Gate-Ergebnis erwartet: **403 `code-in-use`** (unbekanntes Gerät, Tor-Ton der Registry-Welt) → Wiederhol-Welle mit Backoff (3 s, im TTL-Fenster dedupe-frei — die Relay-Seite emittiert nur EINE pairing.request je TTL-Fenster). Ist am Handy ein W17.2-Passwort GESETZT, antwortet das Tor fail-closed `password-required` (Passwort-Tor vor Geräte-Tor) → Uhr meldet `connect_denied(password-required)` und der Fluss zeigt die Kurzel ehrlich; Kopplung erst nach Passwort-Leerung [L1].
6. **Fingerprint am Handy-Screen:** Uhr-Karte zeigt jetzt „Uhr-Fingerprint" (`fingerprintDisplay`). Der Abgleich ist 2-Quellen wie Handy-Onboarding (Beweis #9): Quelle 1 = Handy-seitige Ableitung aus dem über den Wear-Link empfangenen `ik_pub` §4 Schritt 4; Quelle 2 = **agentenseitige B2-Pin-Bestätigung** — die erste `crypto.hello` der Uhr (Schritt 7) wirft am Agenten den LOUD-Pin-Begrüßungs-Fluss mit `fingerprint_display` desselben `ik_pub` (Beweis #8). Sir gleicht die beiden Werte ab. Auf der Uhr erscheint KEIN FP (Uhr-UI-Regel §3 Roadmap: keine Menüs/Einstellungen). Bestätigung des Pins über den BESTEHENDEN B2-Weg.
7. **Freigabe am Handy (Tor):** Relay emittiert `pairing.request` an den Admin-Slot (Beweis #2) → DevicesCard-Panel zeigt die Anfrage wie für jedes weitere neue Gerät (KEIN-DOPPEL). Sir tippt Freigabe → App sendet `pairing.approve` (NUR request_id, Beweis #5) → Relay legt Freigabe TTL 600 s, einmalig an. **Handy-Approve DURCH das Handy ist der komplette Uhr-Pairing-Tor-Verband** — die Uhr wartet nur in der Reconnect-Welle.
8. **Enroll:** Uhr-Connect in der Welle → Gate bestanden → Registry-Entry v2 (eigener Slot, admin=false, Cap-Check gegen 4/8, Beweis #1/#2) → Uhr meldet `W2PPairEvent{enrolled}`. Handy setzt danach den Alias (z. B. „Sirs Uhr") über das bestehende `pairing.device_alias`-Frame (DevicesCard-Rename-Weg, Beweis #10).
9. **E2E je Agent:** Uhr: `POST /key_publish {ik_pub, spk_pub, device_id}` (Pubs-only, Beweis #7) → `/key_get` → `POST /crypto_hello` je onlineem Agenten → `hello_ack` (Session-Broker hat Device-Bezug, B4-Verband; `session_active_own` je Gerät im relay.state). Uhr meldet `W2PPairEvent{session_active}`.
10. **Uhr-Verlauf:** kein lokaler Verlauf → B6-Pfad (Beweis #14): `chat.backfill_request` → `chat.backfill.enc` → Uhren-In-Memory-Store. Umfang K = Koordinator-Sache (§10 D4). **Reihenfolge-Regel [L7]:** die Uhr sendet Chat-/Backfill-Frames erst NACH `W2PPairEvent{session_active}` — Chat ohne E2E-Session trifft den http_chat-Klartext-Guard (403, Beweis `android_relay.py:8879-8886`); Fehlfall = ehrliche Uhren-Zeile (§8-Welt), KEIN Wiederhol-Spam.
11. **Fertig (Handy):** Uhr-Karte: „Eigenständig (eigenes Netz)". Mitgelt-Spiegel für diese Uhr ruht (§6). Abhak „ohne Uhr-Tipp-Arbeit" = Schritte 3–10 sind Uhr-seitig vollautomatisch ohne jedes Tap.

## 6. Modus-Umschaltung Mitgelt ↕ Autonom

- **Richtung own→ zurück auf mirror:** Handy-Uhr-Karte toggelt → `P2WMode(mode="mirror")` — der Guide-Fluss ist damit zu Ende konfiguriert, Handy löscht seinen Guide-Speicher (`deviceId`/FP) sofort. Uhren-Seite: eigener Relay-WS sauber schließen (Close, kein Timeout-Rad), Identity/Gerät-UUID **bleiben** (Registry-Entry existiert weiter — Reconnect OHNE Tor, Beweis #1: bekanntes Gerät), In-Memory-Verlauf verwerfen (keine Doppel-Quellen), M1-Verbraucher wieder an den Transport.
- **Nebeneinander-Verband (eine Uhr, ein aktiver Modus):** im own-Modus sendet die Handy-Engine KEINE `p2w_chat_snapshot/p2w_chat_delta`; der Link trägt dann NUR `p2w_pin_config` (je `pinEpoch`-Sprung, bestehende `observePinEpoch`-Welt) + `p2w_mode` + `p2w_pair_cfg` (nur im Guide). Mirror-Typen, die im own-Modus ankommen (z. B. Race beim Wechsel), verwirft die Uhr still — Router-Verband wie M1 (Beweis #12).
- **PIN-Spiegel (beide Modi, unverändert):** `P2WPinConfig`-Regel aus dem M1-Vertrag gilt weiter; Verify LOAKAL (PBKDF2-Regeln bleiben, `WearPinGate` unverändert). Lag-Verband §10 D9.
- **Was mit der Mitgelt-Sitzung passiert:** die Spiegel-Sitzung ENDET bewusst beim own-Start (kein Nebeneinander-Spiel — sonst divergieren Uhren-Verlauf und Handy-Spiegel); beim Rückwechsel wird frischer Snapshot geladen (M1-Connect-Verband `onTransportConnected` unverändert). Die Handy-Chat-Platte selbst bleibt unberührt.
- **Keine Auto-Umschaltung:** Link-Verlust löst KEINEN Moduswechsel (D6) — eigenständiger Wechsel ist ein bewusster Handy-Act.

## 7. Offline-Beweis (Flugmodus-Drill)

Beweis-Abhak Roadmap M2. Vorbereitung: Ablauf §5 vollständig durch; Uhr koppelt am EIGENEN Netz (WLAN/Emulator-Drill-Verband), Handy-Slot admin. **Drill-Vorbedingung [L3]:** `relay-devices.json` am Handy EXISTIERT und der Handy-Slot ist Admin — bei leerer/korrupter Registry ist der erste Connecter Selbst-Adoption und wird OHNE Approve ADMIN (Beweis `android_relay.py:2090-2095`); im Drill könnte sonst die Uhr zum Admin werden. Vor jedem Drill: Registry-Existenz + Admin-Status am Handy prüfen (DevicesCard); langfristig wird Enroll an das Passwort-/Freigabe-Tor gekoppelt ([L1]-Verband).

1. Vor-Check Uhr: Kopfzeile „Eigenständig (eigenes Netz)" (Roadmap §5-Wort); Uhr-Text → Agent → Antwort auf Uhr (Beweis im Relay-Log: `chat.reply.enc` an den Uhr-Slot; Uhren-Bubble sichtbar).
2. **Handy → Flugmodus AN.** Handy-Slot fällt (relay.state devices[] zeigt Handy offline); die Uhr-Slot-Kette bleibt UNBERÜHRT (keine gemeinsame Session, je Gerät eigene E2E — Beweis #1/#14-Verband).
3. Uhr weiter nutzbar **ohne** Handy: Text senden → Agent antwortet; Voice: Diktat → `POST /media` am Uhr-Bein; Playback über den bestehenden Media-Weg des Uhren-Clients.
4. PIN-Gate am Uhren-Öffnen funktioniert (Spiegel-Stand aus Schritt-Persistenz, kein Handy nötig).
5. Handy → Flugmodus AUS → Handy-Slot reconnect (eigener Slot, kein Doppel-Log), DevicesCard listet Uhr online; kein Re-Pairing nötig (Registry-Tor überspringt bekannte Geräte) — solange der Kopplungscode steht [L2].

**Re-Provision-Weg [L2]:** Code-Rotation/Epoche-Bump (`set_pairing_code` bumped die `pairing_epoch` atomar mit dem Code, Beweis `android_relay.py:3515-3530`) macht das Uhren-seitig gespeicherte `pairingCodeB64` tot — OHNE Weg hängt die Uhr dauerhaft ab. Design: Handy bietet LOUD **„Uhr neu koppeln"** (DevicesCard/Uhr-Karte) an; Re-Provision = frisches `p2w_pair_cfg` über den Live-Link → die Uhr ersetzt Code+`relayUrl` im Vault [L9] und §5 läuft erneut (Enroll/Epoche nach dem Tor des neuen Codes). Alternative nur auf Sirs Wunsch: device-gebundener Enroll-Freshtempel je Epoche.
6. Negativfall (beweist Ehrlichkeit): Uhr ohne eigenes Netz → ehrliche Offline-Zeile (§8), keine Phantom-„arbeitet…"-Zeile, Wiederverbund beim Netz-Rückkehr ohne Setup.

## 8. UX-Zeilen (Roadmap §5 wörtlich + neue Entwürfe)

Roadmap-Fix (Uhr-Seite, unverändert übernommen, Strings ×3 Locales):
- Erste Öffnung ohne Handy-Sitzung: „Starte zuerst FlipsiBridge auf deinem Handy."
- Mitgelt-Modus, Handy außer Reichweite: „Handy nicht verbunden — Agent nicht erreichbar. Handy verbinden ODER Uhr eigenständig einrichten (Handy-App → Uhr)."
- Autonom-Modus: Statuszeile „Eigenständig (eigenes Netz)".
- Neue Nachricht: nur Vibration + Zähler — kein Ton, kein Doppelprompt.
- Voice-Abspiel auf der Uhr: ein Tap → Abspielen, zweiter Tap → Stop.

Neu (Entwurf, Strings-Welle): Handy-Uhr-Karte Fluss-Zeilen — „Uhr eigenständig einrichten" (Start) · „Uhr-Fingerprint" (+ Code-Wert) · „Freigabe unter Geräte" (Verweis auf Anmelde-Tor-Panel) · „Eigenständig (eigenes Netz)" (Beweis-Status) · Ablehnungs-Zeilen je `connect_denied`-Kurzel. Uhr-Offline-Zeile Eigennetz-Ausfall: „Kein Netzwerk — Agent nicht erreichbar." (Entwurf, D10).

## 9. Security-Notizen (knapp, bewusst ehrlich)

- **Geheimnis über den Wear-Link:** NUR `pairingCodeB64` läuft über die gerätekoppelte Wear-Verbindung — gleiche Vertrauensstufe wie der M1-PIN-Spiegel (`P2WPinConfig` trägt PIN-Material über denselben Kanal); TCP-Drill nur Emulator-Testband. `pairingPasswordB64` wird NIE ausgeliefert — BESCHLUSS [L1] (fail-closed, hält Revocation); ein Pflicht-Zweitfaktor für den Uhr-Enroll bleibt NUR auf Sirs Wunsch (D2, eigene Nachwelle).
- **Logcat-Redaktion an der Uhr [L4]:** unbekannte/verworfene Frames werden NICHT roh geloggt (heute `Frame verworfen (kein W2P-Typ): ${json.take(48)}`, Beweis `WearSyncEngine.kt:449` — neue Frames mit Code-Material könnten sonst in Logcat landen). Verwerf-Log nur noch `type`/`step`/Fehlkurzel; der `P2WPairConfig`-Pfad ist EXPLIZIT logfrei; Beweis-Zeilen über Längen (`code_len`/`text_len`) statt Inhalt.
- **Uhren-Seitenspeicher [L9]:** `pairingCodeB64` nur im Uhren-Vault-Spiegel (Muster `relay_url.v1`-Vault-Pfad-Norm wie `PairingManager.deviceId()`, Beweis #6), NIE Prefs-Klartext; mit [L1] erreicht kein Passwort die Uhr.
- **Keys:** private Uhren-Keys verlassen die Uhr NIE (Pubs-only-Frames; `/key_publish` bleibt Pubs-only, Beweis #7). Fingerprint-Ableitung 2-Quellig (§5 Schritt 6); kein TOFU-Stillweglassen — agentenseitiger Pin-Fluss bleibt LOUD.
- **Handy hält nichts dauerhaft:** Uhr-`deviceId` nur im Guide-Fluss im Speicher (D8); FP-Anzeige reine Ableitung.
- **Tor-Familie bleibt Fail-Closed:** Non-Admin-Approve, TTL-Verbrauch, Cap-Ruf, IP-Rate-Chain unverändert (Beweis #2/#3); Revoke der Uhr läuft über das bestehende `device_revoke` (Beweis #4) — gleiche 2-stufige DevicesCard-Welt.
- **relay.state-Kennungen:** App kennt nur Masken (PII-Regel) — unverändert auch für die Uhr.

## 10. Offene Koordinator-Entscheidungen (EXPLIZIT)

- **D1 — Uhr-Karten-Platz:** eigene Karte nach DevicesCard (Empfehlung) vs. Sektion in DevicesCard; Approve/Revoke verbleiben in jedem Fall im bestehenden Tor-Panel.
- **D2 — Geheimnis-Transport: ENTSCHIEDEN [L1]** — Kopplungscode per `p2w_pair_cfg` JA (wie M1-PIN-Spiegel), W17.2-Passwort NIE im Frame (fail-closed, hält `device_revoke`); Pflicht-Zweitfaktor nur auf Sirs Wunsch (Nachwelle).
- **D3 — Uhr-Verlags-Haltung:** In-Memory + `chat.backfill_request` je Start (Empfehlung, PII-sauber) vs. Uhr-lokale Platte (NUR mit Sirs GO).
- **D4 — Backfill-K für die Uhr:** Empfehlung 50 (Parität `P2WChatSnapshot`-Cap M1), Rahmen bleibt Relay-Contract K ≤ 200.
- **D5 — B2-Pin-Bestätigungs-Wort:** bleibt am Agent-Fluss (bestehend, Empfehlung) — eine Handy-geführte Bestätigungs-Zeile wäre Adapter-Release, nicht M2-Gate.
- **D6 — Auto-Wechsel bei Link-Verlust:** NEIN (Empfehlung) — Moduswechsel nur am Handy.
- **D7 — Alias-Vergabe:** nach Enroll vom Handy via bestehendem `pairing.device_alias`.
- **D8 — Uhr-`deviceId`-Handling am Handy:** nur im Guide-Speicher, kein Prefs-Persistieren (PII-Regel).
- **D9 — PIN-Spiegel-Lag:** akzeptiert (PIN-Kanal bleibt der Wear-Link — bewusst KEIN PIN-Weg über Relay).
- **D10 — Uhr-Offline-Zeile bei Eigennetz-Ausfall:** Text-Entwurf im §8, final in Strings-Welle.
- **D11 — Cap-Reserve:** Uhr konsumiert Slot 2 von 4 (Default-Cap); kein Verband nötig — `device-cap`-Fehlerton trotzdem im Drill abdecken.
- **D12 — Voice-Bytes im own-Modus:** über die bestehenden Relay-Media-Routen am Uhr-Bein (POST/`media_refetch`-Verband), bewusst KEIN neuer Wear-Datei-Kanal dafür.

## 11. Test-Pflicht

- `:wearcontract` JVM: Gson-Roundtrip je NEUEN Frame — exakt 4: `P2WPairConfig`, `P2WMode`, `W2PKeyPresent`, `W2PPairEvent` (Form wie `WearFramesGsonRoundtripTest`) — plus Regression über die bestehenden **9** Typen [L8], `WearPairingRules`-Validatoren (cfg-Felder, Step-Konstanten, Mode-Konstanten), Fehlformen (Code/Base64-Kurzel).
- Router-Zustell-Asserts [L6]: je neuem Typ der Nachweis, dass `WearFrameRouter.fromJson` UND `WearSyncEngine.onFrameJson` zustellen (kein `else -> null`-Verwerfen; ALLOWLIST ≠ ZUSTELLUNG).
- Rate/Cap-Tests [L5]: eigener Bucket je `W2PPairEvent`-Step, `w2p_key_present` max 1 je Guide-Welle, kein geteiltes Bucket mit `chat_event`/`chat.reply`.
- Logcat-Redaktions-Prüfung [L4]: Verwerf-Log ohne Frame-Inhalt (nur `type`/`step`/Kurzel), `P2WPairConfig`-Pfad logfrei (Beweis-Zeile über `code_len`/`text_len`).
- Handy-Suite 722 grün unverändert (M2-Gate; `:core`-Extraktion-Abhak aus Roadmap v1 M1).
- Drill-Kette: §5-Schritte 1–11 am Emulator-Paar (TCP), danach §7-Flugmodus-Drill; Beweis-Zeilen je Schritt (Empfangs-Logcat wie Lane-J-Verband der M1-Engine).
