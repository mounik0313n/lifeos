package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.DuePicker
import com.vaultflow.shared.ui.GoalsIntent
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * P0-1 "edit a task fully", end to end through the REAL path:
 * editor intent → VaultFlowIntentHandler → VaultFlowRuntime → GoalsService → EventStore.append → Projector → items
 * (+ items_fts) → uiState, and Undo from the snackbar prompt. Only the clock is faked (2026-12-25 08:00 IST, a Friday).
 */
class TaskEditFlowE2ETest {
    private fun ist(h: Int, m: Int = 0, day: Int = 25) = IstTime.toEpochMs(LocalDateTime(2026, 12, day, h, m))

    private class Harness(val runtime: VaultFlowRuntime, val handler: VaultFlowIntentHandler) {
        val state get() = runtime.uiState.value
        suspend fun send(intent: VaultFlowIntent) {
            handler.handle(intent)?.join()
        }
        suspend fun capture(text: String): String {
            send(VaultFlowIntent.CaptureInputChanged(text))
            send(VaultFlowIntent.SubmitCapture(source = "app"))
            return state.inboxItems.first { it.title == text }.id
        }
        suspend fun undo() {
            val prompt = assertNotNull(state.plan.undo, "the change offers Undo")
            send(VaultFlowIntent.UndoPlanChange(prompt))
        }
    }

