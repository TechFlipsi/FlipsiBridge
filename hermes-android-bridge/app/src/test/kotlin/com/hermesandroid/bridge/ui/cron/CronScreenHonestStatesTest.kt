package com.hermesandroid.bridge.ui.cron

import com.hermesandroid.bridge.core.CronJobItem
import com.hermesandroid.bridge.core.CronJobState
import com.hermesandroid.bridge.ui.dashboard.DashboardRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30-Befund „irreführende Anzeige ‚keine Cronjobs’“ (eigene Datei — der
 * Bestand CronScreenRulesTest bleibt UNVERÄNDERT): die Regeln je
 * ehrlicher Zustand —
 *  - (a) Liste verarbeitet, 0 Jobs → Keine-Jobs-Gruppe ([listReceived] true),
 *  - (b) in dieser App-Sitzung KEINE Liste verarbeitet → Hinweis-Gruppe
 *        „Liste noch nicht geladen“ je verbundenen Agent ([listReceived]
 *        false — die UI behauptet NIE Jobs), auch Presence-lose verarbeitete
 *        Stände spiegeln ihren Zustand,
 *  - (c) kein Stand angekommen und keine Presence-Zeile → GENAU kein Gruppe
 *        (die UI zeigt den „nichts angekommen“-Leertext),
 *  - (d) Zeilen tragende Stände bleiben exakt (REPLACE, Sortierung,
 *        Legacy-Union ohne leere Stände).
 * Rein JVM (keine Android-Imports) — gleiche Faser wie CronScreenRulesTest.
 */
class CronScreenHonestStatesTest {

    private val t0 = 1_700_000_000_000L

    private fun agent(id: String, name: String = id, online: Boolean = false) =
        CronScreenRules.AgentRef(id, name, online)

    private fun job(
        name: String,
        nextAt: Long? = null,
        cronId: String? = null,
    ) = CronJobItem(
        name = name,
        state = CronJobState.PLANNED,
        nextAtMs = nextAt,
        cronId = cronId,
    )

    // ── (a): die Faltung trägt den verarbeiteten 0-Jobs-Stand ────────────────

    @Test
    fun receivedEmptyStandKeepsTheAgentKey() {
        var merged = CronScreenRules.replaceAgentJobs(
            emptyMap(), "boss", listOf(job("B")),
        )
        // REPLACE je Frame — der 0-Jobs-Stand IST der ehrliche Empfangs-Merker:
        merged = CronScreenRules.replaceAgentJobs(merged, "boss", emptyList())
        assertTrue(merged.containsKey("boss"))
        assertTrue(merged["boss"]!!.isEmpty())
        // REPLACE reiht FRISCH ein (remove + put), andere Agenten unangetastet:
        merged = CronScreenRules.replaceAgentJobs(merged, "worker", listOf(job("W")))
        merged = CronScreenRules.replaceAgentJobs(merged, "boss", emptyList())
        assertEquals(listOf("worker", "boss"), merged.keys.toList())
        assertTrue(merged["boss"]!!.isEmpty())
    }

    @Test
    fun flattenStillIgnoresReceivedEmptyStands() {
        // Die Legacy-Union des Dashboards sieht leere Stände als NICHTS (Ziel (d)):
        val merged = CronScreenRules.replaceAgentJobs(
            mapOf("worker" to listOf(job("W"))), "boss", emptyList(),
        )
        assertEquals(listOf("W"), CronScreenRules.flattenJobs(merged).map { it.name })
    }

    // ── (a): die UI-Regel zeigt Keine-Jobs NUR je verarbeiteter Liste ────────

