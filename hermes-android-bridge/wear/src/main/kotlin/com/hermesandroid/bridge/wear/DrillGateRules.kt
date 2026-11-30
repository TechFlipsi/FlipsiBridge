package com.hermesandroid.bridge.wear

/**
 * W30 M1 (Lane W): reine Drill-Aktivierungs-Regeln (Brief: Drill, Debug-only).
 *
 * Aktivierung: BuildConfig.DEBUG && Settings.Global „wear_drill_tcp“ == 1 —
 * die Drill-Lanes (D/D2) legen dasselbe Setting auf Uhr- UND Handy-Emulator
 * („drill_gates“), die Apps lesen es ab der Welle-3-Installation. Release ist
 * ein NO-OP: die Fabrik wählt DataLayer, [drillEnabled] kann dort nur false
 * werden.
 *
 * Ziel-Kette (KDoc-Pflicht): 10.0.2.2 = Loopback der HOSTS aus Uhremulator-
 * Sicht; über `adb -s emulator-5556 forward tcp:8792 tcp:8792` landet der
 * Drill-Socket am Handy (127.0.0.1:8792 — TcpServerTransport, Lane P). Es
 * entsteht KEINE NSC-Berührung (Raw-Socket, binärer Frame-Strom statt
 * HTTP/TLS — Cleartext-Konfig der Handy-NSC bleibt unberührt).
 *
 * Host/Port: Brief-Pflicht 10.0.2.2:8792 als Default; Überschreibung via
 * Settings.Global ([SETTING_HOST]/[SETTING_PORT]) — gleiche Mechanik wie die
 * Drill-Gate-Aktivierung, für Drill-Varianten ohne Skript-Änderung.
 */
object DrillGateRules {

    /** Settings.Global-Schalter der Drill-Lanes (0/1). */
    const val SETTING_DRILL = "wear_drill_tcp"

    /** Optionales Überschreib-Setting für den Drill-Ziel-Host. */
    const val SETTING_HOST = "wear_drill_tcp_host"

    /** Optionales Überschreib-Setting für den Drill-Ziel-Port. */
    const val SETTING_PORT = "wear_drill_tcp_port"

    /** Brief-Default: 10.0.2.2 (= Host-Loopback aus Uhremulator-Sicht). */
    const val DEFAULT_HOST = "10.0.2.2"

    /** Brief-Default: 8792 (Drill-Port-SSOT, Lane D-Report). */
    const val DEFAULT_PORT = 8792

    /**
     * Gate-Regel: Drill nur im Debug-Build UND mit aktivem Setting
     * (exakt == 1; je zwei Drill-Lanes legen denselben Wert — jede andere
     * Zahl bleibt aus, kein Truthiness-Fall).
     */
    fun drillEnabled(debug: Boolean, settingValue: Int): Boolean =
        debug && settingValue == 1

    /** Host-Spiegel: blank/null → [DEFAULT_HOST], sonst der gemeldete Wert (trim). */
    fun resolveHost(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_HOST

    /** Port-Spiegel: außerhalb 1..65535 → [DEFAULT_PORT]. */
    fun resolvePort(raw: Int): Int =
        if (raw in 1..65535) raw else DEFAULT_PORT
}
