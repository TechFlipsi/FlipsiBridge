# W30 WELLE 9 — Bau-/Drill-Brief (morgiger Tages-Tick: WoL → Rebuild am HEAD → Delta-Re-Drill a/c/e → Suite → PC-Aus)

**Auftrag (Sirs Order):** Stand-PC falls benötigt, danach wieder AUS. Welle 9 = einmal am Tag wach: **WoL → Rebuild am HEAD (Bug-Fixes aus Lane J) → Basis-Smoke → Delta-Re-Drill NUR (a)/(c)/(e) → Suite-Beweise → Evidence → PC RUNTER.** Datum: Di 01.12.2026 (Nacht-Tick vom 30.11. hat dies vorbereitet; PC ist AUS seit 21:35, Beweis TCP 22+3389 zu + sensor.stand_pc_power 4,24 W).

**Basis-Dokumente (gelesen, verifiziert 30.11.):** `/root/.hermes/lists/w30-goal.md` (GOAL-SSOT), `/root/w30-evidence/m1-drill3/report_m1_lane_i.json` (Frisch-Zyklus + a/c/e-Befunde), `/root/w30-evidence/m1-drill3/report_m1_lane_j.json` (Bug-Fixes + Hypothesen), `/root/w30-evidence/m1-fix-lane-g/report_m1_lane_g.json` (Senden-Wiring), `/root/w30-evidence/m1-build/report_m1_lane_b.json` (Bau-Gates-Format + Prep-Standard).

## 0. STATUS-BASIS (am kibot verifiziert, nicht raten)

- **HEAD:** `55b7ed6` = `w30-w24b: Onboarding-Tablet-Cap …` (30.11. spät; danach keine Commits mehr). Dazwischen seit f536232 nur Design-Doc-Commits (m2k/m2l/m2m — `docs/` only, kein App-/Wear-Code). Lane-J-Commits: **69597a5** (Uhr-Auto-Reconnect: Runden-Loop, Backoff 300→600→1200→2400 ms, Cap 5 s via `(BACKOFF_BASE_MS shl attempt…).coerceAtMost(BACKOFF_CAP_MS)`, Fehl-Runde ohne false-Callback, ESTABLISHED resetet) + **f536232** (sendFrame-/sendFile-Verluste werden geloggt + Handy-Empfangs-Zeilen je w2p-Feld + 6 Neu-Tests). **NEU W24b (Sir-Tablet-Foto 30.11., Design-No-Go):** `55b7ed6` — Wizard-Tablet-Cap (`WindowFoldRules.onboardingContentCapDp`, EINE Breiten-Fibel 640 dp je EXPANDED, Box TopCenter-Wrap wie Settings/Cron) + Sprach-Kachel-Zentrier-Fix (min-Höhe 72 dp INNERHALB der Box statt an der Card — fillMaxSize ist unter unbeschränkter Höhe der scrollbaren Spalte ein No-Op, Text klebte oben, auf JEDEM Gerät).
- **Geändert seit Lane H (8 Dateien, nur eigene):** `wear/…/TcpClientTransport.kt`, `wear/…/TcpClientTransportTest.kt`, `wear/…/WearChatViewModelTest.kt`, `app/…/wear/WearSyncEngine.kt` + W24b: `app/…/ui/onboarding/OnboardingScreens.kt`, `app/…/ui/rules/WindowFoldRules.kt`, `app/…/ui/rules/WindowFoldRulesTest.kt`. FARBVERBOT-Zonen (ChatScreen.kt, RelayClient.kt, chip-Logik) unberührt — die bleiben auch heute unberührt.
- **Suite-Ist laut Reports:** wearcontract **42/0-Fail** (lane_b Gate 1), wear **43/0** (lane_b Gate 3; @Test-Zählung 10+3+16+10+4 = 43 an 577d404/3122fb8 gleich — Beweis gegen beide Commits geführt), app **911/1** (lane_b Gate 5) mit dem 1 Fail = AppLockPinExportTest-Epoch (Test-Bug, geschlossen durch 27dcccb + cfe370a, lane_h re-bewies **911/911**).
- **Neu am HEAD:** wear-Tests = **43 + 6 Neu = 49 @Test** am f536232 (grep-Beweis: RulesTests 10, TcpClientTransportTest **6**, WearChatViewModelTest **19**, WearFrameCodecTest 10, WearPinGateTest 4). App-Seite unverändert (911-Soll), wearcontract unverändert (42-Soll).
- **Drill-Stand:** (b) Mikro→POST /media→Agent-Echo **VOLLGRÜN** (lane_i); (d) Zero-Setup + Offline-Zeile **GRÜN** (lane_h/i) → heute DELTA-SKIP mit PASS-Verweis. OFFEN und heute zu re-drillen: **(a) Uhr-Text-Sendeframe stirbt** (TX=0), **(c) Phone-Chatliste nach Kaltboot LEER** trotz vollem Store, **(e) Uhr-Auto-Reconnect fehlt**.

