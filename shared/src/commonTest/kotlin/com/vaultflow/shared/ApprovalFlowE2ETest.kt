package com.vaultflow.shared

import com.vaultflow.shared.brain.ApprovalOutcome
import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.FakePlanner
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.AskMessages
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Flow C end to end through the STABLE entry point `VaultFlowRuntime.runAgentRequest(request)`:
 * planner (fake LLM boundary) → Interpreter → gates → action_queue → ApprovalService →
 * SagaExecutor → EventStore → Projector → read models → uiState.ask, then undo.
 */
class ApprovalFlowE2ETest {
    private val t0 = 1_767_587_400_000L // 2026-01-05 10:00 IST
    private val due0 = t0 + 3 * 86_400_000L

    private class Env(val db: VaultFlowDatabase, val runtime: VaultFlowRuntime, val clock: LongArray, val planHolder: Array<Plan>)

    private suspend fun env(): Env {
        val db = createTestDatabase()
        val clock = longArrayOf(t0)
        val holder = arrayOf(Plan(emptyList()))
        val runtime = VaultFlowRuntime(
            nodeId = "n_approve",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { clock[0] },
            openDatabase = { db },
            brain = BrainWiring(FakePlanner({ _, _ -> holder[0] }), FakeReader { _, _ -> emptyMap() }),
        )
        runtime.start()
        runtime.awaitReady().eventStore.append(
            listOf(
                Command.CreateItem(Id("u1"), ItemSnapshot("task", "Renew passport", dueAt = due0), listOf(CapSource.USER)),
                Command.CreateItem(Id("u2"), ItemSnapshot("task", "Buy milk"), listOf(CapSource.USER)),
            ),
            Actor.USER,
        )
        return Env(db, runtime, clock, holder)
    }

    private fun Env.item(id: String) = db.vaultFlowQueries.selectItemById(id).executeAsOne()
    private fun Env.action(id: String) = db.vaultFlowQueries.selectActionQueueById(id).executeAsOne()

    @Test
    fun approveRescheduleThenUndoRestoresDue() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(listOf(PlanStep("s1", "reschedule", mapOf("id" to "u1", "due" to "2026-01-09T10:00"))), reply = "Moved it.")
        val res = e.runtime.runAgentRequest("push passport to friday")
        assertEquals("queued", res.outcome)
        assertEquals(due0, e.item("u1").due_at, "nothing changes before approval")
        val ask = e.runtime.uiState.value.ask
        assertEquals(1, ask.approvals.size)
        // brain-quality-fix: the reply is templated from the real outcome (queued) with a code-rendered date.
        assertEquals("Waiting for your approval below: move \"Renew passport\" to Fri 9 Jan 10:00.", assertNotNull(ask.last).reply)

        val actionId = res.queuedActionIds.single()
        val out = assertIs<ApprovalOutcome.Committed>(e.runtime.approveAction(actionId))
        assertNotEquals(due0, e.item("u1").due_at)
        assertEquals("approved", e.action(actionId).status)
        assertEquals(0, e.runtime.uiState.value.ask.approvals.size)
        assertEquals(out.sagaId, e.runtime.uiState.value.ask.lastApprovalSagaId)
        assertTrue(e.db.brainQueries.countSagaEvents(out.sagaId).executeAsOne() >= 1)

