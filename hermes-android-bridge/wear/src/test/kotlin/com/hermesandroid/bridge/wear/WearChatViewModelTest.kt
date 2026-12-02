package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.wearcontract.ChatMsgInfo
import com.hermesandroid.bridge.wearcontract.VoiceInfo
import com.hermesandroid.bridge.wearcontract.W2PPlaybackRequest
import com.hermesandroid.bridge.wearcontract.W2PReadUp
import com.hermesandroid.bridge.wearcontract.W2PTextSend
import com.hermesandroid.bridge.wearcontract.W2PVoiceSend
import com.hermesandroid.bridge.wearcontract.WearChatStoreRules
import com.hermesandroid.bridge.wearcontract.WearTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * W30 M1 (Lane W): ViewModel-Regeln gegen Fake-Transport (Brief Punkt 7) —
 * Kette Snapshot → Delta → Offline → ReadUp plus Voice-Lebenszyklus (Anfrage →
 * VoiceReady → Datei → Play-Auslieferung) und PIN-Gate-Regeln. KEIN Android im
 * Spiel; Vibration ist injizierter Zähler ([FakeTransport] + Callback).
 */
class WearChatViewModelTest {

    /** D1-F3-Testband: sendFrame-Lücke, in der ein Concurrent-Delta ankommt. */
    private class RacesTransport : FakeTransport() {
        /**
         * Delta, das EXAKT während des ReadUp-Sendewegs zustellen (Reentranz
         * am Fake = Modell des fremden Fadens im realen Verband).
         */
        var racedDelta: String? = null

        override fun sendFrame(json: String) {
            sentFrames.add(json)
            val delta = racedDelta
            if (json.contains("\"w2p_read_up\"") && delta != null) {
                racedDelta = null
                emitFrame(delta) // Concurrent-Append IM stale-Fenster
            }
        }
    }

    /** Vertrags-faithful Fake — keine Logik, nur Transport-Welt (Frames/Daten). */
    private open class FakeTransport : WearTransport, WearConnectionAware {
        var startedCount = 0
            private set
        var stoppedCount = 0
            private set

        override var isConnected: Boolean = false
        override var onFrame: ((String) -> Unit)? = null
        override var onFile: ((String, ByteArray) -> Unit)? = null
        override var onConnectionChanged: ((Boolean) -> Unit)? = null

        val sentFrames = mutableListOf<String>()
        val sentFiles = mutableListOf<Pair<String, ByteArray>>()

        override fun start() {
            startedCount++
        }

        override fun stop() {
            stoppedCount++
        }

        override fun sendFrame(json: String) {
            sentFrames.add(json)
        }

        override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
            sentFiles.add(fileId to bytes)
            done(true)
        }

        fun emitConnection(up: Boolean) {
            isConnected = up
            onConnectionChanged?.invoke(up)
        }

        fun emitFrame(json: String) {
            onFrame?.invoke(json)
        }

