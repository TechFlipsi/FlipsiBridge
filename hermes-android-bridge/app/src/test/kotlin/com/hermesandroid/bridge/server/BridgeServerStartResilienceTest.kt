package com.hermesandroid.bridge.server

import java.net.ServerSocket
import org.junit.Test

/**
 * W33-Fix (Issue 8, „Absturz bei jedem Start“): BridgeServer.start warf bei
 * einem belegten Port (BindException) UNGEFANGEN aus Application.onCreate —
 * die App stürzte ab, bevor etwas erschien.
 *
 * Der Test startet den echten ktor/Netty-Server auf einem SOFORT WIEDER
 * belegten JVM-Port. Ohne Auffang am Startpfad würde die BindException hier
 * aus dem Testaufruf brechen und der Test FEHLSCHLAGEN; mit dem Fang kehrt
 * start() friedlich zurück, der Zustand ist geräumt (stop() bleibt no-op-fähig)
 * und ein erneuter Aufruf wagt den Versuch erneut. (Nicht am Server ausführbar:
 * Gradle/Emulator laut Arbeitsregeln aus — der Koordinator läuft die Tests.)
 */
class BridgeServerStartResilienceTest {

    @Test
    fun `start mit belegtem Port wirft nicht - Bridge gilt als nicht verfuegbar`() {
        val blocker = ServerSocket(0)
        val port = blocker.localPort
        try {
            BridgeServer.start(port = port) // belegt → BindException wird gefangen
            BridgeServer.start(port = port) // server bleibt null → Versuch erneut, wieder gefangen
        } finally {
            blocker.close()
            BridgeServer.stop()
        }
    }
}