        val undo = e.runtime.undoSaga(out.sagaId)
        assertEquals(1, undo.undone)
        assertEquals(due0, e.item("u1").due_at)
        // Approving again is refused (already decided).
        assertIs<ApprovalOutcome.Refused>(e.runtime.approveAction(actionId))
    }

    @Test
    fun editThenApproveUsesEditedArgsAndRecordsEdited() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(listOf(PlanStep("s1", "update_item", mapOf("id" to "u2", "title" to "Buy oat milk"))))
        val actionId = e.runtime.runAgentRequest("rename milk").queuedActionIds.single()
        assertIs<ApprovalOutcome.Committed>(e.runtime.editAndApproveAction(actionId, mapOf("title" to "Buy almond milk")))
        assertEquals("Buy almond milk", e.item("u2").title)
        assertEquals("edited", e.action(actionId).status)
    }

    @Test
    fun rejectRecordsActionRejectedAndChangesNothing() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to "u2"))))
        val actionId = e.runtime.runAgentRequest("archive milk").queuedActionIds.single()
        assertIs<ApprovalOutcome.Committed>(e.runtime.rejectAction(actionId))
        assertEquals("rejected", e.action(actionId).status)
        assertEquals(0L, e.item("u2").deleted)
        val types = e.runtime.awaitReady().eventStore.readAllRawEvents().map { it.type }
        assertTrue("action.rejected" in types, types.toString())
    }

    @Test
    fun expiredActionIsNeverCommitted() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to "u2"))))
        val actionId = e.runtime.runAgentRequest("archive milk").queuedActionIds.single()
        e.clock[0] = t0 + PlanInterpreter.APPROVAL_EXPIRY_MS + 1
        assertTrue(assertIs<ApprovalOutcome.Refused>(e.runtime.approveAction(actionId)).code.endsWith("expired"))
        assertEquals("expired", e.action(actionId).status)
        assertEquals(0L, e.item("u2").deleted)
    }

    @Test
    fun approvalServiceRefusesExpiredRowEvenWithoutTheSweep() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(listOf(PlanStep("s1", "archive_item", mapOf("id" to "u2"))))
        val actionId = e.runtime.runAgentRequest("archive milk").queuedActionIds.single()
        val clock = longArrayOf(t0 + PlanInterpreter.APPROVAL_EXPIRY_MS)
        val service = com.vaultflow.shared.brain.ApprovalService(e.db, e.runtime.awaitReady().eventStore, { clock[0] })
        assertEquals(ApprovalOutcome.Refused("expired"), service.approve(actionId))
        assertEquals("expired", e.action(actionId).status)
        assertEquals(0L, e.item("u2").deleted)
    }

    @Test
    fun approveRunCompensatesEarlierStepsWhenALaterStepFails() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(
            listOf(
                PlanStep("s1", "reschedule", mapOf("id" to "u1", "due" to "2026-01-09T10:00")),
                PlanStep("s2", "update_item", mapOf("id" to "u2", "title" to "Buy oat milk")),
            ),
        )
        val res = e.runtime.runAgentRequest("move the passport and rename the milk") // names both targets
        assertEquals(2, res.queuedActionIds.size)
        // The owner archives u2 before approving → step s2 fails at commit time.
        e.runtime.awaitReady().eventStore.append(listOf(Command.DeleteItem(Id("u2"), ItemSnapshot("task", "Buy milk"))), Actor.USER)

        val out = assertIs<ApprovalOutcome.Failed>(e.runtime.approveRun(res.runId.value))
        assertEquals(1, out.compensated)
        assertEquals(due0, e.item("u1").due_at, "s1 compensated")
        assertTrue(res.queuedActionIds.all { e.action(it).status == "failed" })
    }

    @Test
    fun autoCommittedRunCanBeUndoneAsOneSaga() = runBlockingTest {
        val e = env()
        e.planHolder[0] = Plan(
            listOf(
                PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to "Call plumber")),
                PlanStep("s2", "create_reminder", mapOf("at" to "2026-01-06T17:00", "item" to "\$s1.id")),
            ),
        )
        val res = e.runtime.runAgentRequest("remind me tomorrow 5pm to call the plumber")
        assertEquals("completed", res.outcome)
        val itemId = res.committedItemIds.single()
        assertEquals(1, e.db.vaultFlowQueries.selectAllReminders().executeAsList().count { it.item_id == itemId && it.cancelled == 0L })
        assertEquals(1, res.scheduledReminders.size)

        val undo = e.runtime.undoSaga(res.runId.value)
        assertEquals(2, undo.undone)
        assertEquals(1L, e.item(itemId).deleted)
        assertEquals(0, e.db.vaultFlowQueries.selectAllReminders().executeAsList().count { it.item_id == itemId && it.cancelled == 0L })
    }

    @Test
    fun noLocalModelGivesClearStateAndNoWrites() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime("n_nomodel", Dispatchers.Unconfined, { t0 }, { db })
        runtime.start()
        val res = runtime.runAgentRequest("remind me to call mom")
        assertTrue(res.plannerUnavailable)
        assertEquals(AskMessages.MODEL_NOT_RUNNING, runtime.uiState.value.ask.message)
        assertEquals(0, db.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }
}
