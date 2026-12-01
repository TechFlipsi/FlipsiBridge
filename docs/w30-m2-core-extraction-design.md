# w30-m2: :core-Extraktions-Design (Relay+Crypto+Spool UI-frei)

Lane K, M2-Design (docs/ROADMAP-WEAROS-v3.md §6 M2). Zweck: die Uhr braucht im
Modus 2 (eigenständig) die Verbindungsschicht OHNE Handy-App — gemeinsames
Gradle-Modul `:core` für `:app` + `:wear`. Dieses Dokument ist Analyse + Design;
die Umsetzung folgt als eigene Bau-Welle am Stand-PC.

Analysiert gegen den ECHTEN Baum `hermes-android-bridge/` (Stand f536232, main).

## 1. Ist-Analyse (verifiziert am Baum, nicht aus Erinnerung)

### 1.1 crypto/ (4 Dateien)
| Klasse | Android-Abhängigkeit | Entschluss |
|---|---|---|
| `CryptoEngine` | keine (java.security/javax.crypto) | nach :core |
| `DoubleRatchet` | keine | nach :core |
| `PhoneCryptoPeer` | keine (nur gson) | nach :core |
| `IdentityStore` | Interfaces `IdentitySealer`/`IdentityKeyValueStore` + `IdentityStoreException` JVM-rein; ABER Datei enthält auch `PrefsIdentityStore` (Context) + `AndroidKeystoreIdentitySealer` (AndroidKeyStore) | Datei TEILEN: Logik nach :core, Android-Glue bleibt :app |

### 1.2 client/ (26 Dateien — Zählung auf Datei-Ebene [K9])
- 19 Dateien JVM-rein (*Rules*, `E2eSessionTruth`, `PairingFrameRules`,
  `PairingHandshakePolicy`, `ReconnectPolicy`, `RetryCountdown`,
  `RevivalPolicy`, `SessionResetBehavior`, …) → nach :core.
  [K2: 19, nicht 22 — 7 der 26 Dateien tragen App-/Android-Imports;
  Symbol-Ebene weicht ab, z. B. `SessionResetBehavior.kt` ist eine Datei ohne
  gleichnamiges Symbol]
- 4 Ausnahmen (wandern NUR nach Vorab-Schere; Bilanz 19 rein + 4 Ausnahmen +
  3 Stayer = 26 [K2]):
  `CronPauseResumeRules`/`CronRemoveRules`/`CronStatusRules`
  nutzen `DashboardRules.CronJobItem/CronJobState/CRON_ROW_CAP` — reine
  Typen/Konstante, aber sie leben in `ui/dashboard/`, und `DashboardRules`
  importiert `com.hermesandroid.bridge.R` (Android-Ressourcen!) + Compose-
  `Immutable` (in `DeviceRules`). **R-Falle:** der Umzug braucht vorab eine
  Typ-Schere (siehe §6 Schritt S3). [K1: 4. Ausnahme] `AgentDoneNotifyRules`
  trägt `import com.hermesandroid.bridge.R` (Z.4) + `R.string`-Nutzung
  (Label-Zweig der Cron-Sub-Status-Zeilen) — wandert erst mit einer
  Label-Schere analog S3 (Label-Logik bleibt :app); Blind-Umzug bricht den
  :core-JVM-Compile (kein Android-R im Pure-JVM-Modul).
- 3 Stayer: `HealthDataBridge`: Context+androidx.health → bleibt :app
  (Health-Feature ist Handy-spezifisch); `PinSource`: android.util.Log +
  BuildConfig + okhttp → bleibt :app; `RelayClient` (6083 Zeilen):
  okhttp-WebSocket-Eingang nach außen, aber Android-lastig:
  Context/SharedPreferences (2 Zeilen init), Notifications (starke
  Android-Oberflächen-Kopplung [K7]), AlarmManager + `ReconnectAlarmReceiver`
  (BroadcastReceiver), `MtlsSupport.decorate` (KeyChain), TTS
  (`ChatSpeechSpeaker`), Rückwärts-Importe aus `ui/` (DeviceRules,
  DashboardRules, CronScreenRules), BuildConfig. **Der Monolith teilt sich erst
  mit Ports** (§3.3, Schritt S6).

### 1.3 security/ (4 Dateien)
| Klasse | Entschluss |
|---|---|
| `MtlsSupport` | bleibt :app (`android.security.KeyChain`, X509-Systemdialog); der Der-Kern ist JVM-fähig — Aufspaltung auf M2-Nachwelle verschoben |
| `AppLockGate`/`AppLockManager`/`CapabilityGate` | bleiben :app (Activity/Compose, KeyguardManager, BuildConfig-Flavors) — reines Handy-UI-Security |

