package com.hermesandroid.bridge.core

/**
 * W30 M2 S3 (Lane M2-K): Cron-Payload-Typen — aus ui/dashboard/DashboardRules
 * nach :core geschert (Design-SSOT docs/w30-m2-core-extraction-design.md §2/§5
 * S3, Risiko §7.2/§7.3): die 3 Cron-Regel-Dateien (CronStatusRules,
 * CronRemoveRules, CronPauseResumeRules) wandern mit S4 nach :core und dürfen
 * KEINE App-Imports tragen — DashboardRules bleibt :app (Compose-Immutable,
 * R-Imports: Label-Zweig). Die Typen bleiben Field-/Name-identisch; OHNE
 * Compose-Annotation und OHNE R (keine Label-Logik angeschert).
 * DashboardRules (:app) importiert die Typen zurück (Import-Flip) — Bestand-
 * Nutzer (`DashboardRules.cronSortedRows`, `cronJobView`, `cronJobState`) sind
 * unverändert; die Payload-Referenzen der Call-Sites werden je Datei
 * umgebogen (Call-Site-Gate der Bauwelle).
 *
 * Sichtbarer Job-Zustand (Protokoll-Werte des cron.status-Frames) + Cap:
 */

/**
 * W29-G2 (SUB-G, Jäger-Fund 2): App-Zeilen-Cap der Cron-Liste —
 * PARITÄT zum Adapter-Frame-Cap (_CRON_STATUS_JOBS_MAX = 32,
 * contrib/hermes-chat-plugin/adapter.py). Vorher stand hier 16: der
 * Adapter sendete 32 Zeilen, die App SPEICHERTE alle 32, zeigte aber nur
 * 16 — die Zeilen 17..32 verschwanden STILL ohne jobs_truncated-Hinweis
 * (der Live-Store hielt 24 Jobs: 8 waren unsichtbar und nicht steuerbar).
 * EINE Konstante für Karte UND CronScreen-Gruppen (die Zähler-Konsistenz
 * hängt an ihr, s. DashboardRules.cronVisibleCount).
 */
const val CRON_ROW_CAP = 32

/** Sichtbarer Job-Zustand (Protokoll-Werte des cron.status-Frames). */
enum class CronJobState { RUNNING, PLANNED, PAUSED }

/**
 * EIN geplanter/laufender Gateway-Cron-Job (aus dem cron.status-Payload,
 * das RelayClient parst — Wiring-Bedarf notiert). nextAtMs NUR bei
 * [CronJobState.PLANNED] gesetzt (running/paused tragen keinen Termin —
 * kein erfundener „demnächst“-Fake).
 *
 * W23-11-App (TEIL 2, Frame-Verbriefung): cronId = das cron_id-Feld der
 * Jobs-Zeile aus dem cron.status-Frame (Adapter-Lane,
 * Lane-Brief TEIL 2) — PRIMARY-Zielkennung des
 * cron.remove-Rückkanals. null = Frame ohne Verbriefung (Alt-Stand) —
 * die Zeile bleibt Sicht, wird aber NICHT löschbar (fail-soft: die UI
 * verbirgt das Lösch-Element statt still zu senden). Dashboard-Karte
 * bleibt unverändert (Default null, KEINE Verhaltens-Änderung).
 */
data class CronJobItem(
    val name: String,
    val state: CronJobState,
    val nextAtMs: Long? = null,
    val cronId: String? = null,
)