**HART-Regeln für die ganze Welle:** KEIN git push (nur lokale Commits am kibot), `docs/roadmap.md` NIE anfassen, Prod-Relay/Adapter nie roh killen (Drill-Relay nur 127.0.0.1:8791 am PC), ComfyUI/Sirs Desktop-Apps unantastbar, Passwörter/Keystore-Werte/Tokens nie in Brief/Chat/Logs/Reports (nur Pfade wie `C:\Dev\fb-setup\flipsibridge.signing.properties`), Codes/Keystore-Inhalte nie drucken, alles auf DEUTSCH, je Phase EXIT-/Zeugen-Beweise ins Log, Sirs Order: **PC am Ende AUS**.

## 1. PHASE WO — Stand-PC aufwecken (Zeitbox ~5 min)

1. **Vor-Check (Steckdose-Verband):** HA-Status `sensor.stand_pc_power` (Verband der Steckdose — die Steckdose selbst ist NIE ein Werkzeug, nichts schalten). Power ~0–5 W = PC aus → Schritt 2.
2. **WoL-Standard:** `bash /root/.hermes/scripts/wake-standpc.sh` — Skript macht intern: TCP-22-Vorprobe (läuft evtl. schon → Exit 0), 2× `wakeonlan f0:2f:74:1c:23:80`, Poll 24×5 s (~130 s Budget), Fehl-Fall: Meldung „Steckdose switch.stand_pc prüfen“.
3. **Multi-Runden-Regel (WoL-Burst kann leer laufen):** bleibt TCP-22 nach dem 1. Skriptlauf zu → **3–4 weitere Wakeonlan-Pulse im ~30-s-Abstand** + weiterpollen (je 5 s). Erst nach >3 Runden ohne TCP als „WoL-Kandidat“ an Sir melden — nicht früher.
4. **Aufweck-Beweis:** TCP-Probe 22 **UND** 3389 offen (bash `/dev/tcp/192.168.178.185/PORT`; ICMP/Ping = KEIN Beweis). Danach `ssh stand-pc echo OK` (Exit 0 als Zeuge ins Log).

## 2. PHASE INF — PC-Infra-Check (Zeitbox ~10 min)

1. `ssh stand-pc`: `dir C:\Dev\qa_w30` vorhanden (Relay-/Agent-/Drill-Skripte), `C:\Dev\fb-setup\flipsibridge.signing.properties` + `*.jks` vorhanden (= **Keystore-Props-Test-Path**, nur Existenz prüfen — nie Inhalt ausgeben).
2. **Über-Nacht-Reste:** `tasklist | findstr /i "qemu emulator netsimd"` → erwarte LEER (PC war aus). adb devices → erwarte leer. Falls doch Reste: Kill-Zug nach Abschnitt 4.1.
3. Port 8791 frei: `netstat -n | findstr ":8791"` → leer (PC frisch gebootet). Falls belegt: `w30_ensure_running.ps1`-Log lesen, NICHT doppel-spawnen (`w30_spawn.ps1` bricht bei belegtem Port ab).

## 3. PHASE TAR — Quellen-Tar am kibot + Transfer (Zeitbox ~5 min)

1. Am Git-Root `/root/FlipsiBridge`:
   `git archive --format=tar.gz -o /tmp/fb-w9.tar.gz HEAD -- hermes-android-bridge ':(exclude)hermes-android-bridge/artifacts' ':(exclude)artifacts' ':(exclude)hermes-android-bridge/build' ':(exclude)build'`
   **Tar-Excludes in BEIDEN Präfix-Varianten** (mit und ohne `hermes-android-bridge/`- Präfix) — lane_b-Falle: ein Tar aus dem Subdir trägt KEIN Top-Level-Präfix und die Excludes greifen dann auf der anderen Variante. git archive trägt nur getrackte Dateien (local.properties/Keystore sind eh nie im Tar) — die Doppel-Excludes sind Immunität, kein Ersatz für die Prep-Verifies.
2. **Tar-Beweis VOR Transfer:** `tar -tzf /tmp/fb-w9.tar.gz | head -3` → Top-Level = `hermes-android-bridge/…` (Prep-Skript erwartet genau das: `C:\Dev\fb-src\hermes-android-bridge`); Datei-Größe loggen (lane_b-Referenz ~1,07 MB).
3. `scp /tmp/fb-w9.tar.gz stand-pc:C:/Dev/fb-src.tar.gz` + `sha256sum` je Seite (Zeugen-Zeile).

## 4. PHASE PREP — PC-Baum frisch + Keystore (Zeitbox ~10 min)

Fahr laut Beweis-Stand `/root/w30-evidence/m1-build/w30-m1b-prep.ps1` (Beweiskopie am kibot), Welle-9-Änderungen fett:

