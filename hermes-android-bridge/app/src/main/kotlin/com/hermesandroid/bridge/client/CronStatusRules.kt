package com.hermesandroid.bridge.client

import com.google.gson.JsonObject
import com.hermesandroid.bridge.ui.dashboard.DashboardRules

/**
 * W29-App (SUB-F): Regeln des cron.status-Kappen-Verbands — rein,
 * JVM-testbar, KEINE Android-Imports (gleiche Faser wie CronRemoveRules/
 * CronScreenRules; RelayClient bindet sie an die cron.status(-enc)-Frames,
 * CronScreen liest den Merker am Gruppen-Kopf).
 *
 * FRAME-VERTRAG (am echten Backend gegenlesen — §FRAME-VERTRAGS-LESEPFLICHT;
 * Quelle contrib/hermes-chat-plugin/adapter.py, §W29-Header + _cron_status_
 * payload): {type: "cron.status", v, agent_id, jobs: [...],
 * jobs_truncated?: true}. Das Flag steht TOP-LEVEL am Frame (Klartext-Pfad)
 * bzw. IN der ct-Payload (enc-Pfad — das Feld wirkt je Geräte-Session
 * identisch, AAD-unabhängig). Es wird NUR ALS TRUE gesendet (Abwesenheit =
 * Liste vollständig, nie false im Wire) und heißt GENAU „der Store hielt
 * mehr gültige Zeilen, als gesendet wurden“ (Cap je Frame, Sortierung
 * running→planned→paused). Die Zahl der Kappung ist KEIN Frame-Inhalt —
 * die App zeigt deshalb NUR DAS DASS („Weitere Jobs vorhanden“), nie ein
 * erfundenes „+N“.
 */
object CronStatusRules {

    /**
     * jobs_truncated STRIKT lesen (GSON-ASBOOLEAN-KOERZION, immer-on): nur
     * ein ECHTES JSON-true zählt — ein "true"-String, eine Zahl, ein Objekt
     * oder Abwesenheit = false. Der Vertrag sendet false nie (Abwesenheit =
     * vollständig); ein boolesches false, falls es eines Tages auftaucht,
     * heißt trotzdem „vollständig“ — die REPLACE-Faser unten räumt den
     * Merker dann ehrlich.
     */
    fun jobsTruncated(json: JsonObject): Boolean {
        val field = json.get("jobs_truncated") ?: return false
        if (!field.isJsonPrimitive) return false
        val primitive = field.asJsonPrimitive
        if (!primitive.isBoolean) return false
        return primitive.asBoolean
    }

    /**
     * Kappen-Merker je Agent (pure, für AtomicStateFlow-Updates): je Frame
     * REPLACE in derselben Faser wie CronScreenRules.replaceAgentJobs —
     * Flag true = Merker am Agenten, false/abwesend = Merker WEG (der
     * Merker überlebt nie einen Frame ohne Flag; gekappte Stands gehen
     * ehrlich auf „vollständig“ zurück, wenn der Store sinkt). Der
     * ""-Eimer (Frame ohne agent_id → Fallback-Gruppe) ist erlaubter
     * Träger — der Stand lebt am Frame, nicht an der Presence.
     */
    fun replaceAgentTruncated(
        current: Set<String>,
        agentKey: String,
        jobsTruncated: Boolean,
    ): Set<String> {
        val next = LinkedHashSet(current)
        if (jobsTruncated) {
            next.add(agentKey)
        } else {
            next.remove(agentKey)
        }
        return next
    }

    /**
     * W29-G2 (SUB-G, ehrlicher App-Truncation-Marker): ODER-Verknüpfung
     * jeder Kappungs-Ursache — Adapter-Flag ([jobsTruncated] am Frame/ct)
     * ODER die EIGENE App-Kappung (jobs > [DashboardRules.CRON_ROW_CAP]:
     * die App speichert ALLE Frame-Zeilen, zeigt aber gedeckelt). Vorher
     * zeigte die App Zeilen 17..32 still OHNE Hinweis, wenn das Adapter-
     * Flag fehlte (Adapter-Cap 32 > App-Anzeige-Cap 16 = Cross-Layer-Lücke).
     * Nur die ANGEZEIGTEN Zeilen zählen für die „mehr da“-Aussage: ein
     * Frame mit jobs > Cap erzeugt IMMER den Merker (die Zahl der Kappung
     * ist wie beim Adapter KEIN Inhalt — nur das DASS).
     */
    fun effectiveTruncated(
        frameFlag: Boolean,
        jobsSize: Int,
        cap: Int = DashboardRules.CRON_ROW_CAP,
    ): Boolean = frameFlag || jobsSize > cap

    /**
     * W29 (SUB-F, F6): Ausgang der cron-Steuer-Verben
     * (sendCronRemove/sendCronTogglePause|Resume/sendCronAdd) — die UI snackt
     * JE Grund sichtbar (§AKTIONEN-MIT-ERGEBNIS: stummes runCatching = „Button
     * tut nichts“-Befund) und LÜGT nie Verbindung, wenn der Grund der Stand ist:
     * - [SENT]: Frame am Draht (die Ack-Staffeln snacken je Ausgang).
     * - [REFUSED_STATE]: Frame-Bau verweigert — ohne Verbriefung (cron.remove/
     *   cron.pause/cron.resume ohne cron_id) oder ohne Träger/Form
     *   (cron.add ohne agent_id bzw. unvollständigem Job).
     * - [REFUSED_CHANNEL]: kein WS-Kanal ([[RelayClient.sendRawFrame]] false)
     *   → die bestehenden Verbindungs-Hinweis-Snacks gelten.
     */
    enum class SendOutcome { SENT, REFUSED_STATE, REFUSED_CHANNEL }
}
