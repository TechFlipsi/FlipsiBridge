# W30 Wear-Sync-Vertrag (Modus 1 „Mitgelt") — Design-SSOT für :wearcontract

Stand: 30.11.2026 (W30, Koordinator-Design). Gilt für M1. Basis: ROADMAP-WEAROS-v3.md §2/§4. Verbindliche Quelle für Handy-Sync-Lane UND Uhr-UI-Lane — Abweichungen nur mit dokumentierter Begründung im Report.

## 1. Architektur
- PROD-Transport = Wear-DataLayer (MessageClient für JSON-Frames, ChannelClient für Voice-Dateien). Emulator-Drills = TcpTransport (Uhr → 10.0.2.2:<hostPort> → `adb -s emulator-5556 forward` → Handy-App). Auswahl: BuildConfig.DEBUG + Drill-Prop → TcpTransport, sonst DataLayer. Sync-LOGIK ist transport-unabhängig.
- NEUES Gradle-Modul `:wearcontract` (JVM-only, org.jetbrains.kotlin.jvm, KEINE Android-Deps): Frames (reine data classes), Konstanten, Transport-Interfaces, Zustands-Regeln. app + wear hängen ab (implementation(project(":wearcontract"))). Serialisierung je App über die bestehende Gson-Abhängigkeit (app hat Gson; wear bekommt gson dep), wearcontract selbst bleibt serialisierungs-frei.
- Uhr = Anzeige-Sitzung: KEINE Uhr-seitige Disk-Persistenz in M1 (Snapshot bei jedem (Re)Connect, In-Memory-Liste, Cap 200).

## 2. Frames (Gson, je data class mit `type`-Diskriminator, Feldnamen VERBINDLICH)
Watch→Phone (W2P):
- `W2PTextSend(type="w2p_text", clientMsgId: String, text: String)` — Nutzer sendet Text von der Uhr.
- `W2PVoiceSend(type="w2p_voice_send", clientMsgId: String, mime: String, sizeBytes: Long)` — Diktat fertig, Datei kommt über den Datei-Kanal (Key = clientMsgId, MIME analog Handy-Media-Recorder-Config, AAC/M4A).
- `W2PPlaybackRequest(type="w2p_playback_req", serverMsgId: String)` — Uhr will empfangene Voice hören.
- `W2PReadUp(type="w2p_read_up", serverMsgId: String)` — auf Uhr gelesen (Handy meldet chat.read-Äquivalent intern weiter wie bei eigenem UI-Lesen).

Phone→Watch (P2W):
- `P2WChatSnapshot(type="p2w_chat_snapshot", agent: AgentStatusInfo, msgs: List<ChatMsgInfo>)` — bei (Re)Connect; max 50 letzte.
- `P2WChatDelta(type="p2w_chat_delta", agent: AgentStatusInfo, add: List<ChatMsgInfo>, upd: List<ChatMsgInfo>)` — neue/geänderte Nachrichten.
- `ChatMsgInfo(serverMsgId: String, fromUser: Boolean, ts: Long, text: String?, state: String, voice: VoiceInfo?)` — state = bestehende Chip-Rang-Kurzel des Handy-Chats (gleiche Semantik wie ChatStatusRank-Welt: sending/delivered/read…).
- `VoiceInfo(mime: String, sizeBytes: Long)` — Markierung „hat Voice", Bytes nur auf Anforderung (W2PPlaybackRequest → Datei-Kanal → Uhr).
- `AgentStatusInfo(working: Boolean, label: String?)` — Status-Kopfzeile (gleiche Quelle wie Handy-Chat-Kopf).
- `P2WVoiceReady(type="p2w_voice_ready", serverMsgId: String, mime: String, sizeBytes: Long)` — Datei folgt im Datei-Kanal.
- `P2WPinConfig(type="p2w_pin_config", active: Boolean, hashBase64: String?, saltBase64: String?, iterations: Int)` — PIN-Spiegel: Handy-AppLock-Verifikationsmaterial (hash+salt+iterations, NIE Klartext-PIN), bei Änderung + Connect. Uhr verifiziert LOAKAL (PBKDF2, gleiche Parametrierung wie Handy-AppLock).
- `P2WOfflineHint(type="p2w_offline", reason: String)` — Handy kennt Agent/Relay nicht (Trennung), Uhr zeigt ehrliche Zeile.

