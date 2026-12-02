package com.hermesandroid.bridge.wear

import com.hermesandroid.bridge.client.ChatBackfillRules
import com.hermesandroid.bridge.client.WearRelayHost
import com.hermesandroid.bridge.client.WearRelayLeg
import com.hermesandroid.bridge.client.WearRelayPhase
import com.hermesandroid.bridge.client.WearRelayPlan
import com.hermesandroid.bridge.client.WearRelaySendOutcome
import com.hermesandroid.bridge.client.WearRelaySendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M2-L2 (S5b): Brücken-Verband der Uhr-Seite — Engine-Töne werden je
 * Welle einmal gemeldet (Durchleitung), Pläne wechseln Runde-1-Engine →
 * Retry-Vault, UI-Ereignisse werden ohne Agenten-Kennung durchgelassen, §6
 * Rückwechsel schließt sauber und räumt den Verlauf. Die Fakes sind
 * JVM-rein (kein Android, kein :core-Netz).
 */
class WearOwnChatBridgeTest {

    private class FakeEngineDoor : WearOwnEngineDoor {
        var waveCalls = 0
        var wavePlan: WearRelayPlan? = null
        var denied = 0
        var deniedDetail: String? = null
        var enrolled = 0
        var sessionActive = 0
        var mirrorCallback: (() -> Unit)? = null

        override fun beginConnectWave(): WearRelayPlan? {
            waveCalls++
            return wavePlan
        }

        override fun notifyConnectDenied(detail: String?) {
            denied++
            deniedDetail = detail
        }

        override fun notifyEnrolled() {
            enrolled++
        }

        override fun notifySessionActive() {
            sessionActive++
        }

        override fun setOnMirrorRequested(callback: (() -> Unit)?) {
            mirrorCallback = callback
        }
    }

    private class FakeLeg : WearRelayLeg {
        var started = 0
        var stopped = 0
        var chatReadyValue = false
        var pendingValue = 0
        val sent = ArrayList<String>()
        var sendResult = WearRelaySendOutcome("w-fake", WearRelaySendResult.SENT)
        var planProvider: (() -> WearRelayPlan?)? = null

        override fun start() {
            started++
        }

        override fun stop() {
            stopped++
        }

        override fun sendChatText(text: String): WearRelaySendOutcome {
            sent.add(text)
            return sendResult
        }

        override fun chatReady(): Boolean = chatReadyValue

        override fun pendingCount(): Int = pendingValue

        override fun phaseView(): WearRelayPhase = WearRelayPhase.OFFLINE
    }

    private class RecordingUi : WearOwnChatBridge.WearOwnChatUi {
        var resets = 0
        val phases = ArrayList<WearRelayPhase>()
        val replies = ArrayList<String>()
        val histories = ArrayList<List<ChatBackfillRules.BackfillEntry>>()
        val ownSents = ArrayList<Pair<String, Boolean>>()
        val spools = ArrayList<Pair<Int, Int>>()

        override fun onOwnPhase(phase: WearRelayPhase) {
            phases.add(phase)
        }

        override fun onAgentReply(text: String, msgId: String?, ts: Long) {
            replies.add(text)
        }

        override fun onChatHistory(entries: List<ChatBackfillRules.BackfillEntry>) {
            histories.add(entries)
        }

        override fun onOwnSent(msgId: String, ok: Boolean) {
            ownSents.add(msgId to ok)
        }

        override fun onSpoolChanged(pendingCount: Int, droppedTotal: Int) {
            spools.add(pendingCount to droppedTotal)
        }

        override fun onOwnReset() {
            resets++
        }
    }

    private val planA = WearRelayPlan("watch-1", "http://10.0.2.2:8791", "codeB64", "aa", "bb")

