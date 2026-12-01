package com.hermesandroid.bridge.client

import com.hermesandroid.bridge.R

/**
 * W30 M2 S4 (Lane M2-K, 4. Ausnahme [K1]): Label-Logik des AgentDoneNotify-
 * Verbands — bleibt :app nach Design-SSOT docs/w30-m2-core-extraction-design.md
 * (§1.2: AgentDoneNotifyRules trägt R.string des Cron-Sub-Status-Verbands;
 * Blind-Umzug bricht den :core-JVM-Compile — kein Android-R im Pure-JVM-Modul).
 * Der Parser-Verband AgentDoneNotifyRules selbst wanderte nach :core
 * (client/AgentDoneNotifyRules.kt); diese SAME-PACKAGE-Extension hält die
 * Objekt-API am Call-Site-Stand: RelayClient.kt (Zeile 5049) schreibt
 * unverändert `AgentDoneNotifyRules.statusRes(raw)` — die Extension löst ohne
 * Import auf (gleiche Package-Linie com.hermesandroid.bridge.client).
 *
 * Status-Wort der Sub-Stufen — Protokoll-Strings des Vertrags in
 * Ressourcen (×3); Unbekanntes/Leeres → null (die Stufe bleibt ehrlich
 * als Roh-Wert der Stufe stehen statt erfundener Übersetzung).
 */
fun AgentDoneNotifyRules.statusRes(childStatus: String?): Int? =
    when (childStatus?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "completed" -> R.string.cron_sub_status_completed
        "interrupted" -> R.string.cron_sub_status_interrupted
        "failed" -> R.string.cron_sub_status_failed
        else -> null
    }