    @Test
    fun processedZeroJobsStandIsAnHonestGroup() {
        val groups = CronScreenRules.groups(
            jobsByAgent = mapOf("boss" to emptyList()),
            agents = listOf(agent("boss", "Haupt", online = true)),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        assertEquals(listOf("boss"), groups.map { it.agentKey })
        assertEquals("Haupt", groups[0].displayName)
        assertTrue(groups[0].listReceived)
        assertTrue(groups[0].rows.isEmpty())
    }

    // ── (b): ohne verarbeitete Liste wird KEINE Jobs-Behauptung gemacht ──────

    @Test
    fun agentWithoutProcessedStandGetsTheNotLoadedGroup() {
        val groups = CronScreenRules.groups(
            jobsByAgent = emptyMap(),
            agents = listOf(agent("boss", "Haupt"), agent("worker", "Helfer")),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        // JE verbundenen Agenten sichtbar (Ziel (b)) — Reihen-Fibel = presence:
        assertEquals(listOf("boss", "worker"), groups.map { it.agentKey })
        assertTrue(groups.all { !it.listReceived })
        assertTrue(groups.all { it.rows.isEmpty() })
        // Legacy-Bestand (ohne W30-Flag) bleibt exakt — Agenten ohne Stand
        // bekommen KEINE Gruppe (Parität agentsWithoutJobsGetNoGroup):
        assertTrue(
            CronScreenRules.groups(emptyMap(), listOf(agent("boss", "Haupt")), t0).isEmpty(),
        )
    }

    @Test
    fun mixedStandSplitsHonestStatesPerAgent() {
        // Agent A: Zeilen · Agent B: verarbeitete 0-Jobs-Liste · Agent C: nie
        // eine Liste erhalten — DREI Zustände in EINER Sektion:
        val groups = CronScreenRules.groups(
            jobsByAgent = mapOf(
                "b" to emptyList(),
                "a" to listOf(job("A1", t0 + 60_000L, "c-a1")),
            ),
            agents = listOf(agent("a", "A"), agent("b", "B"), agent("c", "C")),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        assertEquals(listOf("a", "b", "c"), groups.map { it.agentKey })
        assertTrue(groups[0].listReceived)
        assertEquals(1, groups[0].rows.size)
        assertTrue(groups[1].listReceived)
        assertTrue(groups[1].rows.isEmpty())
        assertFalse(groups[2].listReceived)
    }

    @Test
    fun presencelessProcessedStandsStayHonestToo() {
        // Frame-Zweige ohne Presence-Zeile (auch der ""-Eimer) spiegeln denselben
        // Zustand — der Empfang bleibt ehrlich je Frame-Träger:
        val named = CronScreenRules.groups(
            jobsByAgent = mapOf("orphan" to emptyList()),
            agents = emptyList(),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        assertEquals(listOf("orphan"), named.map { it.agentKey })
        assertTrue(named[0].listReceived)
        val unknown = CronScreenRules.groups(
            jobsByAgent = mapOf("" to emptyList()),
            agents = emptyList(),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        assertEquals(1, unknown.size)
        assertTrue(unknown[0].listReceived)
    }

    // ── (c): GENAU nichts angekommen = GENAU keine Gruppe ────────────────────

    @Test
    fun overallNothingArrivedIsExactlyNoGroups() {
        // Kein Presence und kein Stand → Leertext-Fall der UI (groups leer):
        assertTrue(
            CronScreenRules.groups(
                emptyMap(), emptyList(), t0, showHonestAgentStates = true,
            ).isEmpty(),
        )
        // Presence vorhanden → KEIN Leertext-Fall: die nicht-geladen-Gruppen
        // sprechen (die UI zeigt sie statt der Leertext-Karte).
        assertFalse(
            CronScreenRules.groups(
                emptyMap(),
                listOf(agent("boss", "Haupt", online = true)),
                t0,
                showHonestAgentStates = true,
            ).isEmpty(),
        )
    }

    // ── (d): der normale Bestand bleibt exakt ────────────────────────────────

    @Test
    fun rowBearingGroupsStaySortedAndReceived() {
        val groups = CronScreenRules.groups(
            jobsByAgent = mapOf(
                "boss" to listOf(
                    job("später", nextAt = t0 + 90_000L, cronId = "late"),
                    job("fällig", nextAt = t0 + 60_000L, cronId = "soon"),
                ),
            ),
            agents = listOf(agent("boss", "Haupt")),
            nowMs = t0,
            showHonestAgentStates = true,
        )
        assertEquals(1, groups.size)
        // Geplante nach nächster Ausführung — dieselbe Sortier-Faser:
        assertEquals(listOf("soon", "late"), groups[0].rows.map { it.item.cronId })
        assertTrue(groups[0].rows.all { it.item.cronId != null })
        val sorted = DashboardRules.cronSortedRows(
            groups[0].rows.map { it.item }, t0,
        )
        assertEquals(groups[0].rows.map { it.item.name }, sorted.map { it.name })
    }
}
