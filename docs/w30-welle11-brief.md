# W30 WELLE 11 — PC-Bau-/Drill-Welle (M2-Drills + Re-Drills a/c/e + Suite + PC-Aus)

**Auftrag:** WoL → Bau ALLER Module am HEAD 7398873 (inkl. NEUEM :core) → M2-Drills (Uhr-Enroll ohne Uhr-Tipp-Arbeit, Eigen-Slot, Uhr-Eigen-Chat, Modus 2) → Re-Drill (a) mit IPv4-Bind-Fix + (e) Bruch-Detekt + (c)-Render-Residual-Diag (W25-Maße) → Suite-Beweise → Evidence → **PC RUNTER (Sirs Order)**.

## HART-REGELN (wie Welle 9)
KEIN git push (Compile-Fixes = lokale Commits am kibot `w30-w11: …`, Einzeldateien per scp nachziehen); docs/roadmap.md NIE; Prod-Relay/Sirs Prozesse unberührt (Drill-Relay NUR 127.0.0.1:8791 am PC); ComfyUI/Sirs Desktop-Apps unantastbar; Passwörter/Keystore-Werte/Kopplungscodes NIE in Logs/Reports (nur Pfade/Längen); deutsch; je Phase EXIT-/Zeugen-Beweise ins Log; bei Nicht-Fertigwerden: Handoff-Notiz /root/w30-evidence/welle11/handoff.md (Phasen-Stand, PIDs, Gates) + ehrliches Teil-Ergebnis.

## 0. IST-STAND
HEAD 7398873. @Test-SOLL: **:core 361** (NEU, erster PC-Compile — Split-Package crypto [K-Risiko]: bei rotem K2-Incremental Glue nach …crypto.android, 1 Import-Umstellung, Commit), **:wearcontract 75**, **:wear 72** (VM-Import-Fix 7398873 drin), **:app 604**. Fixes seit Welle 9: 7cda7d1 ChatRestoreGate, 5e9770b Drill-Server-IPv4-Bind (Erwartung: Bind-Log `Drill-ServerSocket 127.0.0.1:8792 offen (Inet4Address)` + procnet tcp4-LISTEN `0100007F:2258`), M2-K/L/L2-Verband (WearPairingEngine, WearRelayClient/Wire/Rules in :core, WearOwnChatStore/Bridge, WearCard/DevicesCard, Strings ×3). Muster-Evidence: /root/w30-evidence/welle9/ (Prep/Bau/Drill-Skripte w9_*.ps1 wiederverwendbar als Kopie-Vorlage), Drill-Skript-Basis /root/w30-evidence/m1-infra/scripts/, Welle-7-Boot-Muster /root/w30-evidence/m1-drill3/scripts/w3i_*.ps1.

## 1. WO — PC aufwecken (~5 min)
`bash /root/.hermes/scripts/wake-standpc.sh`; falls zu: 3-4 weitere wakeonlan-Pulse ~30 s Abstand; Beweis TCP 22 UND 3389 offen + `ssh stand-pc echo OK`.

## 2. INF — Drill-Relay vom HEAD-Stand (~15 min)
1. Standard-Check: qa_w30-Skripte, Keystore-Test-Path (C:\Dev\fb-setup ODER C:\root\keystores — Inhalt nie lesen), qemu/adb-Reste leer, Port 8791 frei.
2. **Drill-Relay NEU:** NICHT den alten w30_relay.py aus M1 fahren (hat KEINE B4-Multi-Gerät-/Uhren-Tor-Beine!) — `scp /root/FlipsiBridge/tools/android_relay.py stand-pc:C:/Dev/qa_w30/w30_relay_m2.py`. Start mit Drill-Env (EIGENER Drill-Test-Code aus der Drill-Env-Datei/Setup, NIE Prod-Code; ANDROID_RELAY_HOST=127.0.0.1, PORT=8791, ALLOW_PLAINTEXT=1, eigener State-Dir z.B. C:\Dev\qa_w30\state_m2\). Fake-Agent w30_agent.py wie M1 starten (AGENT_READY). ADB-Keeper via WMI.
3. **[L3] Registry-Seed (PFLICHT vor jedem M2-Drill):** Drill-Relay-State mit Handy-Admin vorbereiten ODER Handy-Enroll VOR der Uhr durchführen (erster Connecter = Admin-Gefahr: die Uhr darf NICHT der erste/Admin werden; nach M2-L-Test-Muster seeden).
4. Liveness: /password_status 200 mit Bearer=Drill-Code; P2 ping; netstat-Listener 8791.

