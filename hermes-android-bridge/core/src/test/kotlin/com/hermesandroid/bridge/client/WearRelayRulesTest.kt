package com.hermesandroid.bridge.client

/**
 * W30 M2-L2: Tests der Regelschicht des Uhren-Relay-Beins (S1) — URL-Bau
 * (Handy-Parität), Bearer-Dekodierung, Backoff-Kurve (TcpClientTransport-
 * 69597a5-Muster), Spool-Cap-Verband, Plan/Identity-Gefüge.
 */
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearRelayRulesTest {

    // ── URL-Bau ─────────────────────────────────────────────────────────────

    @Test
    fun `https-basis baut wss-und-https-links ohne port-anbau`() {
        val links = WearRelayUrlRules.build("https://relay.example.com")
        assertEquals("wss://relay.example.com/ws", links!!.wsUrl)
        assertEquals("https://relay.example.com", links.httpBase)
    }

    @Test
    fun `http-basis mit port behaelt port und baut ws`() {
        val links = WearRelayUrlRules.build("http://10.0.2.2:8791")
        assertEquals("ws://10.0.2.2:8791/ws", links!!.wsUrl)
        assertEquals("http://10.0.2.2:8791", links.httpBase)
    }

    @Test
    fun `plaintext-ohne-port bekommt default-port (handy-paritaet)`() {
        val links = WearRelayUrlRules.build("http://relay.lan")
        assertEquals("ws://relay.lan:8766/ws", links!!.wsUrl)
    }

    @Test
    fun `wss-ohne-port bekommt keinen port-anbau (v0-dot-12-dot-3-verband)`() {
        val links = WearRelayUrlRules.build("wss://relay.example.com")
        assertEquals("wss://relay.example.com/ws", links!!.wsUrl)
        assertEquals("https://relay.example.com", links.httpBase)
    }

    @Test
    fun `unbrauchbare formen sind fail-closed (null)`() {
        assertNull("leer", WearRelayUrlRules.build("  "))
        assertNull("kein scheme", WearRelayUrlRules.build("relay.example.com:8791"))
        assertNull("pfad drin", WearRelayUrlRules.build("http://relay.example.com:8791/x"))
    }

    @Test
    fun `route verlangt pfad-mit-slash`() {
        val links = WearRelayUrlRules.build("http://10.0.2.2:8791")!!
        assertEquals("http://10.0.2.2:8791/key_publish", WearRelayUrlRules.route(links, "/key_publish"))
        assertNull(WearRelayUrlRules.route(links, "key_publish"))
    }

    // ── Bearer ──────────────────────────────────────────────────────────────

    @Test
    fun `b64-code dekodiert zum roh-bearer (drill-form)`() {
        val codeB64 = java.util.Base64.getEncoder().encodeToString("W30M2LWATCH1".toByteArray())
        assertEquals("W30M2LWATCH1", WearRelayCodeRules.bearerFrom(codeB64))
    }

    @Test
    fun `kaputter b64-code ist fail-closed (null statt rate-sturm)`() {
        assertNull(WearRelayCodeRules.bearerFrom("!!!nicht-base64!!!"))
        assertNull(WearRelayCodeRules.bearerFrom(""))
    }

    // ── Backoff-Kurve ───────────────────────────────────────────────────────

    @Test
    fun `backoff-kurve exakt wie tcpclienttransport-69597a5`() {
        assertEquals(300L, WearRelayBackoff.backoffMs(0))
        assertEquals(600L, WearRelayBackoff.backoffMs(1))
        assertEquals(1200L, WearRelayBackoff.backoffMs(2))
        assertEquals(2400L, WearRelayBackoff.backoffMs(3))
        assertEquals(5000L, WearRelayBackoff.backoffMs(4))
        assertEquals(5000L, WearRelayBackoff.backoffMs(9))
        assertEquals("unter 0 geklemmt", 300L, WearRelayBackoff.backoffMs(-3))
        assertEquals("ueber deckel geklemmt", 5000L, WearRelayBackoff.backoffMs(99))
    }

    // ── Spool fail-soft ─────────────────────────────────────────────────────

    @Test
    fun `spool unter cap haelt reihenfolge ohne verlust`() {
        var st = WearRelaySpoolRules.State(emptyList(), 0)
        for (i in 1..WearRelaySpoolRules.SPOOL_CAP) {
            st = WearRelaySpoolRules.append(st.pending, "w-$i", "t-$i", st.droppedTotal)
        }
        assertEquals(WearRelaySpoolRules.SPOOL_CAP, st.pending.size)
        assertEquals("'w-1' zuerst (FIFO)", "w-1", st.pending.first().first)
        assertEquals(0, st.droppedTotal)
    }

    @Test
    fun `spool ueber cap wirft aeltesten und zaehlt ehrlich`() {
        var st = WearRelaySpoolRules.State(emptyList(), 0)
        for (i in 1..WearRelaySpoolRules.SPOOL_CAP + 2) {
            st = WearRelaySpoolRules.append(st.pending, "w-$i", "t-$i", st.droppedTotal)
        }
        assertEquals(WearRelaySpoolRules.SPOOL_CAP, st.pending.size)
        assertEquals("aelteste 2 weg, neueste drin", "w-${WearRelaySpoolRules.SPOOL_CAP + 2}", st.pending.last().first)
        assertEquals("w-3", st.pending.first().first)
        assertEquals(2, st.droppedTotal)
    }

    // ── Plan/Identity-Gefüge ────────────────────────────────────────────────

    @Test
    fun `plan traegt exakt das connectplan-feldbild (pubs-only)`() {
        val plan = WearRelayPlan(
            deviceId = "watch-uuid-1",
            relayUrl = "http://10.0.2.2:8791",
            pairingCodeB64 = "dzMwbTJsd2F0Y2gx",
            idPubHex = "aa".repeat(32),
            spkPubHex = "bb".repeat(32),
        )
        assertEquals("watch-uuid-1", plan.deviceId)
        assertTrue(plan.idPubHex.length == 64)
        assertFalse(plan.pairingCodeB64.endsWith("="))
        // Private Keys sind bewusst KEIN Plan-Feld (Pubs-only-Verband §9):
        for (field in plan.javaClass.declaredFields.map { it.name }) {
            assertFalse("kein Priv-Feld im Plan: $field", field.lowercase().contains("priv"))
        }
    }

    @Test
    fun `identity-paritaet ueber byte-felder`() {
        val a = WearRelayIdentity(ByteArray(4) { 1 }, "aa", ByteArray(4) { 2 }, "bb")
        val b = WearRelayIdentity(ByteArray(4) { 1 }, "aa", ByteArray(4) { 2 }, "bb")
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