    private suspend fun harness(nodeId: String): Harness {
        val now = ist(8)
        val runtime = VaultFlowRuntime(nodeId = nodeId, ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { createTestDatabase() })
        runtime.start()
        runtime.awaitReady()
        return Harness(runtime, VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L }))
    }

    @Test
    fun renameNotesDueAndPriorityAreOneUndoableSave() = runBlockingTest {
        val h = harness("n_tedit01")
        val q = h.runtime.awaitReady().database.vaultFlowQueries
        val id = h.capture("buy milk")
        val before = q.selectItemById(id).executeAsOne()
        val eventsBefore = q.selectAllEventsOrderedByHlc().executeAsList().size

        val due = DuePicker.toEpochMs(DuePicker.quickDate(DuePicker.Quick.TOMORROW, ist(8))!!, DuePicker.EVENING_MIN)
        h.send(GoalsIntent.SaveTask(id, "  Buy oat milk ", "2 litres, the blue one", priority = 3, energy = null, estimateMin = "", dueAt = due, projectId = null))
        val row = q.selectItemById(id).executeAsOne()
        assertEquals(listOf<Any?>("Buy oat milk", "2 litres, the blue one", 3L, ist(18, 0, 26)), listOf(row.title, row.body, row.priority, row.due_at))
        assertEquals(1, q.selectAllEventsOrderedByHlc().executeAsList().size - eventsBefore, "one item.updated for the whole save")
        assertEquals("item.updated", q.selectAllEventsOrderedByHlc().executeAsList().last().type)
        val ui = h.state.inboxItems.single { it.id == id }
        assertEquals("Buy oat milk", ui.title)
        assertEquals("Saved", h.state.plan.undo?.label)
        assertTrue(q.searchItemsFts("oat").executeAsList().any { it.id == id }, "the new title is searchable")

        h.undo()
        val back = q.selectItemById(id).executeAsOne()
        assertEquals(listOf<Any?>(before.title, before.body, before.priority, before.due_at), listOf(back.title, back.body, back.priority, back.due_at))
        assertTrue(q.searchItemsFts("oat").executeAsList().none { it.id == id })

        // Rename / notes only.
        h.send(GoalsIntent.EditTaskText(id, "Buy milk and eggs", "Saturday market"))
        assertEquals("Buy milk and eggs", q.selectItemById(id).executeAsOne().title)
        h.undo()
        assertEquals(before.title, q.selectItemById(id).executeAsOne().title)
    }

    @Test
    fun openTaskRequestsTheEditorAndCanRepeat() = runBlockingTest {
        val h = harness("n_tedit05")
        val id = h.capture("pick up parcel")
        h.send(VaultFlowIntent.OpenTask(id))
        assertEquals(id, h.state.openTaskId)
        assertEquals(1L, h.state.openTaskNonce)
        h.send(VaultFlowIntent.OpenTask(id))
        assertEquals(2L, h.state.openTaskNonce, "the same id reopens on a new nonce")
    }

    @Test
    fun emptyTitleIsRejectedAndNothingIsWritten() = runBlockingTest {
        val h = harness("n_tedit02")
        val q = h.runtime.awaitReady().database.vaultFlowQueries
        val id = h.capture("call the plumber")
        val n = q.selectAllEventsOrderedByHlc().executeAsList().size
        h.send(GoalsIntent.SaveTask(id, "   ", "", priority = null, energy = null, estimateMin = "", dueAt = null, projectId = null))
        h.send(GoalsIntent.EditTaskText(id, "", "notes"))
        assertEquals(n, q.selectAllEventsOrderedByHlc().executeAsList().size, "a blank title appends nothing")
        assertEquals("call the plumber", q.selectItemById(id).executeAsOne().title)
        assertEquals("Give it a title.", h.state.goals.message)
    }

    @Test
    fun archiveHidesTheTaskAndUndoBringsItBack() = runBlockingTest {
        val h = harness("n_tedit03")
        val q = h.runtime.awaitReady().database.vaultFlowQueries
        val id = h.capture("renew gym card")
        h.send(GoalsIntent.SetTaskArchived(id, true))
        assertEquals("archived", q.selectItemById(id).executeAsOne().status)
        assertEquals(0L, q.selectItemById(id).executeAsOne().deleted, "archive is not a delete")
        assertTrue(h.state.inboxItems.none { it.id == id }, "archived leaves Inbox")
        assertTrue(h.state.nowItems.none { it.id == id }, "archived leaves Now")
        assertTrue(q.selectPlannableTasks().executeAsList().none { it.id == id }, "archived is never planned")
        assertEquals("Archived", h.state.plan.undo?.label)

        h.undo()
        assertEquals("open", q.selectItemById(id).executeAsOne().status)
        assertTrue(h.state.inboxItems.any { it.id == id })

        // Restore is the explicit way back too.
        h.send(GoalsIntent.SetTaskArchived(id, true))
        h.send(GoalsIntent.SetTaskArchived(id, false))
        assertEquals("open", q.selectItemById(id).executeAsOne().status)
        assertEquals("Restored", h.state.plan.undo?.label)
    }

    @Test
    fun deleteIsATombstoneAndUndoRestoresEverything() = runBlockingTest {
        val h = harness("n_tedit04")
        val q = h.runtime.awaitReady().database.vaultFlowQueries
        val id = h.capture("water the plants")
        h.send(GoalsIntent.SaveTask(id, "Water the plants", "balcony too", priority = 3, energy = 2, estimateMin = "15", dueAt = ist(18), projectId = null))
        val edited = q.selectItemById(id).executeAsOne()

        h.send(GoalsIntent.DeleteTask(id))
        val tomb = q.selectItemById(id).executeAsOne()
        assertEquals(1L, tomb.deleted, "soft delete: the row stays as a tombstone")
        assertEquals("item.deleted", q.selectAllEventsOrderedByHlc().executeAsList().last().type)
        assertTrue(h.state.inboxItems.none { it.id == id })
        assertEquals("Deleted", h.state.plan.undo?.label)
        assertTrue(q.searchItemsFts("plants").executeAsList().none { it.id == id })

        h.undo()
        val back = q.selectItemById(id).executeAsOne()
        assertEquals(0L, back.deleted)
        assertEquals(
            listOf<Any?>(edited.title, edited.body, edited.priority, edited.energy, edited.estimate_min, edited.due_at, edited.status),
            listOf<Any?>(back.title, back.body, back.priority, back.energy, back.estimate_min, back.due_at, back.status),
        )
        assertTrue(h.state.inboxItems.any { it.id == id && it.title == "Water the plants" })
        assertNull(h.state.plan.undo)
        assertFalse(q.searchItemsFts("plants").executeAsList().none { it.id == id }, "back in search after undo")
    }
}