    @Test
    fun `start öffnet das bein mit dem guide-wellen-plan (einmal)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()
        assertEquals(1, door.waveCalls)
        assertEquals(1, leg.started)
        assertTrue(b.active)
        // Doppelstart bleibt still (kein zweites Wellen-Ton):
        b.startOwnMode()
        assertEquals(1, door.waveCalls)
        assertEquals(1, leg.started)
    }

    @Test
    fun `ohne wellen-plan bleibt das bein zu und meldet nichts`() {
        val door = FakeEngineDoor() // wavePlan = null
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()
        assertEquals(0, leg.started)
        assertFalse(b.active)
        assertEquals(0, ui.resets)
    }

    @Test
    fun `pläne wechseln — runde 1 engine-plan, retries frisch aus dem vault`() {
        var freshCalls = 0
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val ui = RecordingUi()
        val planB = WearRelayPlan("watch-1", "http://10.0.2.2:8791", "c2", "aa", "bb")
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { if (freshCalls++ == 0) planB else null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()
        val planProvider = leg.planProvider!!
        assertEquals("runde 1 = guide-welle", planA, planProvider())
        assertEquals("retry 1 = frischer vault-plan (re-provision [L2])", planB, planProvider())
        assertNull("vault leer → runde bricht ehrlich", planProvider())
        assertNull("weiterhin leer (kein rate-sturm), kein engine-ton", planProvider())
        assertEquals(1, door.waveCalls)
    }

    @Test
    fun `tor-töne und ui-ereignisse laufen durch (agenten-kennungen fallen weg)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()

        val host = b as WearRelayHost
        host.onPhase(WearRelayPhase.LINKED) // [L7]-Welt: Phase sichtbar
        host.onConnectDenied("code-in-use")
        host.onEnrolled()
        host.onSessionActive("alpha")
        host.onChatReply("alpha", "hallo sir", "m-1", 42)
        host.onChatHistory("alpha", listOf(
            ChatBackfillRules.BackfillEntry("m0", "verlauf", fromAgent = true, ts = 1),
        ))
        host.onOwnSent("w-1", true)
        host.onSpoolChanged(2, 1)