1. **local.properties retten** (VOR Remove-Item!): aus altem Baum → `C:\Dev\fb-setup\local.properties.w30-rescue`; beide Rescue-Pfade loggen.
2. `Remove-Item C:\Dev\fb-src -Recurse -Force` (Stale-Klassen-Falle) + `[0-removetree] still-there=`-Beweis.
3. `tar -xzf C:\Dev\fb-src.tar.gz -C C:\Dev\fb-src` (Windows-tar; W32-skip-Falle → danach Verifies!) `[1-extract] EXIT=`.
4. `local.properties` zurück → `[2-props-restored] EXIT=`.
5. **Verifies:** `app\src\github`, `app\src\play`, `app\src\main`, `wear\src\main`, `wearcontract\src\main`, `gradlew.bat` je exists=TRUE; `settings.gradle.kts` enthält `include(":wear")` UND `include(":wearcontract")`; **Soll-Versionen exakt:** app vc=61/0.18.3 (github, suffix -github), play vc=124/0.18.3-play (targetSdk 36), wear vc=1/0.1.0 → `[3-check]`/`[4-version]`-Zeilen.
6. **FIX-Quellenstand belegen (Select-String im extrahierten Tree, Trefferzahl je Zeile ins Log):** `wear\…\TcpClientTransport.kt`: `sendFrame verworfen (offline, out=null)` ≥1, `sendFrame-Verlust:` ≥1, `coerceAtMost(BACKOFF_CAP_MS)` ≥1; `app\…\WearSyncEngine.kt`: `w2p_text erhalten: client=` ≥1, `w2p_text → sendChat` ≥1; **W24b:** `app\…\ui\rules\WindowFoldRules.kt`: `fun onboardingContentCapDp` ≥1; `app\…\ui\onboarding\OnboardingScreens.kt`: `W15c-Folgefehler` ≥1, `widthIn(max = contentCapDp.dp)` ≥1, `contentAlignment = Alignment.TopCenter` ≥1. **Treffer=0 → Tar falsch/alt → ABBRUCH Phase 7**, nie auf Verdacht bauen.
7. **Quellen-Inventar-Diff:** `find app/src wear/src wearcontract/src -name '*.kt' | sort` kibot-Repo vs. PC-Baum → Lückenliste leer (lane_j hat keine NEUEN Dateien, nur Edits — trotzdem je Welle laut Standard).
8. **Keystore-Props-Test-Path + Reinkopieren (Welle-9-ERWEITERUNG, Release-Signier-Falle):** `Test-Path C:\Dev\fb-setup\flipsibridge.signing.properties` (und *.jks im selben Dir) → falls ja, kopiere **JEDES** `.jks` **UND** die signing.properties in **BEIDE** Modul-Ziele:
   `C:\Dev\fb-src\hermes-android-bridge\app\root\keystores\` **UND** `C:\Dev\fb-src\hermes-android-bridge\wear\root\keystores\`
   — Grund: build.gradle.kts liest `file("/root/keystores/flipsibridge.signing.properties")` **modul-relativ** (app-Modul → `app\root\keystores`, wear-Modul → `wear\root\keystores`); lane_b-Prep füllte nur `app\…` — eine wear-Release-APK wäre **unsigniert** gebaut worden. Zusätzlich (Windows-Drive-Falle, Skill-Standard) `C:\root\keystores\` mit denselben Dateien befüllen, falls das Verzeichnis-Rescue existiert. Loggen: `[5-keystore] APP-KS-COUNT=n WEAR-KS-COUNT=n CROOT-KS-COUNT=n`. Props **NIEMALS** in Log/Output drucken.

## 5. PHASE BAU — Bau-Zug mit EXIT-Gates (Zeitbox ~45 min, Budget 3 Compile-Runden)

Jede Phase als `.ps1` (per scp nach `C:\Users\Fabia\`, Lauf via `powershell -NoProfile -ExecutionPolicy Bypass -File`; ssh-Regeln: EIN ssh-Aufruf = EIN `-File`; Gates per `Select-String -Path <log> -Pattern 'EXIT='` — `type/more` fressen das UTF-16-Encoding als Leere; je Schritt ein `Add-Content … EXIT=$LASTEXITCODE`). 2–4-min-Bauten im FOREGROUND-ssh (timeout ≤600 s), je längerer Schritt in langlebiger Hintergrund-ssh mit Log-LastWriteTime-Verifikation (Zombie-Falle).

**Debug-/Drill-Gates (je Gate eigenes Log in `C:\Dev\qa_w30\out\w9\`):**
- `[1-contract-tests]` :wearcontract:test → EXIT=0, Soll `[count-contract] tests=42 failures=0`
- `[2-wear-build]` :wear:assembleDebug → EXIT=0
- `[3-wear-tests]` :wear:testDebugUnitTest → EXIT=0, **Soll tests=49 failures=0** (43 Baseline + 6 Neu-Tests aus 69597a5/f536232; XML-Sieb-Names MUSS enthalten: `verbindungsabbruch folgt retry runde mit neustem connect`, `backoff folge 300 600 1200 2400 mit cap 5 sekunden`, `connect fehlschlag fuhrt retry runde mit backoff und keinem false callback`, `sendtext baut genau einen w2p-textsend frame`, `sendtext blank wirft null frames`, `sendtext bei sendeverlust wirft nicht mehr frames` — JUnit-Zählform entscheidet, aber ohne die 6 Namen im XML = Neu-Tests fehlen im Bau → Tar-Stand-Verdacht, melden). Ist die Zahl exakt 43 → **RED-Flag „Tar zu alt“**.
- `[4-app-build]` :app:assembleGithubDebug → EXIT=0
- `[5-app-tests]` :app:testGithubDebugUnitTest → EXIT=0, **Soll 912 / 0-Fail** (Alt-Baseline 886 + 25 W30 + 1 W24b `onboardingCapMirrorsSettingsCronWithinBriefBand`; Epoch-Restpunkt seit 27dcccb/cfe370a GESCHLOSSEN — lane_h-Beweis 911/911; ein Epoch-Regression = Test-Rückstand, sofort melden). Ist die Zahl exakt 911 → w24b-Test fehlt im Bau → Tar-Stand-Verdacht.
- **Compile-Fix-Runden (Budget 3, lane_b-Muster):** e:-Fehler je Runde isolieren (`:app:compileGithubDebugUnitTestKotlin`-Einzelrunde); **Log-Decoding-CJK/UTF-16-Falle:** PS-seitige Gradle-Logs tragen e:-Meldungen auf der FOLGELINE und UTF-16-Get-Content liefert still Leere → Log per scp retour, in Python `bytes.decode('utf-16')` zeilenweise joinen, dann echte Meldungen lesen. Fixes NIE aus Teilansicht; je Fix-Datei 1 lokaler Commit am kibot `w30-w9: compile-fix …` (nach Zurück-scp der Einzeldateien), KEIN Push.

**Release-/AAB-Gate EXPLIZIT NEU (Delegations-Order; kein Up-to-date-Verlass, kein Cache):**
- `[6a-wear-release]` :wear:assembleRelease → EXIT=0
- `[6b-app-release]` :app:assembleGithubRelease → EXIT=0
- `[6c-app-aab]` :app:bundleGithubRelease **UND** :app:bundlePlayRelease → EXIT=0 (AAB EXPLIZIT je Flavor; Play-Flavor compile't mit targetSdk 36 — eigener Schritt, kein Sammel-Task)
- **Signatur-Nachweis je Release-APK** (`BAU-SIGNIERUNG ≠ GARANTIERT`): `apksigner verify --print-certs` je APK → `Missing META-INF/MANIFEST.MF` = unsigniert = RED. AAB: `jarsigner -verify`/`keytool -printcert -jarfile` je AAB. Artefakt-Liste (Name/size/mtime) ins Log: wear `flipsibridge-wear-0.1.0.apk` (Debug `…\apk\debug\`, Release `…\apk\release\`), app `flipsibridge-0.18.3-github.apk`, AAB in `…\outputs\bundle\<flavor>Release\`. **Kein vc-Bump, kein Upload** (Debug-Emulator-Install; Release-Artefakte = Bau-Beweis für Welle 11).
- Test-Result-Zips wie lane_b (`w9-tests-*.zip` für wearcontract/wear/app) nach `C:\Dev\qa_w30\out\w9\`.

## 6. PHASE DRILL-INFRA — Emulator-Paar + Drill-Relay (Zeitbox ~20 min)

**4.1 Reste-/Kill-Zug (falls nötig):** qemu/emulator via `emu kill emulator-5554` bzw. taskkill /F je PID; Locks: AVD-Lock = VERZEICHNIS → `rd /s /q …\hardware-qemu.ini.lock` + `…\multiinstance.lock`; **Aber** `multiinstance.lock` kann als DATEI existieren → dann wirkt `rd /s /q` NICHT („Der Verzeichnisname ist ungueltig“ — lane_i-Beweis) → `del /f`. Beweis je AVD: `dir *.lock` leer. Prod-/Sir-Prozesse nie anfassen.

**4.2 Relay + Fake-Agent (WMI-Breakaway):** `ssh stand-pc powershell … -File C:\Dev\qa_w30\w30_spawn.ps1` — intern: Port-8791-Precheck (bricht bei belegt ab), `python C:\Dev\qa_w30\w30_relay.py` + danach `w30_agent.py`, `RELAY_READY`/`AGENT_READY`-Existenz + Log-Tails in `C:\Dev\qa_w30\out\spawn_log.txt`. **Skripte fehlen am PC?** Beweiskopien zurückspielen: `scp /root/w30-evidence/m1-infra/scripts/{w30_relay.py,w30_agent.py,w30_spawn.ps1,w30_probe.py,w30_ensure_running.ps1} stand-pc:C:/Dev/qa_w30/`. **Liveness:** `python w30_probe.py` (oder Journal-Zeile `RELAY_ALIVE port=8791`). ADB-Keeper als WMI-Job (`cmd adb start-server && ping -n 28800 127.0.0.1 >nul`) — der adb-Daemon gehört der Session, die ihn startet.

**4.3 Emulator-Paar nach Welle-7-Muster (lane_i-Beweis):**
- **Uhr:** AVD `wear_test` @5554, WMI-Breakaway (`Invoke-CimMethod Win32_Process Create`, CommandLine `cmd /c powershell -NoProfile -ExecutionPolicy Bypass -File <ps1> > <log> 2>&1`): `-no-window -no-boot-anim -gpu swiftshader_indirect -no-snapshot`; BOOT-Beweis `getprop ro.build.characteristics` = `emulator,nosdcard,watch`.
- **Phone:** AVD `test_device` @5556 **ZWINGEND mit `-writable-system`** (ohne: `/etc/hosts` read-only — lane_i-Beweis `can't create /etc/hosts: Read-only file system`); Boot-Dauer ggf. ~420 s.
- **Phone-Root:** `adb -s emulator-5556 root` („restarting adbd as root“) + `adb remount` („Remount succeeded“) — Beweis ins Log.
- **hosts:** hosts_set via push (Muster lane_i): Backup `/data/local/tmp/hosts.w9.bak`, dann `10.0.2.2 dashboard.lan`; **Erreichbarkeits-Probe** `flip-hosts-probe` → erwartete Antwort `HTTP/1.0 400 Invalid method` von aiohttp (RC=0 = Relay via dashboard.lan ERREICHBAR).
- **Gates:** `settings get global wear_drill_tcp` je 5554/5556 → soll `1` (persistiert Kaltboot — lane_i-Beweis); falls ≠1 → `settings put global wear_drill_tcp 1` + get-Beweis (w3i_postboot-Muster).
- **Forward:** `adb -s emulator-5556 forward tcp:8792 tcp:8792` NEU anlegen + `forward --list`-Beweis (Forward stirbt mit Device-Neuboot).
- **logd-Lebens-Check:** `logcat -d` je Gerät >0 B (drill2-Mangel darf nicht wiederkommen). **Zeitdrift:** Emulator-Zeit läuft UTC, Host CET = +1 h — Filter-Stempel verrechnen.
- **IME/Gboard:** Gboard der Uhr bleibt disabled (Erbe drill2) — `input text` läuft über die DirectInput-Route; IME-Restauration NICHT fahren (Lane-I-Beschluss).