### 1.4 service/ + server/ + Spool-Befund
- Spool/Queue lebt NICHT in service/ oder server/, sondern:
  `RelayClient` (WS-`inboundQueue`-Channel mit Ordnungsgarantie, HTTP-Chunk-POSTs
  sequenziell als Relay-Spool-Vertrag, Spool-Re-Flush-Duplikat-Behandlung je
  serverMsgId) und `chat/ChatHistoryStore` (Persistenz-Spool; Context+filesDir,
  AndroidKeyStore-HMAC, `HistorySeal`-Interface ist JVM-rein).
- `server/` (`BridgeServer`, `AuthRateLimiter` JVM-rein; `BridgeRouter` — [K9]
  importiert App-Klassen (`BridgeApplication`, `auth.PairingManager`,
  `audio.MicrophoneRecordingFiles`), „JVM-rein" der Trio-Liste so nicht
  haltbar, bleibt ohnehin :app; `CommandDispatcher` Context/Intent/
  PackageManager; `ServerProfiles` BuildConfig) = lokale Handy-Server —
  **nichts davon braucht die Uhr im Modus 2**: bleibt :app (später separat
  extrahierbar, ohne M2-Zwang).
- `auth/PairingManager`: Notifications+Context → bleibt :app; die Frame-/Hand-
  shake-Regeln (`client/PairingFrameRules`, `PairingHandshakePolicy`) wandern.
- `chat/ChatHistoryStore`: bleibt :app in M2 (Context+KeyStore im Kern der
  Datei); die :core-Ports-Schnitt (Storage-Port) ist vorgesehen, aber NICHT
  M2-Schritt — die Uhr hat mit `:wearcontract`-`WearChatStoreRules` bereits
  einen eigenen Spool-Vertrag.
- `event/EventStore` (AccessibilityEvent) → bleibt :app.

### 1.5 Test-Lage (gemessen mit `grep -rE '@Test' <modul>/src/test --include='*.kt' | wc -l`)
- :app = **911 @Test** am HEAD 74b6ddc [K6] in 102 Dateien; Umzugs-Kandidaten
  sind NUR crypto (43 @Test in 6 Dateien) + client (291/28) [K8] — security
  (27/3) und server (30/3) bleiben :app gemäß §1.3/§1.4, keine Kandidaten.
  14 Zusatz-Treffer sind Robolectric-`@RunWith`-Zeilen, keine Tests.
- :wearcontract = **43 @Test**, :wear = **49 @Test** [K4] (92 zusammen).
- **Baseline-Drift aufgelöst [K6]:** 910 war korrekt zum Doc-Stand
  (f536232/9bee684); 55b7ed6 (W24b-Fix, NACH dem Doc) zog +1 @Test
  (WindowFoldRulesTest) → 911 am HEAD. Die Vor-/Nach-Metrik (§7) piniert die
  METHODE, nicht die Zahl — der erste Extraktions-Commit misst FRISCH am
  Bau-Commit (Literale hier gelten nur zum Doc-Stand).
- client/crypto-Tests sind bis auf `CronStatusRulesTest` (JVM-pur-Kommentar im
  Kopf, braucht nur den DashboardRules-Cap-Import) ohne Robolectric —
  crypto+client sind die Umzugs-Kandidaten [K8].

## 2. Modulgrenze `:core`

Grundsatz: :core = **kotlin.jvm-Modul, ports-and-adapters**. Alles, was
Context/KeyStore/BuildConfig/R/Compose/Notifier braucht, bleibt im
verbrauchenden App-Modul als Adapter.

**Wandert (Paketpfade unverändert):**
- `crypto/`: CryptoEngine, DoubleRatchet, PhoneCryptoPeer, IdentityStore
  (Interfaces+Logik+Exception) — Verschlüsselung ist plattformfrei, Fakes
  laufen bereits JVM-seitig im Test.
- `client/`: 19 JVM-reine Dateien ( alle *Rules*, E2eSessionTruth, Policy-
  Klassen) + die 4 Ausnahmen nach Vorab-Schere (§5 S3/S4, [K1]/[K2]) —
  Protokoll-/Zustandsregeln, kein Betriebssystem-Detail.
