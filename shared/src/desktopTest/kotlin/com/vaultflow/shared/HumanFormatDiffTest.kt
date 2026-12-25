package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.ui.HumanFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** UI polish: approval diff labels / human times, and the persisted Desk theme setting. Synthetic data only. */
class HumanFormatDiffTest {
    @Test
    fun diffLineLabelsFieldsAndHumanisesTimes() {
        val scheduled = HumanFormat.diffLine("scheduled_at: 2026-12-29T11:30 IST", nowMs = null)
        assertTrue(scheduled.startsWith("Scheduled: "), scheduled)
        assertTrue(scheduled.contains("11:30"), scheduled)
        assertFalse(scheduled.contains("2026-12-29"), scheduled)
        assertEquals("Title: Pay rent", HumanFormat.diffLine("title: Pay rent", nowMs = null))
        assertEquals("Priority: 2", HumanFormat.diffLine("priority: 2", nowMs = null))
        assertEquals("(no reminder)", HumanFormat.diffLine("(no reminder)", nowMs = null))
        assertEquals("custom_key: x", HumanFormat.diffLine("custom_key: x", nowMs = null))
    }

    @Test
    fun deskThemeIsValidatedAndRoundTrips() {
        val ok = DeskSettingsCodec.decode(DeskSettingsCodec.encode(DeskSettings(theme = "dark")))
        assertEquals("dark", ok.settings.theme)
        assertTrue(ok.errors.isEmpty())
        val bad = DeskSettingsCodec.validate(DeskSettings(theme = "neon"))
        assertEquals(DeskSettingsCodec.THEME_DEFAULT, bad.settings.theme)
        assertTrue(bad.errors.any { it.startsWith("theme") })
    }
}
