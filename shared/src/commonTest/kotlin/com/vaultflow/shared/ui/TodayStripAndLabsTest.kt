package com.vaultflow.shared.ui

import com.vaultflow.shared.ui.widget.MedsLine
import com.vaultflow.shared.ui.widget.WaterLine
import com.vaultflow.shared.ui.widget.WidgetSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Desk Today strip copy, Settings → Labs filter and the plan-draft heading fix (pure). */
class TodayStripAndLabsTest {
    private fun snap(meds: MedsLine? = null, water: WaterLine? = null, focus: Int? = null) = WidgetSnapshot(
        next = null, doneToday = 2, totalToday = 5, nextBlock = null, freeMinutesLeft = 150, agenda = emptyList(),
        dateLabel = "Sat 26 Dec", headline = "Free until 14:00", headlineDetail = "then Gym", meds = meds, water = water, focusMin = focus,
    )

    @Test
    fun todayStripHasFourCalmCards() {
        val cards = todayCards(snap(MedsLine("m", 1L, "Due 08:00", 0, 2, late = true), WaterLine(4, 8), focus = 95))
        assertEquals(listOf("Plan", "Next", "Meds · water", "Focus"), cards.map { it.label })
        assertEquals("2/5 done", cards[0].value)
        assertEquals("2h 30m free", cards[0].caption)
        assertEquals("Free until 14:00" to "then Gym", cards[1].value to cards[1].caption)
        assertEquals("Due 08:00", cards[2].value)
        assertTrue(cards[2].alert, "a late dose is the only status colour")
        assertEquals("Water 4/8 glasses", cards[2].caption)
        assertEquals("1h 35m", cards[3].value)
        val empty = todayCards(snap(water = WaterLine(1, null)).copy(totalToday = 0))
        assertEquals("Nothing yet", empty[0].value)
        assertEquals("No meds", empty[2].value)
        assertEquals("Water 1 glass", empty[2].caption)
        assertEquals("–", empty[3].value)
    }

    @Test
    fun labsHidesOnlyTheEarlyExtras() {
        for (id in listOf("desk_mcp", "desk-connectors", "desk-scripts")) {
            assertFalse(Labs.visible(id, labsOn = false), id)
            assertTrue(Labs.visible(id, labsOn = true), id)
        }
        for (id in listOf(VaultFlowTab.NOW.name, "desk-sync", SETTINGS_ID, "desk-life", SKILLS_DESTINATION_ID)) assertTrue(Labs.visible(id, labsOn = false), id)
    }

    @Test
    fun planDraftHeadingDropsARepeatedDay() {
        assertEquals("Tomorrow", planDraftHeading("tomorrow", "tomorrow"))
        assertEquals("Tomorrow", planDraftHeading("tomorrow", "day"))
        assertEquals("Today", planDraftHeading("today", "day"))
        assertEquals("Tomorrow · Morning", planDraftHeading("tomorrow", "morning"))
        assertEquals("Mon 28 Dec · Evening", planDraftHeading("Mon 28 Dec", "evening"))
    }
}