- `client/RelayEngine`-Kern (S6): WS-Anbindung, Hello-Handshake, Frame-Send/
  Receive, inboundQueue, Spool-Re-Flush, Chunk-POST — okhttp ist JVM-Bibliothek.
- `core/` (neu, S3): Payload-Typen `CronJobItem`, `CronJobState`,
  `CRON_ROW_CAP` (+ `DeviceEntry` bei Bedarf) — aus `ui/` herausgelöst, OHNE
  Compose-Annotation und OHNE R.

**Bleibt in :app (1-Zeilen-Begründung):**
- `PrefsIdentityStore` + `AndroidKeystoreIdentitySealer` — AndroidKeyStore/
  SharedPreferences sind Android-Konstrukte; :core bekommt nur Interfaces.
- `RelayClient`-Fassade (Objekt, Objekt-API unverändert) — Notifications,
  AlarmManager, Doze-Wächter, TTS, BuildConfig-Edition-Zweige, Call-Sites
  (BridgeConnectionService, WearSyncEngine, UI) brechen sonst.
- `MtlsSupport`, AppLock*, CapabilityGate — KeyChain/UI/Flavors.
- `server/`, `auth/PairingManager`, `HealthDataBridge`, `PinSource`,
  `chat/ChatHistoryStore`, `event/EventStore`, `service/` — Handy-Feature oder
  Android-Pflicht im Kern.

**Bleibt für :wear:** :wear nimmt :core-Klassen in Welle 2 (Watch-Transport
über eigenen Adapter); `TcpClientTransport`/DataLayer-Dateien in :wear bleiben
unberührt.

## 3. Ports (die Seams von :core)

3.1 `IdentitySealer` + `IdentityKeyValueStore` **existieren bereits** (Identity
Store, verifiziert) — Muster für alle weiteren Ports.
3.2 `MtlsPort`/`HttpClientPort`: RelayClient-Engine sieht nur einen
`OkHttpClient.Builder→Builder`-Umbau; :app injiziert `MtlsSupport.decorate`.
3.3 `NotifierPort` (Chat/Agentenarbeit/Status), `AlarmPort` (Doze-sicherer
Reconnect-Alarm), `PrefsPort` (String-KV statt SharedPreferences), `SpeechPort`
(Call-TTS-Tor): :app implementiert; Engine ruft nur Ports.
3.4 Edition-/Debug-Zweige (BuildConfig): als Konfig-Flags beim Engine-Bau
übergeben; :core kennt KEIN BuildConfig.

## 4. Gradle-Wiring

- Vorlage ist **:wearcontract/build.gradle.kts (bewiesen)**: versionless
  `id("org.jetbrains.kotlin.jvm")` (Der steckt im Root-Classpath-Artefakt der
  Kotlin-Linie 2.0.21 — Probe gegen PC-Gradle-Cache bereits in M1 erbracht),
  `compilerOptions jvmTarget = JVM_17`.
- `settings.gradle.kts`: `include(":core")` (+ Kommentar analog M1), Root-Plugin-
  Block UNBERÜHRT (Muster: die Root-Datei blieb in M1 unantastbar).
- Dependencies :core (minimal-invasiv, Praxis der App-Module) mit SCOPES [K5]:
  `libs.gson` = **main-`implementation`** (Main-Code nutzt gson —
  `crypto/PhoneCryptoPeer.kt` importiert gson Z.3-4; auch `CronAddRules`
  nutzt es im Main-Code), Literale `com.squareup.okhttp3:okhttp:4.12.0`
  und `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3` ebenfalls
  main-`implementation` (WS-/Spool-Kern ist Main-Code; Koroutine-Kern
  fehlt im Katalog — Literale statt Katalog-Erweiterungen, wie das okhttp-
  Literal in :app). `libs.junit` und `kotlinx-coroutines-test` NUR
  testImplementation (Test-Scope, kein Main-Klasspfad).
- `:app` + `:wear`: zusätzlich `implementation(project(":core"))` (neben dem
  bestehenden `:wearcontract`).
- **Flavor-Falle und ihre Auflösung:** :core hat KEINE productFlavors und KEIN
  BuildConfig — das Aggregat-Problem (`github`/`play` existiert nur in der
  App-Edition) entfällt per Konstruktion, denn das kotlin.jvm-Modul produziert
  EINE Artefakt-Linie für alle Varianten von :app/:wear. KEINE
  `debugImplementation`-Sonderwege im :core; Android-spezifische Zweige
  (Billing nur play, Compose-Tooling nur debug) existieren nur in :app/:wear.