## 3. TAR/PREP — Baum + Keystore (~15 min)
Wie Welle 9 (Phase TAR + PREP): Tar vom HEAD (Doppel-Excludes), sha256 kibot==PC, Remove-Item fb-src + Extract + local.properties zurück, Verifies (github/play/main, wear/main, wearcontract/main, **core/src/main**, settings include(:core)+(:wear)+(:wearcontract)), Soll-Versionen (app 61/0.18.3, play 124, wear 1/0.1.0), Quellen-Inventar-Diff, **Keystore je app\root\keystores UND wear\root\keystores UND C:\root\keystores** ([5-keystore]-Counts). FIX-Quellenstand-Marker (Select-String je Trefferzahl): TcpServerTransport `IPV4_LOOPBACK` ≥1; core/…/client/ `WearRelayClient.kt`+`WearRelayOkHttpWire.kt`+`WearRelayRules.kt` existiert; WearSyncEngine `startPairGuide` ≥1; SettingsHome `WearCard` ≥1; ChatScreen `ChatRestoreGateRules` ≥1.

## 4. BAU — Gates mit EXIT + [count-*] (~45 min, Budget 3 Fix-Runden)
- [g1] `:core:test` → EXIT=0, tests=361 failures=0
- [g2] `:wearcontract:test` → 75/0
- [g3] `:wear:assembleDebug` → EXIT=0; [g3t] `:wear:testDebugUnitTest` → 72/0
- [g4] `:app:assembleGithubDebug` → EXIT=0; [g4t] `:app:testGithubDebugUnitTest` → 604/0
- [g5] `:wear:assembleRelease` → EXIT=0 (lint-baseline aus Welle 9 im Baum)
- [g6] `:app:assembleGithubRelease` + `bundleGithubRelease` + `bundlePlayRelease` je EXIT=0
- Signaturen: apksigner verify --print-certs je Release-APK (DN CN=FlipsiBridge), jarsigner je AAB; wear-Release-SHA-256 gegen Welle-9-Digest 1da108d9… vergleichen und ins Log.
- Compile-Fix-Runden am kibot committen + scp Einzeldatei; UTF-16-Log-Decoding-Falle (Welle-9-§5). Test-Result-Zips w11-tests-*.zip.

## 5. DRILL-SETUP — Emulator-Paar (~20 min)
Welle-7-Muster: Uhr wear_test@5554 (WMI-Breakaway, -no-snapshot, BOOT-Charakteristika watch), Phone test_device@5556 MIT -writable-system + adb root + remount + hosts (Backup + `10.0.2.2 dashboard.lan`) + flip-hosts-probe RC=0; **NEU: Uhr-Emulator ebenfalls hosts prüfen** — Eigen-Modus verbindet DIREKT zu dashboard.lan:8791 → Uhr braucht `10.0.2.2 dashboard.lan` in /etc/hosts (Uhr-Emu evtl. auch -writable-system+remount) UND wear-App-NSC-Cleartext für dashboard.lan (wear res/xml network_security_config prüfen — fehlt die Ausnahme: NSC-Eintrag als Compile-Fix mit Commit w30-w11). Gates: wear_drill_tcp=1 je Gerät, forward tcp:8792 tcp:8792 NEU, RECORD_AUDIO-Grant an at.flipsi.bridge.wear, logd-Leben >0 je Gerät, Uhr-Gboard disabled (Erbe). Install beider Debug-APKs (Fix-Stand). Handy-Paarung am Drill-Relay (Code aus Drill-Env, 24/24-Maske M1-Muster) → Handy=Admin → E2E-Session grün (M1-Muster). Uhr-App-Start: Spiegel-Modus verbindet via TCP-Drill (procnet ::1→**127.0.0.1** IPv4-LISTEN 0100007F:2258 + Bind-Log-Zeile = 5e9770b-Beweis!).

