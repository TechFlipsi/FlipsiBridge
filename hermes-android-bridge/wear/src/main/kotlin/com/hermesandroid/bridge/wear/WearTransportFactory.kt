package com.hermesandroid.bridge.wear

import android.content.Context
import android.provider.Settings
import com.hermesandroid.bridge.wearcontract.WearTransport

/**
 * W30 M1 (Lane W): Transport-Auswahl der Uhr (Brief Punkt 1/5) —
 * BuildConfig.DEBUG && Settings.Global „wear_drill_tcp“ == 1 →
 * [TcpClientTransport] (10.0.2.2:8792-Default, Host/Port per Settings.Global
 * überschreibbar); sonst [DataLayerTransportWatch]. Release ist ein NO-OP des
 * Drills ([DrillGateRules.drillEnabled] kann dort nicht true werden — der
 * TCP-Transport wird dort niemals gebaut).
 */
object WearTransportFactory {

    /** Fabrik-Ergebnis: Transport + Drill-Flag (für die Drill-Hinweis-Zeile). */
    data class Picked(
        val transport: WearTransport,
        val drill: Boolean,
    )

    /**
     * Transport wählen. [debug] = BuildConfig.DEBUG am Aufrufer (die Regel
     * selbst bleibt JUnit-testbar wie [DrillGateRules]); Settings.Global-
     * Lese-Fehler → Default (Drill aus — ehrlicher Fail-soft).
     */
    fun pick(context: Context, debug: Boolean): Picked {
        val setting = runCatching {
            Settings.Global.getInt(context.contentResolver, DrillGateRules.SETTING_DRILL, 0)
        }.getOrDefault(0)
        if (DrillGateRules.drillEnabled(debug, setting)) {
            val host = runCatching {
                Settings.Global.getString(context.contentResolver, DrillGateRules.SETTING_HOST)
            }.getOrNull()
            val port = runCatching {
                Settings.Global.getInt(
                    context.contentResolver,
                    DrillGateRules.SETTING_PORT,
                    DrillGateRules.DEFAULT_PORT,
                )
            }.getOrDefault(DrillGateRules.DEFAULT_PORT)
            return Picked(
                TcpClientTransport(DrillGateRules.resolveHost(host), DrillGateRules.resolvePort(port)),
                drill = true,
            )
        }
        return Picked(DataLayerTransportWatch(context), drill = false)
    }
}