## 3. Datei-Kanal (Voice)
- Interface: `sendFile(fileId: String, bytes: ByteArray, onDone/OnError-Callbacks)` + `onFile(fileId, bytes)`-Listener; fileId = clientMsgId (Uhr→Handy) bzw. serverMsgId (Handy→Uhr).
- DataLayer: ChannelClient (Kanal pro Transfer, Handshake über Channel-Pfade "/voice_up" bzw. "/voice_down").
- TCP-Drill: Längen-präfixierte Binärframes im selben Socket (fileId-Länge, fileId, Payload-Länge, Payload, chunk ~64 KB).
- Voice-Kette Uhr→Handy: W2PVoiceSend → Datei → Handy POST /media über bestehenden Handy-Media-Pfad → Handy-Chat-Store-Update → P2WChatDelta (eigene ausgehende Voice-Bubble mit state-Kette). Empfangen: Handy lädt Media per bestehendem Pfad erst bei W2PPlaybackRequest (kein Push der Bytes ohne Anfrage) → P2WVoiceReady → Datei → Uhr spielt (MediaPlayer, 1 Tap Play/Stop, Lautsprecher).

## 4. Transport-Interfaces (in :wearcontract, callback-basiert, kein Coroutinen-Zwang)
```kotlin
interface WearTransport {
  val isConnected: Boolean
  fun start(); fun stop()
  var onFrame: ((String /*json*/) -> Unit)?; var onFile: ((String, ByteArray) -> Unit)?
  fun sendFrame(json: String); fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit)
}
```
Je Seite EINE Implementierung (Handy: DataLayerTransportPhone + TcpServerTransport; Uhr: DataLayerTransportWatch + TcpClientTransport). Drill-Auswahl über BuildConfig.DEBUG + Systemprop `wear_drill_tcp` (Uhr: Ziel-Host/Port per Prop; Handy: Lauschen). Debug-Drill-UI-Hinweis „Drill-Verbindung" auf der Uhr (erkennbar, nie in Release).

## 5. UX-Zeilen (roadmap §5, wörtlich, Strings ×3 Locales, DE-Basis wie App)
- Ohne Handy-Sitzung: „Starte zuerst FlipsiBridge auf deinem Handy."
- Handy weg (Mitgelt): „Handy nicht verbunden — Agent nicht erreichbar. Handy verbinden ODER Uhr eigenständig einrichten (Handy-App → Uhr)."
- Neue Nachricht: Vibration + Zähler, KEIN Ton/Doppelprompt. Status-Kopfzeile oben (working/label), PIN-Gate beim Öffnen wenn active.
- EIN Screen: Liste (neueste unten, Auto-Scroll), unten Mikro-Button + Text-Eingabe; Wear-Komponenten (ScalingLazyColumn/LazyColumn je wear-compose-1.4.1-Verfügbarkeit, dokumentieren), Rund-Rand-Paddings.

## 6. Test-Pflicht (JVM, :wearcontract + je App)
- Frame-Roundtrip (Gson je Frame), Delta/Snapshot-Zustandsmaschine (Uhr-Seite: In-Memory-Store, Cap, Read-Up-Mapping), PIN-Verify-Regeln (PBKDF2-Parameter), Voice-Chunk-Reassembly (TCP-Frame-Parsing).
- Handy-Suite 722 muss UNVERÄNDERT grün bleiben (M2-Gate; M1-Bau prüft Voll-Suite am PC).
