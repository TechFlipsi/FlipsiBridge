package com.hermesandroid.bridge.wear

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster-Hammer) — Vault-Verband:
 * [WearPairingFileVault.savePairConfig] schreibt das PAAR relay_url ⊔
 * pairing_code über ZWEI Dateien. Der gms-Bein-Faden (cfg-Empfang je
 * onPairConfig) schreibt, der Relay-Loop-Faden (freshPlan je Retry-Runde) und
 * der Brücken-Faden (beginConnectWave) lesen das PAAR. Ohne EINEN Monitor las
 * der Reader ein GERISSENES Paar (URL-Welle i + Code-Welle i-1) und baute den
 * Retry-Plan gegen das halb-rotierte Paar.
 *
 * Hammer: Writer-Faden rotiert (url-i, code-i) × 200 — Save #0 VOR dem Tor
 * (der Reader sieht NIE leere-Paar-Welt, seine Bilanz ist ehrlich zählbar);
 * Save-Welle 1..199 läuft ÜBERLAPPEND gegen die 200 Lese-Züge (Lese-Rhythmus
 * hält die Überlappung offen, sonst überholte der Reader die Datei-Welt und
 * sah nur das Endstand-Paar). JE der 200 Lese-Beobachtungen ist ein GANZES
 * Paar (Index-Match url-i ↔ code-i); AtomicInteger-Bilanz: 200 Lese-Züge
 * ganz-Beobachtet, 0 Torn, keine Exception. (Vor dem Verband wäre die
 * Gerissen-Beobachtung ein echtes Race-Fenster zwischen den writeText-Zügen.)
 */
class WearPairingVaultFadenVerbandTest {

    @Test
    fun `vault-paar über zwei fäden — jede beobachtung ganz, kein torn-pair`() {
        val vault = WearPairingFileVault(Context())
        val rounds = 200
        val tornSeen = AtomicInteger(0)
        val readsOk = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val gate = CountDownLatch(2)

        // Save #0 VOR dem Tor: der Reader zählt ehrlich (nie leere-Paar-Welt),
        // die Rotation 1..199 bleibt das überlappende Race-Fenster.
        vault.savePairConfig("https://rel-0", "code-0")

        fun urlIndexOf(url: String?): Int? = url?.removePrefix("https://rel-")?.toIntOrNull()

        val writer = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 1 until rounds) {
                try {
                    vault.savePairConfig("https://rel-$i", "code-$i")
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        val reader = Thread {
            gate.countDown()
            runCatching { gate.await() }.onFailure { failures.incrementAndGet(); return@Thread }
            for (i in 0 until rounds) {
                try {
                    // Lese-Rhythmus: ohne diese Pausen überholte der Reader die
                    // Save-Welle komplett (200 Datei-lesen schlagen 200 Datei-
                    // schreiben+rename bei weitem) — das Fenster müsste zu.
                    if (i % 4 == 0) Thread.sleep(2)
                    // W31-R4: das PAAR als EIN Lese-Zug (exakt der API-Zug der
                    // Engine/freshPlan-Aufrufer — der Verband-Test-Norm).
                    val (url, code) = vault.savedPairConfig()
                    val u = urlIndexOf(url)
                    val codeIdx = code?.removePrefix("code-")?.toIntOrNull()
                    // Torn-Pair-Bruch: URL-Index ≠ Code-Index (halb-rotiert).
                    if (u == null || codeIdx == null || u != codeIdx) {
                        tornSeen.incrementAndGet()
                    } else {
                        readsOk.incrementAndGet()
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                }
            }
        }
        writer.start()
        reader.start()
        writer.join(30_000)
        reader.join(30_000)
        assertEquals("Hammer-Fäden ohne Exception", 0, failures.get().toLong())
        assertEquals("KEINE gerissene Paar-Beobachtung (EIN Monitor über das PAAR)",
            0, tornSeen.get().toLong())
        assertEquals("AtomicInteger-Bilanz: JEDE der 200 Lese-Beobachtungen GANZ",
            rounds.toLong(), readsOk.get().toLong())

        // Settle: der letzte Writer-Stand ist ganz lesbar (Rotation zu Ende).
        assertEquals("199", vault.savedPairingCodeB64()?.removePrefix("code-"))
        assertEquals("https://rel-199", vault.savedRelayUrl())
    }
}
