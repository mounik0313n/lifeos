package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.GoalsIntent
import com.vaultflow.shared.ui.NowHome
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Home bento end to end (synthetic data): the Today-card task tick and the Habits "today" cell send the
 * same intents the cards do → VaultFlowIntentHandler → runtime → EventStore → projectors → read models → the UI
 * state the cards render next.
 */
class HomeBentoE2ETest {
    private val day = LocalDate(2027, 1, 6) // Wednesday
    private fun at(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(day, LocalTime(h, m)))

    @Test
    fun taskHabitAndNoteFromTheHomeCardsAreEvents() = runBlockingTest {
        val now = at(9, 15)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "home_e2e", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        runtime.awaitReady()
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
        suspend fun state() = runtime.refreshStateAwait().let { runtime.uiState.value }
        val events0 = db.nightQueries.countEvents().executeAsOne()

        // A task captured through the bar shows up in the Tasks card (no Next card hero excluded here).
        handler.handle(VaultFlowIntent.CaptureInputChanged("Synthetic task: water the plants"))
        handler.handle(VaultFlowIntent.SubmitCapture())?.join()
        val task = assertNotNull(NowHome.topTasks(state().nowItems, excludeId = null).firstOrNull { it.title.contains("water the plants") })

        // Tasks card tick → SetTaskDone → the item is done and leaves the card.
        handler.handle(GoalsIntent.SetTaskDone(task.id, true))?.join()
        val afterTick = state()
        assertEquals("done", afterTick.inboxItems.single { it.id == task.id }.status)
        assertTrue(NowHome.topTasks(afterTick.nowItems, excludeId = null).none { it.id == task.id })

        // Habits card: tap today's cell → check-in; the week row and streak follow.
        runtime.addHabit("Synthetic stretch", "daily", "", "10")
        val habit = state().goals.habits.single()
        assertEquals(List(7) { false }, (0 until 7).map { NowHome.weekDone(habit, it) }, "nothing done this week yet")
        handler.handle(GoalsIntent.SetHabitDoneToday(habit.id, !habit.doneToday))?.join()
        val checked = state().goals.habits.single()
        assertTrue(checked.doneToday)
        assertEquals(true, NowHome.weekDone(checked, NowHome.weekdayIndex(now)))
        assertEquals(1, checked.streak)

        // Today card: the open task (no block today) is a row whose tick is the same SetTaskDone intent.
        // (The Quick note card was removed in the 2026-12-26 declutter: it duplicated the capture bar.)
        handler.handle(VaultFlowIntent.CaptureInputChanged("Synthetic task: call the plumber"))
        handler.handle(VaultFlowIntent.SubmitCapture())?.join()
        val s2 = state()
        val row = assertNotNull(NowHome.todayRows(s2.plan, s2.nowItems, excludeId = null, nowMs = now).firstOrNull { it.title.contains("call the plumber") })
        handler.handle(GoalsIntent.SetTaskDone(assertNotNull(row.taskId), true))?.join()
        assertTrue(NowHome.todayRows(state().plan, state().nowItems, excludeId = null, nowMs = now).none { it.taskId == row.taskId })

        // Every tap was appended to the event log.
        val events = db.nightQueries.countEvents().executeAsOne()
        assertTrue(events >= events0 + 5, "events $events0 → $events")
    }
}