## 7. PHASE SMOKE — Basis-Smoke beider Apps (Zeitbox ~10 min)

1. Install: `adb -s emulator-5554 install -r --no-streaming wear\build\outputs\apk\debug\flipsibridge-wear-0.1.0.apk` + `adb -s emulator-5556 install -r --no-streaming app\build\outputs\apk\github\debug\flipsibridge-0.18.3-github.apk` → je `Success`. **Grant:** `pm grant at.flipsi.bridge.wear android.permission.RECORD_AUDIO` (nach install/clear nie vergessen).
2. Launch (Vollklasse, `logcat -c` VOR jedem Start): `am start -W at.flipsi.bridge.wear/com.hermesandroid.bridge.wear.MainActivity` + `am start -W at.flipsi.bridge/com.hermesandroid.bridge.MainActivity` → Status ok, LaunchState + TotalTime loggen.
3. **Sieb:** 0 FATAL / 0 ANR / 0 AndroidRuntime-App-Crash je Gerät (logcat-Dateien chmod 600). Screens + A11y-Dumps → `C:\Dev\qa_w30\out\w9\screens\`. Uhr-Status: „Drill connection (TCP)“-Zeile sichtbar (A11y-Dump).

## 7b. PHASE W24B — Wizard-Drill: Sprach-Kachel-Zentrierung + Tablet-Cap (Zeitbox ~20 min)

Fix-Commit `55b7ed6` (w30-w24b). Zwei Befunde aus dem Tablet-Foto 30.11.: (1) Sprach-Kachel-Text klebte OBEN in der 72-dp-Kachel (fillMaxSize = No-Op unter unbeschränkter Höhe der scrollbaren Spalte — min-Höhe jetzt INNERHALB der Box; Vorher-Ausprägung auf JEDEM Gerät, nicht nur Tablet), (2) Wizard ohne Breiten-Cap am Tablet (fillMaxWidth-Knöpfe auf volle Tablet-Breite — jetzt `WindowFoldRules.onboardingContentCapDp` = EINE Breiten-Fibel 640 dp je EXPANDED, Box TopCenter-Wrap wie Settings/Cron).

1. **Phone-Beweis (5556, Neu-Install frisch → Wizard startet bei SPRACHE):** Screencap der Sprach-Seite → PIL-Messung je Kachel: Kachel-BBox über Panel-Farbe (`#1A1D23`, selektiert `#3A2A1F`) + Text-Glyphen-BBox (helle Pixel), **Text-Mitte vs Kachel-Mitte, |Delta| ≤ 4 px = PASS** (Vorher-Symptom: Text oben, ~⅔ Höhe Leerraum). Zeilen je Messung ins w24b-Report. Screen-Identität je A11y-Dump prüfen (App-Paket-Nodes — Back-Ketten-Falle), `Systemsprache verwenden`-Node vorhanden.
2. **Tablet-Beweis (EXPANDED ≥ 840 dp Breite):** AVD `w9_tab` anlegen (`avdmanager create avd -n w9_tab -k system-images;android-35;google_apis;x86_64 -d pixel_c`, W24-Muster; Locks = Verzeichnis-Falle §EMULATOR-VERBAND) ODER bestehende Tablet-AVD; quer booten, github-debug-APK installieren, Sprach-Seite screencappen: (a) **Content-Breite ≤ 640 dp** (Kachel-Zeilen-Kante messen, px ÷ Dichte-Faktor), (b) **Content mittig** (Rand links ≈ Rand rechts, ±8 px), (c) Kachel-Zentrierung wie Phone. Am Phone (compact/medium) gegenprüfen: KEIN Cap, Bestand-Breite (fail-soft null).
3. **Fail →** w24b-Report je Befund mit Shot + Messzeilen; KEIN Layout-Selbst-Fix jenseits des Commits — Befund an die Welle zurückmelden.