        fun emitFile(fileId: String, bytes: ByteArray) {
            onFile?.invoke(fileId, bytes)
        }
    }

    private fun fakeAndViewModel(): Triple<FakeTransport, WearChatViewModel, MutableList<Int>> {
        val vibrate = mutableListOf<Int>()
        val fake = FakeTransport()
        val vm = WearChatViewModel(
            transport = fake,
            clock = { 1_000L },
            onIncomingVibrate = { vibrate.add(1) },
        )
        vm.start()
        return Triple(fake, vm, vibrate)
    }

    private fun snapshotJson(vararg msgs: ChatMsgInfo, working: Boolean = false, label: String? = null): String {
        var agentJson = "{\"working\":" + working
        if (label != null) agentJson += ",\"label\":\"" + label + "\""
        agentJson += "}"
        return "{\"type\":\"p2w_chat_snapshot\",\"agent\":" + agentJson +
            ",\"msgs\":[" + msgs.joinToString(",") { msgLine(it) } + "]}"
    }

    private fun deltaJson(vararg msgs: ChatMsgInfo, working: Boolean = false): String =
        "{\"type\":\"p2w_chat_delta\",\"agent\":{\"working\":" + working +
            "},\"add\":[" + msgs.joinToString(",") { msgLine(it) } + "],\"upd\":[]}"

    /** ChatMsgInfo → JSON-Objekt (Handy-Gson-Default-Form: text-null → Feld weg). */
    private fun msgLine(msg: ChatMsgInfo): String {
        val textJson = msg.text?.let { ",\"text\":\"" + it + "\"" } ?: ""
        val voiceJson = msg.voice?.let {
            ",\"voice\":{\"mime\":\"" + it.mime + "\",\"sizeBytes\":" + it.sizeBytes + "}"
        } ?: ""
        return "{\"serverMsgId\":\"" + msg.serverMsgId + "\",\"fromUser\":" + msg.fromUser +
            ",\"ts\":" + msg.ts + ",\"state\":\"" + msg.state + "\"" + textJson + voiceJson + "}"
    }

    private fun msg(
        id: String,
        fromUser: Boolean,
        ts: Long,
        text: String? = "t",
        voice: VoiceInfo? = null,
        state: String = WearChatStoreRules.STATE_QUEUED,
    ): ChatMsgInfo = ChatMsgInfo(
        serverMsgId = id,
        fromUser = fromUser,
        ts = ts,
        text = text,
        state = state,
        voice = voice,
    )

    // ── Snapshot ────────────────────────────────────────────────────────────

    @Test
    fun `snapshot fuellt liste und agent ohne vibration`() {
        val (fake, vm, vibrate) = fakeAndViewModel()
        fake.emitConnection(true)
        fake.emitFrame(
            snapshotJson(
                msg("a-1", fromUser = false, ts = 1),
                msg("a-2", fromUser = true, ts = 2, state = WearChatStoreRules.STATE_READ),
            ),
        )
        assertEquals(2, vm.msgs.value.size)
        assertEquals("a-2", vm.msgs.value[1].serverMsgId) // neueste unten (ts sortiert)
        assertEquals(false, vm.agent.value!!.working)
        assertEquals(true, vm.snapshotSeen.value)
        assertEquals(0, vibrate.size)
    }

    @Test
    fun `snapshot mit ueber-masse respektiert cap 200`() {
        val (fake, vm, _) = fakeAndViewModel()
        fake.emitFrame(snapshotJson(*Array(260) { i -> msg("m-$i", fromUser = true, ts = i.toLong()) }))
        assertEquals(WearChatStoreRules.STORE_CAP, vm.msgs.value.size)
        assertEquals("m-259", vm.msgs.value.last().serverMsgId)
    }

    // ── Delta / Vibration / ReadUp ──────────────────────────────────────────

    @Test
    fun `neue agent-nachricht vibriert und liest up`() {
        val (fake, vm, vibrate) = fakeAndViewModel()
        fake.emitFrame(snapshotJson())
        fake.emitFrame(deltaJson(msg("a-9", fromUser = false, ts = 9)))
        assertEquals(1, vibrate.size) // EINE Störung je Delta
        assertFalse(vm.offlineHint.value)
        assertEquals(
            WearChatStoreRules.STATE_READ,
            vm.msgs.value.single { it.serverMsgId == "a-9" }.state,
        )
        val readUps = fake.sentFrames.mapNotNull { WearFrameCodec.decodeW2P(it) as? W2PReadUp }
        assertEquals(1, readUps.size)
        assertEquals("a-9", readUps.single().serverMsgId)
    }

    @Test
    fun `eigene nachricht vibriert nicht`() {
        val (fake, vm, vibrate) = fakeAndViewModel()
        fake.emitFrame(snapshotJson())
        fake.emitFrame(deltaJson(msg("u-1", fromUser = true, ts = 5)))
        assertEquals(0, vibrate.size)
        assertTrue(fake.sentFrames.none { WearFrameCodec.decodeW2P(it) is W2PReadUp })
        // KEIN optimistisches Bubble-Einfügen fehlt: der Delta-Weg hat geliefert.
        assertEquals("u-1", vm.msgs.value.single().serverMsgId)
    }

    @Test
    fun `doppeltes add bleibt idempotent und vibriert nur einmal`() {
        val (fake, vm, vibrate) = fakeAndViewModel()
        fake.emitFrame(deltaJson(msg("a-5", fromUser = false, ts = 5)))
        fake.emitFrame(deltaJson(msg("a-5", fromUser = false, ts = 5)))
        assertEquals(1, vm.msgs.value.size)
        assertEquals(1, vibrate.size)
    }

    @Test
    fun `upd setzt bestehende bubble nur bei existenz`() {
        val (fake, vm, _) = fakeAndViewModel()
        fake.emitFrame(deltaJson(msg("a-2", fromUser = false, ts = 2)))
        // upd-Feld direkt bauen (Delta mit upd):
        fake.emitFrame(
            "{\"type\":\"p2w_chat_delta\",\"agent\":{\"working\":false}," +
                "\"add\":[],\"upd\":[{\"serverMsgId\":\"ghost-9\",\"fromUser\":false,\"ts\":9," +
                "\"text\":\"Geist\",\"state\":\"read\"}]}",
        )
        assertEquals(1, vm.msgs.value.size) // Geist wird NICHT eingefügt (Store-Regel)
        fake.emitFrame(
            "{\"type\":\"p2w_chat_delta\",\"agent\":{\"working\":false}," +
                "\"add\":[],\"upd\":[{\"serverMsgId\":\"a-2\",\"fromUser\":false,\"ts\":2," +
                "\"text\":\"neu\",\"state\":\"delivered\"}]}",
        )
        assertEquals("delivered", vm.msgs.value.single().state)
        assertEquals("neu", vm.msgs.value.single().text)
    }

    // ── Offline ─────────────────────────────────────────────────────────────

    @Test
    fun `transport weg und offline-hint setzen die zeilen`() {
        val (fake, vm, _) = fakeAndViewModel()
        fake.emitConnection(true)
        fake.emitFrame(snapshotJson())
        assertTrue(vm.connection.value)
        fake.emitConnection(false)
        assertFalse(vm.connection.value) // UX-Zeile 2 über WearUiRules (siehe dessen Test)
        // Voice-Bytes sind Transport-Güter — weg (RAM-only, Anzeige-Sitzung):
        assertTrue(vm.voiceReady.value.isEmpty())
        fake.emitFrame("{\"type\":\"p2w_offline\",\"reason\":\"relay lost\"}")
        assertTrue(vm.offlineHint.value)
        fake.emitFrame(deltaJson(msg("a-6", fromUser = false, ts = 6)))
        assertFalse(vm.offlineHint.value) // Session lebt again → Zeile weg
    }

    // ── Senden ──────────────────────────────────────────────────────────────

    @Test
    fun `sendtext baut w2p_text mit clientid`() {
        val (fake, vm, _) = fakeAndViewModel()
        vm.sendText("Hallo vom Handy-Display")
        val frame = fake.sentFrames.single()
        val parsed = WearFrameCodec.decodeW2P(frame) as W2PTextSend
        assertEquals("Hallo vom Handy-Display", parsed.text)
        assertTrue(parsed.clientMsgId.startsWith("w"))
    }

    @Test
    fun `sendtext blank verwirft`() {
        val (fake, vm, _) = fakeAndViewModel()
        vm.sendText("   ")
        assertTrue(fake.sentFrames.isEmpty())
    }

    @Test
    fun `sendvoice schickt frame und datei mit upload-echo`() {
        val (fake, vm, _) = fakeAndViewModel()
        val uploads = mutableListOf<Boolean>()
        val bytes = ByteArray(64) { it.toByte() }
        vm.sendVoice(bytes) { uploads.add(it) }
        val parsed = WearFrameCodec.decodeW2P(fake.sentFrames.single()) as W2PVoiceSend
        assertEquals(WearChatViewModel.VOICE_MIME, parsed.mime)
        assertEquals(64L, parsed.sizeBytes)
        val (fileId, payload) = fake.sentFiles.single()
        assertEquals(parsed.clientMsgId, fileId)
        assertTrue(payload.contentEquals(bytes))
        assertEquals(listOf(true), uploads)
    }

    // ── Voice-Lebenszyklus ──────────────────────────────────────────────────

    @Test
    fun `playback anfrage wartet bis bytes ankommen und spielt dann`() {
        val (fake, vm, _) = fakeAndViewModel()
        val played = mutableListOf<Pair<String, ByteArray>>()
        vm.onPlayBytes = { id, bytes -> played.add(id to bytes) }
        fake.emitFrame(
            deltaJson(msg("s-1", fromUser = false, ts = 1, text = null, voice = VoiceInfo("audio/mp4", 42L))),
        )
        vm.requestPlayback("s-1")
        val req = fake.sentFrames.mapNotNull { WearFrameCodec.decodeW2P(it) as? W2PPlaybackRequest }
        assertEquals(1, req.size)
        assertEquals("s-1", req.single().serverMsgId)
        assertTrue("s-1" in vm.voiceWaiting.value)
        assertTrue(vm.voiceReady.value.isEmpty())

        // VoiceReady (Datei folgt) — wartet weiter:
        fake.emitFrame(
            "{\"type\":\"p2w_voice_ready\",\"serverMsgId\":\"s-1\",\"mime\":\"audio/mp4\",\"sizeBytes\":42}",
        )
        assertTrue("s-1" in vm.voiceWaiting.value)

        // Datei (fileId = serverMsgId) → auto-play:
        val bytes = ByteArray(42) { 7 }
        fake.emitFile("s-1", bytes)
        assertTrue("s-1" in vm.voiceReady.value)
        assertFalse("s-1" in vm.voiceWaiting.value)
        assertEquals(listOf("s-1" to bytes), played)

        // 2. Anfrage mit Bytes → sofort, kein zweiter Frame:
        vm.requestPlayback("s-1")
        assertEquals(1, fake.sentFrames.count { WearFrameCodec.decodeW2P(it) is W2PPlaybackRequest })
    }

    @Test
    fun `ram-cap hält die neuesten voice-bytes`() {
        val (fake, vm, _) = fakeAndViewModel()
        val msgs = (1..9).map { i -> msg("b-$i", fromUser = false, ts = i.toLong(), text = null, voice = VoiceInfo(WearChatViewModel.VOICE_MIME, 1L)) }
        fake.emitFrame(deltaJson(*msgs.toTypedArray()))
        for (i in 1..9) fake.emitFile("b-$i", byteArrayOf(i.toByte()))
        assertEquals(8, vm.voiceReady.value.size) // VOICE_BYTES_CAP
        assertFalse("b-1" in vm.voiceReady.value) // Ältester fliegt
        assertTrue("b-9" in vm.voiceReady.value)
    }

    // ── PIN-Gate ────────────────────────────────────────────────────────────

    @Test
    fun `pin gate aktiv verifiziert nur korrekt`() {
        val (fake, vm, _) = fakeAndViewModel()
        val iterations = 1_300
        val salt = ByteArray(16) { (it + 1).toByte() }
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("4321".toCharArray(), salt, iterations, 256))
            .encoded
        val materialJson = pinConfigJson(
            active = true,
            hashBase64 = Base64.getEncoder().encodeToString(hash),
            saltBase64 = Base64.getEncoder().encodeToString(salt),
            iterations = iterations,
        )
        fake.emitConnection(true)
        fake.emitFrame(materialJson)
        val gate = vm.pinGate.value
        assertTrue(gate.active)
        assertTrue(gate.locked)
        assertFalse(vm.applyPin("0000"))
        assertTrue(vm.pinGate.value.locked)
        assertTrue(vm.applyPin("4321"))
        assertFalse(vm.pinGate.value.locked) // unlocked bis zur nächsten Öffnung
    }

    @Test
    fun `pin gate aus beim inactive-config`() {
        val (fake, vm, _) = fakeAndViewModel()
        fake.emitFrame(pinConfigJson(active = false, hashBase64 = null, saltBase64 = null, iterations = 0))
        assertFalse(vm.pinGate.value.active)
        assertFalse(vm.pinGate.value.locked)
        assertFalse(vm.applyPin("4321"))
    }

    @Test
    fun `pin material ohne iterations wird verweigert`() {
        val (fake, vm, _) = fakeAndViewModel()
        val salt = ByteArray(16) { (it + 1).toByte() }
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("9999".toCharArray(), salt, 1_300, 256))
            .encoded
        // iterations=0 UND material da → PinVerifyRules schlägt fehl → nicht verifizierbar:
        fake.emitFrame(
            pinConfigJson(
                active = true,
                hashBase64 = Base64.getEncoder().encodeToString(hash),
                saltBase64 = Base64.getEncoder().encodeToString(salt),
                iterations = 0,
            ),
        )
        assertTrue(vm.pinGate.value.active)
        assertFalse(vm.applyPin("9999"))
        assertTrue(vm.pinGate.value.locked)
    }

    @Test
    fun `unbekannte frames ändern nichts`() {
        val (fake, vm, vibrate) = fakeAndViewModel()
        fake.emitFrame("{\"type\":\"w2p_text\",\"clientMsgId\":\"x\",\"text\":\"y\"}")
        fake.emitFrame("garbage")
        assertEquals(0, vm.msgs.value.size)
        assertEquals(0, vibrate.size)
        assertEquals(0, fake.sentFrames.size)
    }

    // ── Lane J (Bug 1, Drill-3-Beweis): Text-Sendeweg — GENAU EIN Frame je
    // Send-Runde; der Verlust-Fall (Transport tot) wirft NICHT und räumt die
    // Aufrufer-Feld-Räumung NICHT an (die Screen-Seite räumt VOR sendText,
    // unabhängig vom Transport-Ergebnis — w30-uhr-ok/w30-send2-Beweise).

    @Test
    fun `sendText baut genau einen w2p-textsend frame`() {
        val (fake, vm, _) = fakeAndViewModel()
        vm.sendText("w30-uhr-ok")
        assertEquals(1, fake.sentFrames.size)
        val frame = fake.sentFrames.single()
        val parsed = WearFrameCodec.decodeW2P(frame)
        assertTrue("Frame muss W2PTextSend sein", parsed is W2PTextSend)
        val textSend = parsed as W2PTextSend
        assertEquals("w30-uhr-ok", textSend.text)
        assertTrue("clientMsgId trägt Uhren-Präfix", textSend.clientMsgId.startsWith("w"))
        assertTrue("clientMsgId kollidiert nie mit reserviertem frame-Tag", textSend.clientMsgId != "frame")
    }

    @Test
    fun `sendText blank wirft null frames`() {
        val (fake, vm, _) = fakeAndViewModel()
        vm.sendText("")
        vm.sendText("   ")
        assertEquals(0, fake.sentFrames.size)
    }

    @Test
    fun `sendText bei sendeverlust wirft nicht mehr frames`() {
        // Fake, dessen sendFrame SCHLÄGT (Drill-3-Klasse: offline/Write-Fehl) —
        // sendText bleibt ungefährdet (keine Exception nach außen) und ruft
        // GENAU EINMAL sendFrame:

        val failing = object : WearTransport, WearConnectionAware {
            var sendFrameCalls = 0
            override var isConnected: Boolean = false
            override var onFrame: ((String) -> Unit)? = null
            override var onFile: ((String, ByteArray) -> Unit)? = null
            override var onConnectionChanged: ((Boolean) -> Unit)? = null
            override fun start() {}
            override fun stop() {}
            override fun sendFrame(json: String) {
                sendFrameCalls++
                throw RuntimeException("offline-Drill-Verband")
            }
            override fun sendFile(fileId: String, bytes: ByteArray, done: (Boolean) -> Unit) {
                done(false)
            }
        }
        val vm2 = WearChatViewModel(transport = failing, clock = { 5_000L })
        vm2.start()
        vm2.sendText("w30-uhr-ok")
        assertEquals(1, failing.sendFrameCalls)
        // Feld-Räumung bleibt AUSSEN an diesem Ergebnis (Screen räumt VOR sendText):
        assertEquals(0, vm2.msgs.value.size)
    }

    @Test
    fun `readup-rückschreib kassiert einen concurrent-append nicht weg (D1-F3)`() {
        // Jäger-Delta D1-F3 am HEAD: der ReadUp-Rückschreib schrieb den Stale-
        // Snapshot plain zurück (`_msgs.value = current`) — der Sendeweg
        // darüber öffnete das Fenster, in dem ein Concurrent-Append (Relay-
        // Delta, UI-Bubble) vom Snapshot verworfen wurde. Der Test schiebt
        // EXAKT in diese Lücke (Reentranz am Fake-Sendeweg): während der
        // a-1-ReadUp über sendFrame läuft, kommt das a-2-Delta durch.
        val vibrate = mutableListOf<Int>()
        val fake = RacesTransport()
        val vm = WearChatViewModel(
            transport = fake,
            clock = { 1_000L },
            onIncomingVibrate = { vibrate.add(1) },
        )
        vm.start()
        fake.emitFrame(snapshotJson())
        fake.racedDelta = deltaJson(msg("a-2", fromUser = false, ts = 2))
        fake.emitFrame(deltaJson(msg("a-1", fromUser = false, ts = 1)))
        // Das a-2-Bubble hat den Stale-Rückschreib ÜBERLEBT (beide stehen):
        assertEquals(2, vm.msgs.value.size)
        assertTrue(
            "a-2 bleibt im stand (kein verlorener append)",
            vm.msgs.value.any { it.serverMsgId == "a-2" },
        )
        // Und die ReadUp-Welt ist vollständig (a-1 UND a-2 gemeldet):
        assertEquals(
            setOf("a-1", "a-2"),
            fake.sentFrames
                .mapNotNull { WearFrameCodec.decodeW2P(it) as? W2PReadUp }
                .map { it.serverMsgId }
                .toSet(),
        )
    }

    /** P2WPinConfig-JSON-Bauer (Gson-Default-Form: nulls weggelassen nur bei null). */
    private fun pinConfigJson(active: Boolean, hashBase64: String?, saltBase64: String?, iterations: Int): String {
        val hashJson = hashBase64?.let { ",\"hashBase64\":\"$it\"" } ?: ""
        val saltJson = saltBase64?.let { ",\"saltBase64\":\"$it\"" } ?: ""
        return "{\"type\":\"p2w_pin_config\",\"active\":$active$hashJson$saltJson," +
            "\"iterations\":$iterations}"
    }
}
