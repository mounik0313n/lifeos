package com.vaultflow.shared.night

import com.vaultflow.shared.events.SlipEntry
import com.vaultflow.shared.ui.DayReviewText
import com.vaultflow.shared.ui.DayReviewUiModel
import com.vaultflow.shared.ui.TomorrowDraftUiModel
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Day review engine on synthetic days (night-day-review). Pure: no DB, no clock. */
class DayReviewEngineTest {
    private val day = LocalDate(2026, 12, 20)
    private val h = 3_600_000L

    private fun task(id: String, item: String, status: String, startH: Int, lenMin: Int = 60, moved: Boolean = false) =
        BlockFact(id, item, "task", status, startH * h, startH * h + lenMin * 60_000L, moved = moved)

    private val synthetic = DayFacts(
        day = day,
        blocks = listOf(
            task("b1", "t1", "done", 9),
            task("b2", "t2", "done", 10, 45),
            task("b3", "t3", "skipped", 11),
            task("b4", "t4", "planned", 14, moved = true),
            task("b5", "t5", "started", 15, 30),
            BlockFact("h1", "habit-walk", "habit", "done", 18 * h, 18 * h + 20 * 60_000L),
        ),
        doneTaskIds = setOf("t1", "t2", "x9"),
        openTaskIds = setOf("t3", "t4", "t5", "od1"),
        overdueOpenIds = listOf("od1", "t3"),
        urgency = mapOf("t3" to 0.2, "t4" to 0.9, "t5" to 0.5, "od1" to 0.95),
        habitsDue = 4,
        habitsDone = 3,
        sleepMin = 430,
        energy = listOf(3, 4, 4),
    )

    @Test
    fun countsCompletionBlocksFocusAndHabits() {
        val r = DayReviewEngine.review(synthetic, emptyList(), reviewedAt = 1L, trigger = "test")
        assertEquals("2026-12-20", r.day)
        assertEquals(5, r.tasksPlanned)
        assertEquals(2, r.tasksDone)
        assertEquals(1, r.unplannedDone) // x9 was done but not planned
        assertEquals(40, r.completionPct)
        assertEquals(6, r.blocksTotal)
        assertEquals(3, r.blocksDone)
        assertEquals(1, r.blocksSkipped)
        assertEquals(1, r.blocksMoved)
        assertEquals(60 + 45 + 30, r.focusMin) // done + started task blocks only
        assertEquals(3, r.habitsDone)
        assertEquals(4, r.habitsDue)
        assertEquals(430, r.sleepMin)
        assertEquals(37, r.energyAvg10) // 3.67 → 37
        assertEquals(3, r.energyCount)
        assertEquals(2, r.overdueOpen)
    }

    @Test
    fun slippedHaveReasonsAndCarryOversAreOrderedByUrgency() {
        val r = DayReviewEngine.review(synthetic, emptyList(), 1L, "test")
        assertEquals(listOf("od1", "t4", "t5", "t3"), r.carried)
        val reasons = r.slipped.associate { it.itemId to it.reason }
        assertEquals(SlipEntry.SKIPPED, reasons["t3"])
        assertEquals(SlipEntry.NOT_STARTED, reasons["t4"])
        assertEquals(SlipEntry.STARTED, reasons["t5"])
        assertEquals(SlipEntry.OVERDUE, reasons["od1"])
        assertEquals(r.carried, r.slipped.map { it.itemId })
    }

    @Test
    fun noPlanMeansNoPercentButCapacityFromFinishedWork() {
        val facts = DayFacts(day, emptyList(), doneTaskIds = setOf("a", "b"), openTaskIds = emptySet())
        val r = DayReviewEngine.review(facts, emptyList(), 1L, "test")
        assertNull(r.completionPct)
        assertEquals(0, r.tasksPlanned)
        assertEquals(2, r.unplannedDone)
        assertEquals(2, r.capacityNext)
    }

    @Test
    fun emptyDayHasNoCapacity() {
        val r = DayReviewEngine.review(DayFacts(day, emptyList(), emptySet(), emptySet()), emptyList(), 1L, "test")
        assertNull(r.capacityNext)
        assertEquals(0, r.focusMin)
        assertNull(r.energyAvg10)
    }

