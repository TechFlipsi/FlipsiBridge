package com.hermesandroid.bridge.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W30 M1 (Lane W): Drill-Gate-Regeln — Debug + Setting == 1 (beide Riegel),
 * Release-NO-Op, Host/Port-Färbung (10.0.2.2:8792 = Brief-Default-SSOT).
 */
class DrillGateRulesTest {

    @Test
    fun `drill nur bei debug und eins-flag`() {
        assertTrue(DrillGateRules.drillEnabled(debug = true, settingValue = 1))
        assertFalse(DrillGateRules.drillEnabled(debug = true, settingValue = 0))
        assertFalse(DrillGateRules.drillEnabled(debug = false, settingValue = 1))
        assertFalse(DrillGateRules.drillEnabled(debug = false, settingValue = 0))
        assertFalse(DrillGateRules.drillEnabled(debug = true, settingValue = 2))
        assertFalse(DrillGateRules.drillEnabled(debug = true, settingValue = -1))
    }

    @Test
    fun `host und port defaults plus overrides`() {
        assertEquals("10.0.2.2", DrillGateRules.resolveHost(null))
        assertEquals("10.0.2.2", DrillGateRules.resolveHost("   "))
        assertEquals("10.0.2.5", DrillGateRules.resolveHost(" 10.0.2.5  "))
        assertEquals(8792, DrillGateRules.resolvePort(0))
        assertEquals(8792, DrillGateRules.resolvePort(-3))
        assertEquals(8792, DrillGateRules.resolvePort(65536))
        assertEquals(8792, DrillGateRules.resolvePort(DrillGateRules.DEFAULT_PORT))
        assertEquals(9999, DrillGateRules.resolvePort(9999))
        assertEquals(1, DrillGateRules.resolvePort(1))
    }

    @Test
    fun `konstanten liegen auf brief-ssot`() {
        assertEquals("wear_drill_tcp", DrillGateRules.SETTING_DRILL)
        assertEquals(8792, DrillGateRules.DEFAULT_PORT)
        assertEquals("10.0.2.2", DrillGateRules.DEFAULT_HOST)
    }
}

/**
 * W30 M1 (Lane W): UX-Zeilen-Ableitung (Spec §5 wörtlich) — Zeile 1 ohne
 * Handy-Session (nie gesehen ODER verbunden-ohne-Snapshot), Zeile 2 bei
 * Transport-Weg NACH einer Session (Mitgelt-Zeile), sonst NONE.
 */
class WearUiRulesTest {

    @Test
    fun `frische oeffnung ohne handy zeigt zeile 1`() {
        assertEquals(WearUiRules.Hint.NO_SESSION, WearUiRules.hint(false, false, false))
    }

    @Test
    fun `verbunden aber ohne snapshot zeigt zeile 1`() {
        assertEquals(WearUiRules.Hint.NO_SESSION, WearUiRules.hint(true, true, false))
    }

    @Test
    fun `transport weg nach session zeigt zeile 2`() {
        assertEquals(WearUiRules.Hint.PHONE_AWAY, WearUiRules.hint(false, true, false))
        assertEquals(WearUiRules.Hint.PHONE_AWAY, WearUiRules.hint(false, true, true))
    }

    @Test
    fun `verbundene session mit snapshot ist zeilenfrei`() {
        assertEquals(WearUiRules.Hint.NONE, WearUiRules.hint(true, true, true))
    }
}

/**
 * W30 M1 (Lane W): Voice-Kanal-Pfad-Regeln — Suffix-Konvention (IDENTISCH zur
 * Handy-Seite) + Defensiv-Fallback suffix-frei (Handshake-FIFO).
 */
class VoiceChannelRulesTest {

    @Test
    fun `kanal-erkennung beider richtungen`() {
        assertTrue(VoiceChannelRules.isVoiceDown("/voice_down"))
        assertTrue(VoiceChannelRules.isVoiceDown("/voice_down/s-1"))
        assertFalse(VoiceChannelRules.isVoiceDown("/voice_up/s-1"))
        assertFalse(VoiceChannelRules.isVoiceDown("/chat_frame"))
        assertFalse(VoiceChannelRules.isVoiceDown(null))
        assertTrue(VoiceChannelRules.isVoiceUp("/voice_up"))
        assertTrue(VoiceChannelRules.isVoiceUp("/voice_up/c-1"))
        assertFalse(VoiceChannelRules.isVoiceUp("/voice_down/c-1"))
    }

    @Test
    fun `suffix wird extrahiert nur bei vorhandenem id`() {
        assertEquals("s-1", VoiceChannelRules.fileIdFromPathSuffix("/voice_down/s-1"))
        assertNull(VoiceChannelRules.fileIdFromPathSuffix("/voice_down"))
        assertNull(VoiceChannelRules.fileIdFromPathSuffix("/voice_down/"))
        assertNull(VoiceChannelRules.fileIdFromPathSuffix("/wear_sync/frame"))
        assertNull(VoiceChannelRules.fileIdFromPathSuffix(null))
    }

    @Test
    fun `up-pfad traegt das suffix`() {
        assertEquals("/voice_up/c-7", VoiceChannelRules.channelUpPath("c-7"))
        assertEquals("/voice_up", VoiceChannelRules.CHANNEL_VOICE_UP)
        assertEquals("/voice_down", VoiceChannelRules.CHANNEL_VOICE_DOWN)
    }

    private fun assertNull(actual: Any?) = org.junit.Assert.assertNull(actual)
}