- `:wearcontract` unverändert (Vertragsmodul bleibt selbstständig).

## 5. Schrittplän (je Schritt kompilierbar, Commit-Grenze = Schritt)

- **S1 Modulgerüst:** :core leer bauen, include + deps in app/wear.
  Commit: `w30-m2: :core-Modulgerüst (gradle include + wiring)`.
- **S2 crypto-Umzug:** git mv CryptoEngine/DoubleRatchet/PhoneCryptoPeer +
  IdentityStore nach :core; aus IdentityStore die Android-Klassen
  (`PrefsIdentityStore`, `AndroidKeystoreIdentitySealer`) in eine Glue-Datei
  :app `crypto/AndroidIdentityGlue.kt` (Package `com.hermesandroid.bridge.crypto`
  — Split-Package über :core+:app ist in Kotlin/Gradle 2.0.21 ohne JPMS legal,
  wird aber als Risiko geführt, §8). Call-Site-Import prüfen (RelayClient).
  Tests per git mv mitziehen (43 @Test). Commit: crypto-Welle.
- **S3 Payload-Schere:** `CronJobItem`/`CronJobState`/`CRON_ROW_CAP` in
  :core-Datei `core/CronPayloadRules.kt` (ohne R/Compose); `DashboardRules`
  in :app importiert die Typen (Typealias/Import-Flip). CronStatusRulesTest
  bleibt grün (Import-Zeile). Commit: Payload-Schere.
- **S4 client-Rules-Umzug:** git mv der 19 JVM-reinen Dateien [K2] + Tests
  (git mv der Testdateien ist ERLAUBT und zählt als unverändert) nach :core.
  **Test-Umzug an Subjekte gekoppelt [K3]:** eine Testdatei wandert nur mit
  ihrem Umzugs-Subjekt — `FpCheckRulesTest` BLEIBT :app (testet
  `object FpCheckRules` INNERHALB RelayClient.kt, Beweis RelayClient.kt:5964 —
  Subjekt bleibt :app und ist im Design nicht zum Umzug vorgesehen),
  `PinSourceTest` BLEIBT :app (`PinSource` bleibt :app; same-package
  ohne Import). `AgentDoneNotifyRules` wandert erst nach der Label-Schere
  (4. Ausnahme, R-Import [K1]); ihr Test zieht mit dem Subjekt.
  Commit: Regelschicht.
- **S5 WS-Engine-Ports:** Port-Interfaces in :core; Engine-Extraktion aus dem
  RelayClient-Objekt beginnt mit connect/WS-Kern + inboundQueue + Chunk-POST;
  `RelayClient`-Objekt behält Objekt-API und delegiert. Die Android-Zweige
  (notify*, ReconnectAlarmReceiver, TTS, Prefs) verbleiben als Adapter.
  Commit je Teil-Extraktion; jeder Teil mit derselben App-Suite-Bezeichnung
  begründet (Objekt-API stabil).
- **S6 Spool-Port (Wahlfrei):** `HistorySeal`-Interface nach :core; ChatHistory
  Store bleibt Adapter. Entfällt, wenn sich der Chat-Split als unnütz für
  Modus 2 erweist (Uhr nutzt :wearcontract-Spool).
- **S7 Wear-Verbraucher:** :wear hängt an :core (compile-Nachweis am PC-Bau;
  Nutzungscode ist Welle 2 von M2, NICHT Bestand dieses Designs).

Kompilierbarkeit je Schritt: Gradle-Task-Reihenfolge in §9 beweist.

## 6. Test-Strategie + HARD-GATE

**HARD-GATE: Handy-Suite grün UNVERÄNDERT.** Konkret:
1. **Metrik piniert:** `grep -rE '@Test' app/src/test --include='*.kt' | wc -l`
   (= 911 am HEAD 74b6ddc [K6]; 910 war der Doc-Stand — 55b7ed6/W24b zog
   +1 WindowFoldRulesTest. Der erste Extraktions-Commit MISST FRISCH am
   Bau-Commit; die Zahl hier ist Anhaltspunkt zum Doc-Stand); Dasselbe für
   :core/:wear.
2. **'Verhalten identisch'** = Testlogik (Assertions) wird NICHT bearbeitet;
   erlaubt sind ausschließlich: (a) `git mv` der Datei, (b) Package-Zeile
   bleibt identisch weil Paketpfad unverändert bleibt, (c) Import-Zeilen
   für getrennte Typen (S3), (d) Fakes statt Android-Klassen wo die Klassen
   umziehen.
