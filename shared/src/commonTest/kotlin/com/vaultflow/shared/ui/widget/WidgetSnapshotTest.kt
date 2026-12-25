package com.vaultflow.shared.ui.widget

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.ui.FixedEventUiModel
import com.vaultflow.shared.ui.ItemUiModel
import com.vaultflow.shared.ui.PlanBlockUiModel
import com.vaultflow.shared.ui.PlanUiState
import com.vaultflow.shared.ui.VaultFlowUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Widget state mapping: pure function of the UI projection (synthetic data only). */
class WidgetSnapshotTest {
    // 2026-12-25 14:10 IST = 08:40 UTC.
    private val now = 1_798_181_400_000L - 0L
    private val min = 60_000L

    private fun item(id: String, due: Long? = null, status: String = "open", reminder: Boolean = false, pending: Boolean = false) =
        ItemUiModel(id, "task", "Task $id", "", due, 0L, listOf(CapSource.USER), isPending = pending, hasReminder = reminder, status = status)

    @Test
    fun nextActionIsFirstOpenNonPendingItemWithCountdown() {
        val s = VaultFlowUiState(nowItems = listOf(item("a", status = "done"), item("p", pending = true), item("b", due = now + 125 * min, reminder = true), item("c")))
        val w = WidgetSnapshot.from(s, now)
        assertEquals("b", w.next?.id)
        assertEquals("in 2h 05m", w.next?.dueLabel)
        assertEquals(true, w.next?.hasReminder)
        assertEquals(false, w.next?.overdue)
        assertEquals(1, w.doneToday)
        assertEquals(4, w.totalToday)
        assertEquals(0.25f, w.progress)
    }

    @Test
    fun overdueLabelAndNoReminderHidesSnooze() {
        val w = WidgetSnapshot.from(VaultFlowUiState(nowItems = listOf(item("x", due = now - 45 * min))), now)
        assertEquals("45m overdue", w.next?.dueLabel)
        assertEquals(true, w.next?.overdue)
        assertEquals(false, w.next?.hasReminder)
    }

    @Test
    fun emptyStateHasNoNextAndZeroProgress() {
        val w = WidgetSnapshot.from(VaultFlowUiState(), now)
        assertNull(w.next)
        assertEquals(0f, w.progress)
        assertTrue(w.agenda.isEmpty())
        assertEquals(0, w.freeMinutesLeft)
    }

    @Test
    fun agendaTakesNextFourFutureRowsAndMarksCurrentBlock() {
        val blocks = (0 until 6).map { i ->
            PlanBlockUiModel("b$i", "i$i", "Block $i", now + (i - 1) * 60 * min, now + (i - 1) * 60 * min + 30 * min, locked = false)
        }
        val plan = PlanUiState(dayStartMs = now - 8 * 60 * min, dayEndMs = now + 8 * 60 * min, blocks = blocks,
            fixedEvents = listOf(FixedEventUiModel("f", "Lunch", now - 10 * min, now + 20 * min)))
        val w = WidgetSnapshot.from(VaultFlowUiState(plan = plan), now)
        assertEquals(WidgetSnapshot.AGENDA_MAX, w.agenda.size)
        assertEquals("f", w.agenda.first().id) // in progress, ends in the future
        assertTrue(w.agenda.first().isNow)
        assertEquals("now", w.agenda.first().time)
        assertEquals("f", w.nextBlock?.id)
        assertFalse(w.agenda.any { it.id == "b0" }) // ended before now
    }

    @Test
    fun agendaFallsBackToTimedTasksWithoutPlan() {
        val s = VaultFlowUiState(nowItems = listOf(item("late", due = now + 90 * min), item("soon", due = now + 30 * min), item("past", due = now - min), item("undated")))
        val w = WidgetSnapshot.from(s, now)
        assertEquals(listOf("soon", "late"), w.agenda.map { it.id })
    }

    @Test
    fun freeMinutesSubtractsRemainingBusyTimeAndOverlaps() {
        val spans = listOf(now - 30 * min to now + 30 * min, now + 20 * min to now + 60 * min, now + 120 * min to now + 150 * min)
        // window 240m; busy: now..+60 (60m, overlap merged) + 30m = 90m → free 150m
        assertEquals(150, WidgetSnapshot.freeMinutes(now + 240 * min, now, spans))
        assertEquals(0, WidgetSnapshot.freeMinutes(now - min, now, spans))
    }

    @Test
    fun keyChangesWhenNextActionChangesButNotOnUnrelatedState() {
        val a = WidgetSnapshot.from(VaultFlowUiState(nowItems = listOf(item("a"))), now)
        val sameish = WidgetSnapshot.from(VaultFlowUiState(nowItems = listOf(item("a")), captureInput = "typing"), now)
        val b = WidgetSnapshot.from(VaultFlowUiState(nowItems = listOf(item("a", status = "done"))), now)
        assertEquals(a.key, sameish.key)
        assertNotEquals(a.key, b.key)
    }
}
