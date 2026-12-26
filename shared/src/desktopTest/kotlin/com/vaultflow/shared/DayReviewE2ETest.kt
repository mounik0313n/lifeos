package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.BrainToolsIntent
import com.vaultflow.shared.ui.NightIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Day review end to end on a phone-like runtime (no Night Mind), synthetic data only, faking only the clock:
 * a day of real events (tasks → plan → done / skip / habit) → Goodnight intent → DayReviewService →
 * `day.reviewed` event → Projector → day_reviews → tomorrow's night draft (real DayPlanner, learned capacity,
 * carry-overs first) → uiState.night.review / tomorrow → Accept intent → tomorrow's plan blocks.
 */
class DayReviewE2ETest {
    private fun ist(d: Int, h: Int, mi: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, mi))
    private var now = ist(20, 7)

    @Test
    fun goodnightReviewsTheDayAndDraftsTomorrowWhichAcceptCommits() = runBlockingTest {
        val db = createTestDatabase()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val rt = VaultFlowRuntime("phone_rev", Dispatchers.IO, { now }, { db })
            rt.start()
            val store = rt.awaitReady().eventStore
            val handler = VaultFlowIntentHandler(rt, scope, nanoTime = { 0L })
            store.append(
                listOf(
                    Command.CreateItem(Id("t-a"), ItemSnapshot("task", "Draft the outline", priority = 2, estimateMin = 30), listOf(CapSource.USER)),
                    Command.CreateItem(Id("t-b"), ItemSnapshot("task", "Review pull request", priority = 2, estimateMin = 30), listOf(CapSource.USER)),
                    Command.CreateItem(Id("t-c"), ItemSnapshot("task", "Book train tickets", priority = 3, estimateMin = 20, dueAt = ist(21, 18)), listOf(CapSource.USER)),
                    Command.CreateItem(Id("t-d"), ItemSnapshot("task", "Tidy desk", estimateMin = 15), listOf(CapSource.USER)),
                ),
                Actor.USER,
            )
            rt.addHabit("Walk", "daily", "20 min", "20")
            val habitId = db.goalsQueries.selectVisibleHabits().executeAsList().single().id
            rt.ensureTodayPlanned()
            val blocks = db.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-20").executeAsList()
            val taskBlocks = blocks.filter { it.kind == "task" }
            assertTrue(taskBlocks.size >= 3, blocks.joinToString { "${it.kind}:${it.item_id}" })

            now = ist(20, 12)
            rt.setTaskDone("t-a", true)
            rt.setTaskDone("t-b", true)
            val skipped = taskBlocks.first { it.item_id == "t-c" || it.item_id == "t-d" }
            rt.skipBlock(skipped.id)
            now = ist(20, 19)
            rt.setHabitDoneToday(habitId, true)

            // ---- Goodnight at 22:45 IST ----
            now = ist(20, 22, 45)
            handler.handle(NightIntent.Goodnight())?.join()

            val row = assertNotNull(db.dayReviewQueries.selectDayReview("2026-12-20").executeAsOneOrNull(), "day_reviews row")
            assertTrue(store.readAllRawEvents().any { it.type == "day.reviewed" })
            val ui = rt.uiState.value.night
            val rv = assertNotNull(ui.review, row.data_)
            assertEquals("2026-12-20", rv.day)
            assertEquals(taskBlocks.mapNotNull { it.item_id }.distinct().size, rv.tasksPlanned)
            assertEquals(2, rv.tasksDone)
            assertEquals(1, rv.habitsDone)
            assertEquals(rv.tasksDone * 100 / rv.tasksPlanned, rv.completionPct)
            assertTrue(rv.slipped.any { it.itemId == skipped.item_id && it.reason == "skipped" }, rv.slipped.toString())
            assertTrue(rv.slipped.none { it.itemId == "t-a" })
            assertEquals(7, ui.reviewWeek.size)
            assertEquals(rv.completionPct, ui.reviewWeek.last().pct)

            val draft = assertNotNull(ui.tomorrow, "tomorrow's draft")
            assertEquals(DayPlanService.nightDraftId("2026-12-21"), draft.draftId)
            assertEquals("draft", draft.status)
            assertTrue(draft.blocks.isNotEmpty())
            assertTrue(draft.blocks.first { it.kind == "task" }.carried, "carry-overs come first")
            assertTrue(draft.tasks <= (rv.capacityNext ?: Int.MAX_VALUE))
            assertTrue(draft.blocks.none { it.title == "Draft the outline" || it.title == "Review pull request" }, "done tasks are not re-planned")

            // Same day again → no new review event (stored review reused) and the open draft is kept.
            val reviewEvents = store.readAllRawEvents().count { it.type == "day.reviewed" }
            handler.handle(NightIntent.Goodnight())?.join()
            assertEquals(reviewEvents, store.readAllRawEvents().count { it.type == "day.reviewed" })

            // ---- Accept → tomorrow's plan exists ----
            handler.handle(BrainToolsIntent.AcceptDraft(draft.draftId))?.join()
            rt.refreshStateAwait()
            assertEquals("accepted", rt.uiState.value.night.tomorrow?.status)
            val tomorrowBlocks = db.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-21").executeAsList()
            assertEquals(draft.blocks.size, tomorrowBlocks.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun catchUpReviewsAMissedDayAfterFourInTheMorning() = runBlockingTest {
        val db = createTestDatabase()
        val rt = VaultFlowRuntime("phone_cu", Dispatchers.IO, { now }, { db })
        rt.start()
        val store = rt.awaitReady().eventStore
        store.append(listOf(Command.CreateItem(Id("t-x"), ItemSnapshot("task", "Water plants", estimateMin = 10), listOf(CapSource.USER))), Actor.USER)
        now = ist(20, 9)
        rt.setTaskDone("t-x", true)
        now = ist(21, 3) // before 04:00 → nothing yet
        assertEquals(false, rt.dayReview().catchUp(now))
        now = ist(21, 6, 30)
        assertTrue(rt.dayReview().catchUp(now))
        assertNotNull(db.dayReviewQueries.selectDayReview("2026-12-20").executeAsOneOrNull())
        assertEquals(false, rt.dayReview().catchUp(now), "only once")
    }
    /** Owner decision (2026-12-26): NightReviewWorker → runtime.nightReviewTick() reviews tonight on its own, once a day. */
    @Test
    fun overnightTickReviewsTonightInTheWindowOnceAndSkipsUnusedDays() = runBlockingTest {
        val db = createTestDatabase()
        val rt = VaultFlowRuntime("phone_auto", Dispatchers.IO, { now }, { db })
        rt.start()
        val store = rt.awaitReady().eventStore
        now = ist(20, 23, 45)
        assertEquals(false, rt.nightReviewTick(), "an unused day gets no automatic review")
        assertEquals(null, db.dayReviewQueries.selectDayReview("2026-12-20").executeAsOneOrNull())
        store.append(
            listOf(
                Command.CreateItem(Id("t-y"), ItemSnapshot("task", "Water plants", estimateMin = 10), listOf(CapSource.USER)),
                Command.CreateItem(Id("t-z"), ItemSnapshot("task", "Sort old notes", priority = 2, estimateMin = 30), listOf(CapSource.USER)),
            ),
            Actor.USER,
        )
        now = ist(21, 10)
        rt.setTaskDone("t-y", true)
        now = ist(21, 20)
        assertEquals(false, rt.nightReviewTick(), "outside the window and before the night: nothing")
        now = ist(21, 23, 40)
        assertTrue(rt.nightReviewTick(), "the night window reviews tonight on its own")
        val stored = assertNotNull(rt.dayReview().review("2026-12-21"))
        assertEquals(com.vaultflow.shared.night.DayReviewService.TRIGGER_AUTO, stored.trigger)
        assertNotNull(db.brainToolsQueries.selectPlanDraftById(DayPlanService.nightDraftId("2026-12-22")).executeAsOneOrNull(), "tomorrow is drafted")
        assertEquals(false, rt.nightReviewTick(), "never twice")
        now = ist(22, 2)
        assertEquals(false, rt.nightReviewTick(), "after midnight it is still the same night")
        now = ist(22, 7)
        assertEquals(false, rt.nightReviewTick(), "the morning catch-up sees the review")
        val reviews = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().count { it.type == "day.reviewed" }
        assertEquals(1, reviews)
    }
}
