package com.hermesandroid.bridge.wear

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W30 M0 (Lane 1): JVM-Tests der reinen Zustandsmaschine — Kette leer → PhoneSeen →
 * HelloReply → Disconnected plus Regressions-Fälle (PhoneSeen verschlechtert den
 * bestätigten Zustand nicht). Kein Android im Spiel (deshalb die strikte Trennung
 * von Rules und Manager).
 */
class WearLinkRulesTest {

    @Test
    fun leer_beginnt_bei_disconnected() {
        assertEquals(WearLinkState.Disconnected, WearLinkRules.initial())
    }

    @Test
    fun phone_seen_hebt_disconnected_an() {
        val next = WearLinkRules.reduce(WearLinkState.Disconnected, WearLinkEvent.PhoneSeen)
        assertEquals(WearLinkState.PhoneSeen, next)
    }

    @Test
    fun hello_reply_bestaetigt_phone_seen() {
        val next = WearLinkRules.reduce(WearLinkState.PhoneSeen, WearLinkEvent.HelloReply)
        assertEquals(WearLinkState.HelloReply, next)
    }

    @Test
    fun phone_seen_verschlechtert_bestaetigten_zustand_nicht() {
        // Capability-Callbacks hallen nach: bestätigte Verbindung bleibt bestätigt.
        val next = WearLinkRules.reduce(WearLinkState.HelloReply, WearLinkEvent.PhoneSeen)
        assertEquals(WearLinkState.HelloReply, next)
    }

    @Test
    fun disconnected_setzt_bestaetigten_zustand_zurueck() {
        val next = WearLinkRules.reduce(WearLinkState.HelloReply, WearLinkEvent.Disconnected)
        assertEquals(WearLinkState.Disconnected, next)
    }

    @Test
    fun hello_reply_gilt_aus_jedem_zustand() {
        val next = WearLinkRules.reduce(WearLinkState.Disconnected, WearLinkEvent.HelloReply)
        assertEquals(WearLinkState.HelloReply, next)
    }

    @Test
    fun volle_kette_leer_phone_seen_reply_disconnect() {
        var state: WearLinkState = WearLinkRules.initial()
        assertEquals(WearLinkState.Disconnected, state)
        state = WearLinkRules.reduce(state, WearLinkEvent.PhoneSeen)
        assertEquals(WearLinkState.PhoneSeen, state)
        state = WearLinkRules.reduce(state, WearLinkEvent.HelloReply)
        assertEquals(WearLinkState.HelloReply, state)
        state = WearLinkRules.reduce(state, WearLinkEvent.Disconnected)
        assertEquals(WearLinkState.Disconnected, state)
    }
}