## 8. PHASE (a) — Re-Drill sendText-Frame-Verlust (Zeitbox ~15 min, 2 vollbelegte Sends je Brief-Regel)

**Setup:** Uhr connected (EST-Beweis procnet). Pro Send: Composer-Tap aus FRISCHEM Dump → `input text w9-a1` (ASCII-only) → Leeren-Trim via `input keyevent 67` je Aufruf EINZELN (bundelte Keycodes löschen unvollständig) → Send-Tap (contentDescription `Senden`, bounds aus frischem Dump) → FELD-AFTER-Beweis `''` (= Send verarbeitet) je Dump. 2 Sends: `w9-a1`, `w9-a2`.

**Erwartete Log-Zeilen je Station (f536232 macht den Verlustort SICHTBAR — Log-Siebung je Send):**
| Station | Gerät/Quelle | Erwartete Zeile bei Verlust / bei OK |
|---|---|---|
| Uhr-TX | 5554 logcat, TAG `WearTcpDrill` | Verlust: `sendFrame verworfen (offline, out=null): …` ODER `sendFrame-Verlust: <ExcTyp>: <msg>` — OK: KEINE dieser Zeilen |
| Phone-W2P-Empfang | 5556 logcat, TAG `WearSyncEngine` | OK: `w2p_text erhalten: client=… text_len=…` — fehlt = Frame kam nie an |
| Phone-Weiterleitung | 5556 logcat | OK: `w2p_text → sendChat (Agent …, text_len=…)` — fehlt bei Empfang = Guard/Router-Verdacht |
| Relay | `C:\Dev\qa_w30\out\w9\relay_journal_w9.txt` | OK: `POST /chat …` — fehlt bei sendChat = Handy→Relay-Kante |
| Agent | agent_journal | OK: `IN … type=chat.text.enc`-Zugang + `AUTOREPLY` |
| Echo zurück | Uhr-Dump | OK: Spiegel-/Echo-Bubble der Antwort sichtbar (P2W-Delta-Kette lebt — lane_i-Beweis) |

