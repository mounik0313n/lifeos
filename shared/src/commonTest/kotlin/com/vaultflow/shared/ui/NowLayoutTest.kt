package com.vaultflow.shared.ui

import com.vaultflow.shared.guide.GuideAction
import com.vaultflow.shared.guide.GuideButton
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.GuideService
import com.vaultflow.shared.guide.GuideUiState
import com.vaultflow.shared.guide.OverloadIssue
import com.vaultflow.shared.guide.OverloadReport
import com.vaultflow.shared.model.CapSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Calm Now (owner 2026-12-26): one primary card, ≤ 4 strip pills, at most one banner; the rest is on Today. */
class NowLayoutTest {
    private val t0 = 1_766_640_000_000L

    private fun item(i: Int) = ItemUiModel("it$i", "task", "Synthetic task $i", "", null, t0, listOf(CapSource.USER))

    private val items = (1..9).map(::item)

    private fun action(key: String) = GuideAction(key, GuideKind.TASK, "Do $key", "because $key", 10, itemId = key, buttons = listOf(GuideButton.START, GuideButton.DONE))

    private val busyGuide = GuideUiState(
        primary = action("p"),
        alternatives = listOf(action("a1"), action("a2")),
        overload = OverloadReport(plannedMin = 600, freeMin = 300, issues = listOf(OverloadIssue("over", "Too much")), moveToTomorrow = emptyList()),
        closeDay = GuideService.CloseDay(leftovers = emptyList(), tomorrowTop = emptyList(), pinned = emptySet(), doneToday = 2),
        cards = listOf(GuideService.RoutineCardRow("c1", "morning", "Good morning", "Three things today")),
        message = "Moved to tomorrow",
        undoSagaId = "saga-1",
    )

    private val pack = MorningPackUiModel(day = "2026-12-25", kind = "full", builtAt = t0, entries = emptyList())

    private fun plan(n: Int) = PlanUiState(
        blocks = (0 until n).map { PlanBlockUiModel("b$it", null, "Block $it", t0 + it * 3_600_000L, t0 + (it + 1) * 3_600_000L, locked = false) },
        fixedEvents = listOf(FixedEventUiModel("f1", "Standup", t0 + 30 * 60_000L, t0 + 45 * 60_000L)),
    )

    @Test
    fun guideStateKeepsOnePrimaryAndMovesEverythingElseToToday() {
        val s = VaultFlowUiState(nowItems = items, guide = busyGuide, morningPack = pack, nowMoreCount = 3, plan = plan(6))
        val l = NowLayout.of(s)
        assertEquals(NowPrimary.GUIDE, l.primary)
        assertNull(l.hero, "no hero card next to the guide card")
        assertEquals(NowBanner.GUIDE_MESSAGE, l.banner)
        val t = l.today
        assertEquals(listOf("a1", "a2"), t.alternatives.map { it.key })
        assertNotNull(t.overload)
        assertNotNull(t.closeDay)
        assertEquals(1, t.cards.size)
        assertEquals(NOW_NEXT_MAX, t.upNext.size)
        assertEquals(items.size, t.upNextTotal)
        assertEquals(3 + items.size - NOW_NEXT_MAX, t.moreInInbox)
        assertEquals(pack, t.pack)
        // alternatives 2 + overload 1 + close day 1 + cards 1 + up next 5 + pack 1
        assertEquals(11, l.moreCount)
        assertTrue(!l.empty)
    }

    @Test
    fun withoutGuideTheHeroIsTheOnlyPrimaryAndNotRepeatedInUpNext() {
        val s = VaultFlowUiState(nowItems = items, morningPack = pack, plan = plan(2))
        val l = NowLayout.of(s)
        assertEquals(NowPrimary.HERO, l.primary)
        assertEquals("it1", l.hero?.id)
        assertTrue(l.today.upNext.none { it.id == "it1" })
        assertTrue(l.today.alternatives.isEmpty())
        assertEquals(NOW_NEXT_MAX + 1, l.moreCount)
    }

    @Test
    fun atMostOneBannerDangerFirst() {
        val s = VaultFlowUiState(goals = GoalsUiState(message = "Could not save"), guide = busyGuide)
        assertEquals(NowBanner.GOALS_DANGER, NowLayout.of(s).banner)
        assertNull(NowLayout.of(VaultFlowUiState()).banner)
    }

    @Test
    fun emptyDayHidesTheMoreRowAndShowsTheEmptyState() {
        val l = NowLayout.of(VaultFlowUiState())
        assertEquals(NowPrimary.NONE, l.primary)
        assertTrue(l.empty)
        assertEquals(0, l.moreCount)
    }

    @Test
    fun stripShowsAtMostFourUpcomingPills() {
        assertEquals(4, NOW_STRIP_MAX)
        assertEquals(NOW_STRIP_MAX, NowLayout.of(VaultFlowUiState()).stripMax)
        assertEquals(4, todayStripRows(plan(6), nowMs = null).size)
        // Past blocks drop out; order is by start (the 08:30 fixed event sits between block 0 and block 1).
        val rows = todayStripRows(plan(6), nowMs = t0 + 3_600_000L + 1)
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.second > t0 + 3_600_000L })
        assertEquals(2, todayStripRows(plan(6), nowMs = t0 + 4 * 3_600_000L + 1).size)
    }
}
