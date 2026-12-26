package com.vaultflow.shared.ui

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Home bento pure helpers (synthetic data): greeting by IST hour, habit week + streak, top tasks, rows. */
class NowHomeTest {
    private val day = LocalDate(2026, 12, 25) // a Friday
    private fun at(h: Int, m: Int = 0, d: LocalDate = day) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    @Test
    fun greetingFollowsTheIstHour() {
        assertEquals(S.HOME_GOOD_MORNING, NowHome.greetingKey(at(4)))
        assertEquals(S.HOME_GOOD_MORNING, NowHome.greetingKey(at(11, 59)))
        assertEquals(S.HOME_GOOD_AFTERNOON, NowHome.greetingKey(at(12)))
        assertEquals(S.HOME_GOOD_AFTERNOON, NowHome.greetingKey(at(16, 59)))
        assertEquals(S.HOME_GOOD_EVENING, NowHome.greetingKey(at(17)))
        assertEquals(S.HOME_GOOD_EVENING, NowHome.greetingKey(at(2)))
        assertEquals("Good afternoon, Asha", NowHome.greeting(at(14), "Asha Rao", UiLang.EN))
        assertEquals("Good afternoon", NowHome.greeting(at(14), "", UiLang.EN))
        assertEquals("Good afternoon", NowHome.greeting(at(14), "Bartholomewsky", UiLang.EN, compact = true), "phone drops a long name")
        assertEquals("Welcome back", NowHome.greeting(null, "Asha", UiLang.EN).substringBefore(','))
    }

    @Test
    fun weekCellsAndStreakForTheHabitsCard() {
        val done = setOf(LocalDate(2026, 12, 21), LocalDate(2026, 12, 23), LocalDate(2026, 12, 25))
        val cells = HabitSchedule.weekCells("mon,wed,fri", done, day)
        assertEquals(7, cells.size)
        assertEquals(LocalDate(2026, 12, 21), cells.first().date, "week starts Monday")
        assertEquals(listOf(true, false, true, false, true, false, false), cells.map { it.scheduled })
        assertEquals(listOf(true, false, true, false, true, false, false), cells.map { it.done })
        assertTrue(cells[4].today && !cells[4].future && cells[5].future)
        assertEquals(3, HabitSchedule.streak("mon,wed,fri", done, day))
        // Today scheduled but not done yet: the streak still counts from the previous scheduled day.
        assertEquals(2, HabitSchedule.streak("mon,wed,fri", done - LocalDate(2026, 12, 25), day))
        val habits = listOf(
            HabitUiModel("a", "A", "sun", "", 10, false, false, false, 7),
            HabitUiModel("b", "B", "daily", "", 10, false, true, false, 4),
            HabitUiModel("c", "C", "daily", "", 10, true, true, false, 40),
        )
        assertEquals(listOf("b", "a"), NowHome.habits(habits).map { it.id }, "today's first, archived dropped")
        assertEquals(7, NowHome.bestStreak(NowHome.habits(habits)))
        assertEquals(4, NowHome.weekdayIndex(at(9)))
    }

    private fun item(id: String, kind: String = "task", status: String = "open") =
        ItemUiModel(id, kind, "Synthetic $id", "", null, at(8), listOf(CapSource.USER), status = status)

    @Test
    fun topTasksKeepRankOrderWithoutDoneNotesOrTheNextCard() {
        val ranked = listOf(item("hero"), item("t1"), item("n1", kind = "note"), item("d1", status = "done"), item("t2"), item("t3"), item("t4"), item("t5"))
        assertEquals(listOf("t1", "t2", "t3", "t4"), NowHome.topTasks(ranked, excludeId = "hero").map { it.id })
        assertEquals(listOf("hero", "t1", "t2", "t3"), NowHome.topTasks(ranked, excludeId = null).map { it.id })
    }

    @Test
    fun scheduleSummaryAndNextUp() {
        val plan = PlanUiState(
            blocks = listOf(
                PlanBlockUiModel("b1", "i1", "Deep work", at(9), at(11), false, status = "done"),
                PlanBlockUiModel("b2", "i2", "Write report", at(13), at(14), false, status = "started"),
                PlanBlockUiModel("b3", null, "Read", at(18), at(18, 30), false, kind = "habit"),
            ),
            fixedEvents = listOf(FixedEventUiModel("f1", "Client call", at(16), at(16, 30))),
        )
        val now = at(13, 35)
        val rows = NowHome.schedule(plan, now)
        assertEquals(listOf("b1", "b2", "f1", "b3"), rows.map { it.id })
        assertEquals(listOf(false, true, false, false), rows.map { it.isNow })
        val next = NowHome.nextUp(rows, now)
        assertEquals("Client call", next?.title)
        assertEquals(145, next?.minutesAway)
        assertEquals("1 of 3 done · next: Client call 4:00 PM", NowHome.daySummary(plan, now, UiLang.EN))
        assertNull(NowHome.daySummary(PlanUiState(), now, UiLang.EN))
        assertEquals(listOf("b2", "f1", "b3"), NowHome.scheduleWindow(rows, now, max = 3).map { it.id })
        assertEquals(listOf("b1", "b2", "f1", "b3"), NowHome.scheduleWindow(rows, at(23), max = 5).map { it.id }, "late: the last rows stay visible")
        assertEquals("in 2h 25m", NowHome.inLabel(145, UiLang.EN))
    }