**Trenn-Logik (mit Fix trennbar, TX-Queue-Kurzschrift aus lane_j ist hier ÜBERFLÜSSIG):**
1. **Uhr-Log nein (out=null)** + Handy-Empfang fehlt → Uhr-seitiges EST/out-Fenster; 69597a5-Reconnect-Loop deckt diese Klasse über Runden ab → Befund dokumentieren, Transport NICHT selbst anfassen.
2. **Uhr-Log ja (Write-Fehl/Verlust)** + Handy-Empfang fehlt → Verlust in der Kette Uhr-Transport → adb-Forward → Phone-Drill-Server (Ketten-Kandidat) → exakte Zeile + Typ ins Report, KEIN Selbst-Fix.
3. **Handy-Empfang ja, aber kein `→ sendChat`/kein POST /chat** → Handy-Engine-Guards/Agent-Routing (WearSyncEngine/WearFrameRouter) → Zeile + client_msgId-Verlauf ins Report, KEIN Selbst-Fix.

**GRÜN-Erwartung:** kein Verlust-Log an STATION 1 + Empfangs-Zeile + sendChat + POST /chat + AUTOREPLY + Echo-Bubble → Bug-1-Klasse GESCHLOSSEN (Fix-Wieder-Beweis).

## 9. PHASE (c) — Re-Drill Phone-Chatliste nach Kaltboot LEER (Zeitbox ~25 min)

**Vorbedingung (immer):** run-as-Forensik am Phone: `files/chat_history/*.jsonl` + `chat_status.sidecar` + `chat_media`-Listing → Store-VOLL-Beweis (lane_i-Muster; Erwartung: jsonl+sidecar+media zeichnen alle Zeilen). UI: Chat-Tab-Tap (frischer Dump) → Screen „Agenten durchsuchen“ mit Chips `Alle/Online`; Zustand der Agentenliste dokumentieren (leer/voll) + A11y-Dumps `pd9_*.xml`.

**Die 4 Hypothesen (Lane-J-Report) — je EINE Diskriminator-Probe, in dieser Reihenfolge; jede Probe zeugt in eigene Dateien (`lg9_5556_c…`/`pd9_c…`) und schließt genau definierte Fälle aus:**

