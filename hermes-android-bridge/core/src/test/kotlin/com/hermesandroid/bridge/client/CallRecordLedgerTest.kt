package com.hermesandroid.bridge.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W34 (Issue 9): Der Eintrag eines Anrufs im Verlauf entsteht am Anruf-Ende —
 * einmal je Anruf, auch wenn das Ende mehrfach ankommt.
 */
class CallRecordLedgerTest {

    @Test
    fun erster_antrag_verzeichnet_den_anruf() {
        assertTrue(CallRecordLedger().neu("call-1"))
    }

    @Test
    fun dasselbe_ende_kommt_nicht_zweimal_in_den_verlauf() {
        val ledger = CallRecordLedger()
        assertTrue(ledger.neu("call-1"))
        assertFalse(ledger.neu("call-1"))
        assertTrue(ledger.neu("call-2"))
    }

    @Test
    fun merkliste_vergisst_den_aeltesten_eintrag_hinter_der_grenze() {
        val ledger = CallRecordLedger(cap = 2)
        assertTrue(ledger.neu("call-1"))
        assertTrue(ledger.neu("call-2"))
        assertTrue(ledger.neu("call-3"))
        // „call-1“ ist hinausgefallen; ein nochmaliges Ende wäre ein neuer
        // Eintrag (die Merkliste ist kurz — sie hält nur die letzten Anrufe).
        assertTrue(ledger.neu("call-1"))
        assertFalse(ledger.neu("call-3"))
    }
}