    @Test
    fun trendCoversSevenDaysOldestFirstWithGaps() {
        val history = listOf(
            PastReview("2026-12-14", 4, 2, 0, 50),
            PastReview("2026-12-17", 5, 5, 0, 100),
            PastReview("2026-12-10", 3, 3, 0, 100), // outside the window
        )
        val r = DayReviewEngine.review(synthetic, history, 1L, "test")
        assertEquals(listOf(50, null, null, 100, null, null, 40), r.trend)
    }

    @Test
    fun capacityAveragesFinishedWorkAndStretchesAfterAStrongDay() {
        assertEquals(5, DayReviewEngine.capacity(listOf(PastReview("2026-12-19", 6, 4, 1, 66), PastReview("2026-12-18", 6, 5, 0, 83))))
        // latest day hit 90%+ → one more
        assertEquals(6, DayReviewEngine.capacity(listOf(PastReview("2026-12-19", 5, 5, 0, 100), PastReview("2026-12-18", 6, 5, 0, 83))))
        // clamped
        assertEquals(DayReviewEngine.MAX_CAPACITY, DayReviewEngine.capacity(listOf(PastReview("2026-12-19", 20, 20, 5, 100))))
        assertEquals(DayReviewEngine.MIN_CAPACITY, DayReviewEngine.capacity(listOf(PastReview("2026-12-19", 4, 0, 0, 0))))
        assertNull(DayReviewEngine.capacity(listOf(PastReview("2026-12-19", 0, 0, 0, null))))
    }

    private data class C(val id: String, val score: Double, val pinned: Boolean = false)

    @Test
    fun pickPutsCarryOversFirstThenScoreAndKeepsPins() {
        val cands = listOf(C("a", 0.9), C("b", 0.1), C("c", 0.5), C("d", 0.3, pinned = true), C("e", 0.8))
        val picked = DayReviewEngine.pick(cands, { it.id }, { it.score }, { it.pinned }, carried = listOf("c", "b"), capacity = 3)
        assertEquals(setOf("c", "b", "d"), picked.map { it.id }.toSet())
        assertEquals(listOf("c", "b", "d"), picked.map { it.id })
        val all = DayReviewEngine.pick(cands, { it.id }, { it.score }, { it.pinned }, carried = listOf("c"), capacity = null)
        assertEquals(listOf("c", "a", "e", "d", "b"), all.map { it.id })
    }

    @Test
    fun pickIsDeterministic() {
        val cands = listOf(C("z", 0.5), C("y", 0.5), C("x", 0.5))
        val a = DayReviewEngine.pick(cands, { it.id }, { it.score }, { false }, emptyList(), 2)
        val b = DayReviewEngine.pick(cands.reversed(), { it.id }, { it.score }, { false }, emptyList(), 2)
        assertEquals(listOf("x", "y"), a.map { it.id })
        assertEquals(a, b)
    }

    @Test
    fun explanationLinesAreDeterministicAndPlain() {
        val rv = DayReviewUiModel(
            day = "2026-12-20", completionPct = 62, tasksPlanned = 8, tasksDone = 5, unplannedDone = 0, carried = 2,
            blocksSkipped = 1, blocksMoved = 0, focusMin = 127, workMin = null, habitsDue = 4, habitsDone = 3,
            sleepMin = 330, alignmentPct = null, energyAvg10 = null, capacityNext = 6, slipped = emptyList(),
        )
        val tomorrow = TomorrowDraftUiModel("nightdraft:2026-12-21", "2026-12-21", "draft", emptyList(), tasks = 6, carriedIn = 2, leftForLater = 3)
        val lines = DayReviewText.lines(rv, tomorrow, UiLang.EN)
        assertEquals("You finished 5 of 8; planning 6 tomorrow, 2 carried over.", lines[0])
        assertTrue(lines.any { it.startsWith("3 more wait") })
        assertTrue(lines.any { it.startsWith("Short night") })
        assertEquals("2h 7m", DayReviewText.hm(127))
        assertEquals("45m", DayReviewText.hm(45))
        assertEquals("2h", DayReviewText.hm(120))
    }
}