| # | Hypothese | EINE Diskriminator-Probe | Beweis schließt aus / bestätigt |
|---|---|---|---|
| H1 | `RelayClient.agents` RAM leer nach Boot (autoConnect/Spiegel-Kette tot) | Handy-Logcat-Sieb: `Spiegel-Agent fixiert: …` + `Snapshot gesendet: … Bubbles` je Boot-Zeitpunkt | Zeilen vorhanden → H1 **ausgeschlossen** (RAM nicht leer — lane_j-Gegenbeweis-Muster); fehlen → H1 **bestätigt** (Kette autoConnect→agents) |
| H2 | relay.state-Frames kommen nicht an / werden verschluckt | Handy-Logcat-Sieb relay.state-Ankomm-Zeilen im Fenster WS-101 → Chat-Tap | Fehlen → Transport/Engine-Pfad schuld (H2 **bestätigt**); kommen und Liste bleibt leer → H2 **ausgeschlossen** (Renderer/Gatter-Schuld) |
| H3 | `-writable-system`-Boot-Lage (W29-Kaltboots grün OHNE flag, W30 nur MIT) | A/B: 1. Runde MIT -writable-system (Standard, wie oben) — Liste leer → 2. Phone-Kaltboot OHNE -writable-system (hosts entbehren; Sieb auf RAM-Zeitpunkte beschränken, Relay-WS ist dort getrennt) | Leer NUR mit Flag → Boot-Lage-Verband (**nicht** Engine-Hook); leer in BEIDEN → H3 **ausgeschlossen** |
| H4 | ChatScreen-Restore-Gatter (historyRestored/SealBreach, V-Karte §1.6, Z.:306/:364–371/:571/:646) | Nur falls H1–H3 durchlaufen und leer bleibt: pd1-vs-pd2-A11y-Diff + run-as-Kreuzbeweis (Store voll, RAM-Kette belegt) | Verbleibt als EINZIGER Rest → **UI-Lane-Zone (FARBVERBOT): KEIN Blind-Fix** — Befund + Zeilen-Verweis an Koordinator für Welle 10 (Handoff) |

**Abbruch-Kriterium:** eine bestätigte H1/H2/H3 mit eindeutiger Zeile reicht als Tages-Ergebnis für (c) — Tiefe nach Beweis, nicht nach Zeit.

## 10. PHASE (e) — Re-Drill Uhr-Auto-Reconnect OHNE App-Relaunch (Zeitbox ~25 min)

**Basis:** frischer Emulator-Zyklus aus Abschnitt 6 (Welle-7-Muster: `-writable-system` + remount + hosts, logd-Check, Gboard-disabled bekannt) ist bereits gefahren — hier NICHT neu booten.

1. **Baseline:** Uhr-App-Relaunch (am start -W) → procnet-Beweis 5554 `…:2258 … 01 … uid=10083` + UI „Drill connection (TCP)“; Phone-EST-Kette 5556 (`LISTEN ::1:2258` + EST uid=10219); relay_journal „Phone connected“.
2. **Bruch:** Handy-App `force-stop at.flipsi.bridge` (PID-weg-Beweis) → Uhr-seitig: Poll je 5 s über 30 s → EST soll fallen (`est=0`, offline-Zeile e1-Muster „Phone not connected — agent unreachable.“).
3. **Rückkehr OHNE Uhr-Relaunch (Kern-Beweis 69597a5):** Phone-Relaunch (`am start -W at.flipsi.bridge/com.hermesandroid.bridge.MainActivity`) → Journal `GET /ws HTTP/1.1 101` + `Phone connected from 127.0.0.1` + `Phone: 1 gespoolte Chat-Nachricht(en) ausgeliefert` + `POST /crypto_hello 200` + Agent E2E-Session etabliert (Phone-Seite bleibt Soll GRÜN, lane_i-Beweis <20 s).
4. **Uhr-Seitig:** Poll je 2 s über 90 s (procnet-Sieb `:2258 … :01` uid 10083) — **KEIN `am start` der Uhr-App im Fenster** (Skript-Beweis: nur Poll-Kommandos zwischen den Stempeln). **SOLL mit 69597a5:** EST-Rückkehr ≤ ~10–15 s nach Phone-Accept (Runden-Loop: Fehl-Runden backoff 300/600/1200/2400 ms → Cap 5000 ms, unbegrenzte Runden-Rate). Beweise: procnet-vor/-ab-Dateien, `e9_poll.log`, Skriptkopie ohne Uhr-Relaunch-Kommando.
5. **Neben-Zeuge (Bug 4, freiwillig):** liegende Aufnahme-Preview-Row (`…/0:27/ok`) — nach Rückkehr der EST den Row-Tap erneut: sendFile geht jetzt REAL raus oder loggt den Fall (Bug-1/2-Teilwirkung); Räumung bleibt offener UI-Punkt.
6. **Falls EST nach 90 s nicht zurück:** Uhr-Logcat-Sieb (Transport-Zeilen) sammeln und als offenen Punkt melden — **KEIN Blind-Fix am Transport**, kein zweiter Relaunch-Trick als „Beweis“.

## 11. PHASE SUITE — Suite-Beweise final dokumentieren

Zahlen aus den Gate-Logs (Abschnitt 5) gegen die Reports verifizieren und ins W9-Report schreiben:
- **wearcontract 42/42** (lane_b Gate 1 Beweis) — kein Neu-Test seitdem.
- **wear 43/43 Baseline + 6 Neu → 49/49-Soll am HEAD f536232** (@Test-Grep-Beweis am kibot: 10+6+19+10+4; Baseline 43 an 577d404/3122fb8 gegen lane_b-Report bewiesen). XML muss die 6 Neu-Namen aus Abschnitt 5 enthalten.
- **App 911/911** (lane_b: 886 Alt + 25 W30 = 911; Epoch-Fail = Test-Bug, seit 27dcccb/cfe370a geschlossen und lane_h mit 911/911 re-bewiesen).
Beweis-Dateien: `w9-tests-*.zip` + `[count-*]`-Zeilen aus den Gate-Logs → nach Evidence.

## 12. PHASE EV — Evidence-Ablage (VOR jedem Shutdown-Schritt)