## 6. M2-DRILL 1 — Uhr-Enroll OHNE Uhr-Tipp-Arbeit (~30 min) — M2-Kern-Beweis
1. Handy: WearCard (SettingsHome) öffnen → Guide starten (Schritte-Liste sichtbar, A11y-Dump). cfg-Transfer läuft über den Spiegel-Kanal ([L1] kein Passwort im Frame — Relay/Logcat nie Passwort-Zeile!).
2. Uhr: KEIN Tipp-Arbeit — Uhr empfängt p2w_pair_cfg → erzeugt Keys (X25519 IK+SPK) → sendet w2p_key_present (NUR Pubs — Journal/Logcat: keine Private-Keys, nur ik_len/spk_len).
3. Handy: Fingerprint-Block in der WearCard sichtbar (Dump-Beweis) → Approve-Tap.
4. Relay: Uhr-Tor enrollt die Uhr (key_publish POST im Journal, Eigen-Slot: Uhr als eigenes Gerät in der Registry/devices[], NICHT Phone-Slot-Kick! — Journal ohne „Replacing previous phone connection").
5. Uhr: E2E-Session (key_get→crypto_hello→hello_ack) → notifySessionActive → Uhr-Statuszeile „Eigenständig (eigenes Netz)" (A11y). procnet-Uhr-EST zu 10.0.2.2/dashboar­d.lan:8791 (eigene Relay-WS!).
Je Schritt Beweis: Journal-Zeilen, procnet, A11y-Dumps (m11_*), Screens. Zeitbox 30 min; FAIL → Zeugen + Handoff, KEIN App-Selbst-Fix am M2-Verband (zurückmelden).

## 7. M2-DRILL 2 — Uhr-Eigen-Chat + Modus 2 (Handy weg) (~25 min)
1. Uhr-Composer: 2 Sends (`w11-m1`, `w11-m2`, frische Dumps, keyevent-67-Regeln) → je `POST /chat` DER UHR im Journal (chat.text.enc IN von device=Uhr, AUTOREPLY) → `chat.event.enc` zurück → Uhr-Antwort-Bubble (Dump + WearOwnChatStore run-as-Zeuge falls zugreifbar).
2. **Modus 2:** Phone `am force-stop at.flipsi.bridge` (PID-weg-Beweis) → Poll 60 s: Uhr-WS bleibt EST (procnet :8791 EST, Journal KEIN Uhr-Disconnect) → 1 weiterer Uhr-Send + Antwort (Beweiskette ST1-ST4 wie M2-Drill-1). Uhr = weiter funktionsfähig ohne Handy = M2-Beweis (b).
3. Spool (falls Zeit): Relay-Neustart-Pause → Uhr-Send im Offline-Fenster → QUEUED (Store) → Relay zurück → idempotenter Flush (derselbe Text genau 1×, Journal-Count).

## 8. RE-DRILL (a) — sendText-Kette Spiegel-Modus (~15 min)
Zurück in Spiegel-Modus (P2WMode mirror, §6-Rückwechsel — A11y-Zeile). 2 Sends je Brief-Regel. SOLL mit IPv4-Bind: ST2 `w2p_text erhalten: client=… text_len=…` + `w2p_text → sendChat` + POST /chat + AUTOREPLY + Echo-Bubble → **Bug-1 GESCHLOSSEN**. Falls ST2 weiter leer: Uhr-TX-Zähler/Forward-Stat (adb forward --list, ss am PC) + ehrlicher Befund (kein Selbst-Fix).

## 9. RE-DRILL (e) — Bruch-Detekt mit echter Kette (~15 min)
Spiegel-Modus: force-stop Phone → mit IPv4-Kette erreicht FIN/RST die Uhr (IoException-Verband) → Uhr-Offline-Zeile + Backoff-Runden (Uhr-Logcat) → Phone-Relaunch → Journal `101` + `Phone connected` → Uhr-EST-Rückkehr ≤ ~10-15 s OHNE Uhr-Relaunch (Poll-Protokoll 2 s über 90 s, Skriptkopie als Beweis ohne am start).

## 10. RE-DRILL (c)-DIAG — Render-Residual W25-Maße (~15 min, NUR Diagnose, KEIN Fix)
Chat-Tab-Tap am Phone (Kaltboot davor). Falls Liste leer: (1) frischer Dump, Geometrie der Item-Zone (bounds) notieren; (2) `input swipe` scroll-up + ZWEITER Dump — erscheinen Agenten-Zeilen = Clip/Viewport-Klasse; (3) Screen-PNG scp nach kibot + PIL-Zonen-Messung (Panel-Farbe vs Zeilen) gegen BridgeScreen.kt :987-991-Verband; (4) ChatRestoreGate-Heilung mitbeweisen: nach Scroll/Interaktion erscheint Verlauf (7cda7d1-Wirkung) — dann Gatter-Fix grün + Rest-Renders klassifiziert. Befund + Zeugen an Koordinator, KEIN Layout-Edit.

## 11. SUITE + EV + AUS (~20 min)
Suite-Zahlen aus Gate-Logs dokumentieren (361/75/72/604 + Release-Sig-Zeilen). Evidence: `C:\Dev\qa_w30\out\w11\{pc-logs,screens,scripts}` → `scp -r stand-pc:C:/Dev/qa_w30/out/w11 /root/w30-evidence/welle11/` + ls-Beweis VOR jedem Kill. Report `/root/w30-evidence/welle11/report_m2_pc_lane.json` (status GRÜN/GELB/ROT + je Drill-Bein Beweise + suite + offene_punkte). Dann eigene PIDs (Emus emu kill, Relay/Agent/Keeper je PID) räumen, `shutdown /s /t 60` OHNE /f, zweistufiger Aus-Beweis (TCP 22+3389 zu + HA sensor.stand_pc_power <5 W — Skill standpc-remote-wartung MCP-First).

## Zeit-/Iterations-Guard
Gesamt ~3 h. Reihenfolge strikt: BAU → DRILL-SETUP → M2-1 → M2-2 → (a) → (e) → (c)-Diag. Bei Zeitnot: M2-Beine VOR Re-Drills; Handoff-Pflicht bei Abbruch. Umgebungszustand (PIDs, Gate-Stand, out\w11-Stand) in die Handoff-Notiz.