    @Test
    fun bentoRowsFillEveryRowAndDropMissingCards() {
        // Declutter (owner 2026-12-26): four cells (Next · Today · Habits · Health); Focus is a Desk tile under Next.
        val all = setOf(HomeCard.NEXT, HomeCard.SCHEDULE, HomeCard.HABITS, HomeCard.HEALTH)
        for (cols in listOf(2, 3, 4)) {
            val rows = NowHome.rows(cols, all)
            assertTrue(rows.all { r -> r.sumOf { it.span } == cols }, "cols=$cols rows=$rows")
            assertEquals(all, rows.flatten().map { it.card }.toSet(), "every card placed once at $cols")
            assertEquals(rows.flatten().size, rows.flatten().map { it.card }.toSet().size)
            val noHealth = NowHome.rows(cols, all - HomeCard.HEALTH)
            assertTrue(noHealth.all { r -> r.sumOf { it.span } == cols }, "missing cards hand their span on ($cols)")
        }
        assertEquals(listOf(HomeCard.NEXT, HomeCard.SCHEDULE), NowHome.rows(4, all).first().map { it.card }, "Desk: hero + Today side by side")
        assertEquals(2, NowHome.columns(360f))
        assertEquals(4, NowHome.columns(1008f))
        assertEquals(4, NowHome.columns(1650f), "wide windows keep 4 calm columns")
    }

    @Test
    fun todayCardMergesTheTimelineAndUnplannedTasks() {
        val plan = PlanUiState(
            blocks = listOf(
                PlanBlockUiModel("b1", "i1", "Deep work", at(9), at(11), false, status = "done"),
                PlanBlockUiModel("b2", "i2", "Write report", at(13), at(14), false, status = "started"),
            ),
            fixedEvents = listOf(FixedEventUiModel("f1", "Client call", at(16), at(16, 30))),
        )
        val ranked = listOf(item("hero"), item("i2"), item("t1").copy(dueAt = at(8)), item("t2"), item("t3"), item("t4"))
        val rows = NowHome.todayRows(plan, ranked, excludeId = "hero", nowMs = at(13, 35))
        assertEquals(listOf("b1", "b2", "f1", "task:t1", "task:t2"), rows.map { it.id }, "blocks first, then tasks without a block; max 5")
        assertTrue(rows[1].isNow && rows[1].blockId == "b2")
        assertEquals("t1", rows[3].taskId)
        assertTrue(rows.none { it.taskId == "i2" }, "a task that already has a block is not listed twice")
        assertTrue(rows[3].overdue, "t1 was due at 08:00")
        assertEquals("4:00 PM", HumanFormat.shortWhen(at(16), at(9)))
        assertEquals("Tomorrow", HumanFormat.shortWhen(at(10, d = LocalDate(2026, 12, 26)), at(9)))
        assertEquals("Wed", HumanFormat.shortWhen(at(10, d = LocalDate(2026, 12, 30)), at(9)))
        assertEquals("8 Jan", HumanFormat.shortWhen(at(10, d = LocalDate(2027, 1, 8)), at(9)))
    }

    @Test
    fun noItemAppearsTwiceOnNow() {
        // The Next card's task has a block running now, another task has a block too, one task has none.
        val plan = PlanUiState(
            blocks = listOf(
                PlanBlockUiModel("bh", "hero", "Hero task", at(13), at(14), false, status = "started"),
                PlanBlockUiModel("b2", "i2", "Write report", at(15), at(16), false),
            ),
        )
        val ranked = listOf(item("hero"), item("i2"), item("t1"))
        val rows = NowHome.todayRows(plan, ranked, excludeId = "hero", nowMs = at(13, 30))
        assertEquals(listOf("b2", "task:t1"), rows.map { it.id }, "the hero's block is not repeated under the Next card")
        val shownItems = listOf("hero") + rows.map { it.taskId ?: plan.blocks.first { b -> b.id == it.blockId }.itemId }
        assertEquals(shownItems.size, shownItems.toSet().size, "every task exactly once: $shownItems")
    }

    @Test
    fun goalsForMoreForToday() {
        val g = GoalsUiState(
            goals = listOf(GoalUiModel("g1", "Ship", "work", "", "", "", false), GoalUiModel("g2", "Old", "work", "", "", "", true)),
            projects = listOf(
                ProjectUiModel("p1", "A", "g1", "work", false, null, 0),
                ProjectUiModel("p2", "B", "g1", "work", false, null, 3),
            ),
        )
        val goals = NowHome.goals(g)
        assertEquals(listOf("g1"), goals.map { it.id })
        assertEquals(50, goals.single().percent)
        // Quick note helpers removed with the Quick note card (it duplicated the capture bar).
    }
}