1. PC-Seite: `C:\Dev\qa_w30\out\w9\{pc-logs, screens, scripts}` — je Gate/Beweis ein Log; logcat-/dumpsys-/procnet-Dateien `chmod 600`-äquivalent (kein world-readable-Secret-Rauschen); Skripte je nach `scripts\`.
2. Report: `C:\Dev\qa_w30\out\w9\report_m1_lane_w9.json` nach lane_b-Muster: `status` (GRÜN/GELB/ROT + Begründung), `rolle` (W30 Welle 9), `zeit`, `bau_gates` (6 EXIT-Zeilen + counts), `smoke`, `a_text`/`c_liste`/`e_reconnect` (je status + Zeugen), `suite` (Zahlen), `zeugnisse`, `screenshots`, `offene_punkte`, `nicht_angefasst`.
3. **scp-Backup VORHER nach kibot:** `scp -r stand-pc:C:/Dev/qa_w30/out/w9 /root/w30-evidence/welle9/` + Beweis am kibot: `ls -laR /root/w30-evidence/welle9/` (Datei-Zähler + Bytes, VOR Shutdown festpinnen — nach dem Aus ist kein Nachzügel möglich).
4. Keystore-/Props-INHALTE niemals in Evidence; nur Pfad-Zeugen.

## 13. PHASE AUS — PC runterfahren (Sirs Order — NICHT optional)

1. **Eigene Prozesse per exakter PID killen** (Get-Process-StartTime-Beweis je PID): Emus (`emu kill emulator-5554/5556`, qemu/taskkill je PID), Drill-Relay + Fake-Agent (die spawn-PIDs), ADB-Keeper. **NIEMALS**: ComfyUI, Prod-Relay, Sirs Desktop-Apps.
2. **scp-Backup-Kontrolle**: Abschnitt 12 Beweis muss im Log stehen BEVOR der erste Kill/Shutdown läuft (Sirs Desktop-Apps unangetastet heißt: kein /f-Zwang-Shutdown).
3. `shutdown /s /t 60` **OHNE `/f`** (harte Fälle durch /f = Apps/UnGespeichertes sterben — verboten).
4. **Zweistufiger Aus-Beweis** (beide Stufen, ins Report): (a) TCP 22 **UND** 3389 ZU (bash `/dev/tcp`-Probe; ICMP/Ping = kein Beweis); (b) HA `sensor.stand_pc_power` < 5 W (Referenz letzter Aus-Stand: 4,24 W). Danach Statuszeile an Sir: Welle-9-Ergebnis + Aus-Beweise.

## Anhänge

**A. Soll-Logzeilen (Kopiervorlage für Sieb):**
`sendFrame verworfen (offline, out=null): ` · `sendFrame-Verlust: ` · `w2p_text erhalten: client=… text_len=…` · `w2p_text → sendChat (Agent …)` · `w2p_voice_send erhalten` · `w2p_playback_req erhalten` · `w2p_read_up erhalten` · `POST /chat HTTP/1.1` · `Spiegel-Agent fixiert` · `Snapshot gesendet` · `Drill-Start → 10.0.2.2` · `Phone connected from` · `gespoolte Chat-Nachricht(en) ausgeliefert` · `RELAY_ALIVE port=8791`.

**B. Soll-Artefakte:** Debug: `wear\build\outputs\apk\debug\flipsibridge-wear-0.1.0.apk`, `app\build\outputs\apk\github\debug\flipsibridge-0.18.3-github.apk` · Release: `wear\…\apk\release\`, `app\…\apk\github\release\` · AAB: `app\build\outputs\bundle\githubRelease\*.aab` + `bundle\playRelease\*.aab` · vc: wear 1/0.1.0, app-github 61/0.18.3-github, app-play 124/0.18.3-play.

**C. Beweis-/Skript-Pfad-Liste:** kibot WoL `/root/.hermes/scripts/wake-standpc.sh` · Prep-Muster `/root/w30-evidence/m1-build/w30-m1b-prep.ps1` + `w30-m1b-build.ps1` · Relay-Skripte `/root/w30-evidence/m1-infra/scripts/` (PC: `C:\Dev\qa_w30\`) · Welle-7-Drill-Skripte `/root/w30-evidence/m1-drill3/scripts/w3i_*.ps1` (PC: `C:\Dev\qa_w30\`) · Evidence-Ziel `/root/w30-evidence/welle9/`.

**D. DELTA-SKIPS heut:** (b) Mikro-Kette + (d) Zero-Setup/Offline = PASS-Verweis auf `/root/w30-evidence/m1-drill3/report_m1_lane_i.json` bzw. `m1-drill2/report_m1_lane_h.json` — nur re-drillen, wenn ein Sieb heute still kippt.

**E. Zeit-/Iterations-Guards:** Gesamtbudget ~3 h (WoL 5, Infra 10, Tar 5, Prep 10, Bau 45, Smoke 10, a 15, c 25, e 25, EV 15, Aus 10). Bei Iterationsabbruch: Umgebungszustand (PIDs, `out\w9`-Stand, Gate-Stand) in die Handoff-Notiz — der abgebrochene Sub räumt nie selbst auf (Subagenten-Ringelregel).