3. **Zählweise vor/nach:** app-before == app-after + umgezogene Tests
   (Baseline am Bau-Commit FRISCH messen — am HEAD 74b6ddc ist sie 911 [K6];
   Beispiel-Rechnung: 911 = app-after 868 + :core 43 nach S2 — Reconciliation-
   Tabelle im Commit-Report JE Schritt). Kein Test wird gelöscht, kein test
   skipped.
4. **Robolectric-Tests bleiben in :app** (robolectric-Dep wandert nicht nach
   :core); :core-Tests sind pure JVM (junit + gson + coroutines-test).
5. Beweis-Zeile je PC-Bau: Task-Name + Exit-Code + Testzahl im Report.

## 7. Risiken

1. **Split-Package** (`com.hermesandroid.bridge.crypto` über :core+:app):
   Kotlin/JVM erlaubt, aber K2-incremental/Bewegungs-Randfälle sind möglich —
   Beobachtungspflicht in S2; Alternative bei rotem Compile: Glue-classes
   unter `…crypto.android` umbenennen (1 Import-Umstellung).
2. **Compose-`Immutable`-Annotation** auf umgezogenen Payload-Klassen: entfällt
   im :core-Quellcode (nur Compiler-Hint, kein Verhalten); :app-Ansichtsfelder
   behalten das Muster.
3. **DashboardRules-R-Referenzen**: nur der Label-Zweig (`LabelRes`, R.string/
   R.plurals) ist R-lastig — die Typ-Schere (S3) darf keine Label-Logik
   mitreißen.
4. **RelayClient-Monolith (6083 Zeilen)**: S5 ist der einzige invasive Schritt
   — Objekt-API-Fassade als Stabilisierung; je Teil-Extraktion der
   Voll-Suite-Lauf, kein Batch-Zug.
5. **AGP-Varianten**: :core erzeugt EINE Artefakt-Linie — kein Variant-
   matching nötig; Falls AGP die :core-Dep in beiden Flavors verlangt,
   `implementation` reicht (JVM-Modul hat keine Variante).
6. **Brief-Zahl-Diskrepanz aufgelöst [K6]**: 910 war zum Doc-Stand korrekt;
   55b7ed6 (W24b-Fix, NACH dem Doc) fügte +1 @Test (WindowFoldRulesTest) hinzu
   → 911 am HEAD 74b6ddc. Das GATE zählt die FRISCHE Messung am Bau-Commit
   + Reconciliation, nicht die Literale (Regel wie §6.1/§6.3).
7. **K2/Gradle-Cache-Randfälle beim neuen Modul** (erster Compile frisst
   manchmal falsche Katalog-Lookups): Vorlage :wearcontract beweist die
   versionless-Plugin-Deklaration — dieselbe Form nutzen, nichts Neues pinnt.

## 8. Akzeptanz-Beweise (PC-Bau-Welle)

| Gate | Task | Beweis (Exit-Code) |
|---|---|---|
| G1 Handy-Suite unverändert | `gradlew :app:testGithubDebugUnitTest` | 0 + Testzahl == Vorher-Messung |
| G2 :core-Suite | `gradlew :core:test` | 0 + Summe der umgezogenen Tests |
| G3 :wear-Compile | `gradlew :wear:assembleDebug` | 0 (hängt an :core) |
| G4 Flavor-Freiheit | `gradlew :app:assembleDebug :app:assemblePlayDebug` | 0 beide Varianten |
| G5 :wearcontract+:wear unverändert | `gradlew :wearcontract:test :wear:test` (BEIDE Tasks) | 0 je Task; :wearcontract = 43, :wear = 49 @Test unverändert [K4] |
| G6 Reconciliation | manuell | app-after + umgezogene == app-before (je Schritt dokumentiert) |

Erweiterung um Robolectric-Läufe: G1 deckt sie ab (Robolectric-Tests laufen in
:app-suite).

## 9. Offene Punkte (kein Blocker für den Bau-Start)

- Endpunkt von S5 (wie tief der Engine-Split reicht) entscheidet die PC-Bau-
  Welle an der Suite-Zahl, nicht dieses Dokument.
- mTLS-Trennung (KeyChain-Glue vs Der-Kern) für die eigenständige Uhr: M2-
  Nachwelle; die Uhr braucht ggf. einen eigenen TLS-Anschluss.
- ChatHistoryStore-Split (S6) nur falls die Uhr einen eignen Spool-Vertrag
  gegen :core braucht.