        assertEquals(1, door.denied)
        assertEquals("code-in-use", door.deniedDetail)
        assertEquals(1, door.enrolled)
        assertEquals(1, door.sessionActive)
        assertEquals(listOf(WearRelayPhase.LINKED), ui.phases)
        assertEquals("hallo sir", ui.replies.single())
        assertEquals(1, ui.ownSents.size)
        assertTrue(ui.ownSents.first().second)
        assertEquals(2 to 1, ui.spools.single())
        assertEquals("verlauf", ui.histories.single().single().text)
    }

    @Test
    fun `mirror-rueckwechsel über die engine-tür schließt sauber und räumt auf (s6)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()
        // P2WMode(mirror) kam am Handy → Engine ruft onMirrorRequested:
        door.mirrorCallback?.invoke()
        assertEquals(1, leg.stopped)
        assertEquals(1, ui.resets)
        assertFalse(b.active)
        assertFalse(b.chatReady())
        // Doppel-Stop bleibt still:
        b.stopOwnMode()
        assertEquals(1, ui.resets)
    }

    @Test
    fun `directer stop schließt und räumt ebenfalls (vm-seite)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        b.startOwnMode()
        b.stopOwnMode()
        assertEquals(1, leg.stopped)
        assertEquals(1, ui.resets)
        assertNull(door.mirrorCallback)
    }

    @Test
    fun `senden läuft durchs bein (vm-route)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.startOwnMode()
        val out = b.sendOwnText("eigen-modus-zeile")
        assertEquals(WearRelaySendResult.SENT, out!!.result)
        assertEquals("eigen-modus-zeile", leg.sent.single())
        leg.chatReadyValue = true
        assertTrue(b.chatReady())
        assertEquals(0, b.pendingCount())
    }

    @Test
    fun `send vor dem start ist null (kein bein)`() {
        val door = FakeEngineDoor()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> FakeLeg() },
        )
        assertNull(b.sendOwnText("niemand hört"))
        assertFalse(b.chatReady())
    }

    // ── H-2 (Welle 12): Erstprovision-Warteschiene ──────────────────────────

    @Test
    fun `h2 mode-own ohne plan wartet — cfg-arrival startet nach`() {
        val door = FakeEngineDoor() // wavePlan = null (Vault leer, Erst-Provision)
        val leg = FakeLeg()
        val ui = RecordingUi()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.ui = ui
        // Modus-Wort traf vor der Konfig ein: WARTEN (kein toter Start).
        b.startOwnModeWhenReady()
        assertEquals("kein Start am leeren Vault", 0, leg.started)
        assertEquals("plan-los gehört: EINE beginConnectWave-Frage → warte", 1, door.waveCalls)
        assertFalse(b.active)
        // cfg kam (Engine füllt Vault + Welle) → Plan lieferbar → Nachzieh:
        door.wavePlan = planA
        b.ownConfigArrived()
        assertEquals("beginConnectWave nach dem cfg (frage 1 + frage 2)", 2, door.waveCalls)
        assertEquals(1, leg.started)
        assertTrue(b.active)
        // Warteschiene abgeräumt — kein zweiter Nachzieh:
        b.ownConfigArrived()
        assertEquals(2, door.waveCalls)
        assertEquals(1, leg.started)
    }

    @Test
    fun `h2 mode-own mit belastbarem plan startet sofort (cfg zuerst am draht)`() {
        val door = FakeEngineDoor()
        door.wavePlan = planA
        val leg = FakeLeg()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg.planProvider = planProvider; leg },
        )
        b.startOwnModeWhenReady()
        assertEquals(1, leg.started)
        assertTrue(b.active)
    }

    @Test
    fun `h2 stop räumt die warteschiene (kein spät-start unter tot-leg)`() {
        val door = FakeEngineDoor() // kein Plan → WARTEN
        val leg = FakeLeg()
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider -> leg },
        )
        b.startOwnModeWhenReady()
        b.stopOwnMode()
        // §6-Rückwechsel während des Wartens: cfg später kommt NIEMALS mehr an.
        door.wavePlan = planA
        b.ownConfigArrived()
        assertEquals(0, leg.started)
        assertFalse(b.active)
    }

    /** D1-F2-Testband: zählsicheres Bein (started/stopped über AtomicInteger). */
    private class HammerLeg : WearRelayLeg {
        val started = java.util.concurrent.atomic.AtomicInteger()
        val stopped = java.util.concurrent.atomic.AtomicInteger()
        var planProvider: (() -> WearRelayPlan?)? = null

        override fun start() { started.incrementAndGet() }
        override fun stop() { stopped.incrementAndGet() }
        override fun sendChatText(text: String): WearRelaySendOutcome =
            WearRelaySendOutcome("w-hammer", WearRelaySendResult.REFUSED)
        override fun chatReady(): Boolean = false
        override fun pendingCount(): Int = 0
        override fun phaseView(): WearRelayPhase = WearRelayPhase.OFFLINE
    }

    @Test
    fun `warteschiene hat faden-verband — stop×start-hammer ohne geist-bein (D1-F2)`() {
        val door = FakeEngineDoor()
        val ui = RecordingUi()
        val legs = java.util.Collections.synchronizedList(ArrayList<HammerLeg>())
        val errors = java.util.Collections.synchronizedList(ArrayList<Exception>())
        val b = WearOwnChatBridge(
            door = door,
            freshPlan = { null },
            legFactory = { host, planProvider ->
                val l = HammerLeg().apply { this.planProvider = planProvider }
                legs.add(l)
                l
            },
        )
        b.ui = ui
        val stopper = Thread {
            repeat(400) { r ->
                try {
                    door.wavePlan = if (r % 3 == 0) null else planA
                    b.stopOwnMode()
                } catch (e: Exception) {
                    errors.add(e)
                }
            }
        }
        val starter = Thread {
            repeat(400) { r ->
                try {
                    door.wavePlan = if (r % 2 == 0) planA else null
                    b.startOwnModeWhenReady()
                } catch (e: Exception) {
                    errors.add(e)
                }
            }
        }
        stopper.start()
        starter.start()
        stopper.join(15_000)
        starter.join(15_000)
        assertTrue(
            "keine exception im storm (${errors.joinToString { it.javaClass.simpleName }})",
            errors.isEmpty(),
        )
        // Settle: LETZTER Zug ist ein Stop — danach darf nichts mehr leben:
        b.stopOwnMode()
        assertFalse("kein geist-bein nach dem stop", b.active)
        // Bilanz: JEDES geöffnete bein wurde ehrlich gestoppt (kein leak):
        val started = legs.sumOf { it.started.get() }
        val stopped = legs.sumOf { it.stopped.get() }
        assertTrue(
            "start/stop-bilanz ausgeglichen (started=$started stopped=$stopped)",
            started == stopped,
        )
        // Jeder Stop mit lebendem Bein meldet den Reset an die (gelöste) UI:
        assertTrue("bein-leben kam im storm vor (hammer war wirklich am draht)", started > 0)
    }
}
