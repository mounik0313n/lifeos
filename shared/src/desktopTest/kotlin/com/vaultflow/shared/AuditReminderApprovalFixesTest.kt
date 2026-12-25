package com.vaultflow.shared

import com.vaultflow.shared.brain.ApprovalOutcome
import com.vaultflow.shared.brain.ApprovalService
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.DateInput
import com.vaultflow.shared.ui.AskIntent
import com.vaultflow.shared.ui.AskIntentHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** OS alarm stand-in: the set of currently armed reminder ids → fireAt (true boundary fake). */
internal class ArmedSetScheduler : PlatformAlarmScheduler {
    val armed = mutableMapOf<String, Long>()
    override fun canScheduleExactAlarms() = true
    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
    override fun cancelAlarm(reminderId: String, requestCode: Int) { armed.remove(reminderId) }
}

/**
 * Audit 2026-12-26 #3 (reminders fire for done tasks), #4 (task-editor due change leaves the reminder behind) and
 * #5 (no re-arm after undo / approval / sync) and #6 (double approve commits twice). Real path: runtime → EventStore → Projector → read model → ReminderEngine;
 * fakes only at the OS-alarm and clock boundaries. Synthetic data only.
 */
class AuditReminderApprovalFixesTest {
    private val t0 = DateInput.parseDateTime("2026-01-05 10:00")!!
    private val due1 = DateInput.parseDateTime("2026-01-05 17:00")!!
    private val due2 = DateInput.parseDateTime("2026-01-05 18:00")!!

    private class Env(val db: VaultFlowDatabase, val runtime: VaultFlowRuntime, val engine: ReminderEngine, val sched: ArmedSetScheduler, val clock: LongArray)

    private suspend fun env(hook: Boolean = false): Env {
        val db = createTestDatabase()
        val clock = longArrayOf(t0)
        val engineRef = arrayOfNulls<ReminderEngine>(1)
        val runtime = VaultFlowRuntime(
            nodeId = "n_audfix", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { clock[0] }, openDatabase = { db },
            // Audit #4 composition (Desk / Android do the same): re-sync alarms after every committed change.
            onRemindersChanged = if (hook) ({ engineRef[0]?.reconcile(clock[0]) }) else null,
        )
        runtime.start()
        val ready = runtime.awaitReady()
        val sched = ArmedSetScheduler()
        val engine = ReminderEngine(db, ready.eventStore, sched, deviceAffinity = "phone", clockNowMs = { clock[0] })
        engineRef[0] = engine
        ready.eventStore.append(
            listOf(
                Command.CreateItem(Id("u1"), ItemSnapshot("task", "Call the plumber", dueAt = due1), listOf(CapSource.USER)),
                Command.ScheduleReminder(Id("r1"), ReminderSnapshot(itemId = "u1", fireAt = due1, deviceAffinity = "phone")),
            ),
            Actor.USER,
        )
        engine.rearmAll(clock[0])
        return Env(db, runtime, engine, sched, clock)
    }

    private val Env.q get() = db.vaultFlowQueries

    private suspend fun eventually(what: String, cond: () -> Boolean) {
        repeat(300) {
            if (cond()) return
            delay(10)
        }
        fail("timed out waiting for: $what")
    }

    private suspend fun Env.queue(actionId: String, runId: String, tool: String, argsJson: String) {
        runtime.awaitReady().eventStore.append(
            listOf(
                Command.QueueAction(
                    Id(actionId), runId = runId, planStep = "s1", tool = tool, argsJson = argsJson,
                    diff = "", risk = "mutate", expiresAt = t0 + 86_400_000L, caps = listOf(CapSource.USER),
                ),
            ),
            Actor.SYSTEM,
        )
    }

    @Test
    fun doneTaskReminderIsNotArmedFiredOrMissed() = runBlockingTest {
        val e = env()
        assertEquals(due1, e.sched.armed["r1"])
        e.runtime.setTaskDone("u1", true)
        assertTrue(e.q.selectArmableReminders("phone", t0).executeAsList().none { it.id == "r1" }, "done task: not armable")
        e.engine.rearmAll(e.clock[0])
        assertFalse("r1" in e.sched.armed, "rearm disarms the done task's alarm")
        assertFalse(e.engine.onFired("r1", due1), "a stale alarm for a done task posts nothing")
        e.clock[0] = due1 + 3_600_000L
        assertTrue(e.q.selectMissedReminders("phone", e.clock[0]).executeAsList().none { it.id == "r1" }, "never 'missed' either")
        // Reopen before the due time → armable again.
        e.clock[0] = t0
        e.runtime.setTaskDone("u1", false)
        e.engine.rearmAll(e.clock[0])
        assertEquals(due1, e.sched.armed["r1"])
    }

    @Test
    fun taskEditorDueChangeMovesTheOneShotReminderAndUndoRestoresIt() = runBlockingTest {
        val e = env()
        e.runtime.editTask("u1", priority = 2, energy = null, estimateText = "", dueText = "2026-01-05 18:00", projectId = null)
        assertEquals(due2, e.q.selectItemById("u1").executeAsOne().due_at)
        val active = e.q.selectActiveReminders().executeAsList().filter { it.item_id == "u1" }
        assertEquals(listOf(due2), active.map { it.fire_at }, "the reminder follows the new due")
        e.engine.rearmAll(e.clock[0])
        assertEquals(setOf(due2), e.sched.armed.values.toSet())

        val prompt = assertNotNull(e.runtime.uiState.value.plan.undo)
        e.runtime.undoPlanPrompt(prompt)
        assertEquals(due1, e.q.selectItemById("u1").executeAsOne().due_at)
        assertEquals(listOf("r1" to due1), e.q.selectActiveReminders().executeAsList().filter { it.item_id == "u1" }.map { it.id to it.fire_at })
    }

    @Test
    fun concurrentApprovesCommitOnceAndKeepTheApprovedDecision() = runBlockingTest {
        val db = createTestDatabase()
        // A real dispatching IO context: each append suspends, so two approvals genuinely interleave.
        val store = EventStore(db, node = "n_audapp", clockNowMs = { t0 }, ioDispatcher = Dispatchers.IO)
        store.append(listOf(Command.CreateItem(Id("u2"), ItemSnapshot("task", "Old flyer"), listOf(CapSource.USER))), Actor.USER)
        store.append(
            listOf(
                Command.QueueAction(
                    Id("a1"), runId = "run1", planStep = "s1", tool = "create_item", argsJson = """{"title":"Return library book"}""",
                    diff = "", risk = "create", expiresAt = t0 + 86_400_000L, caps = listOf(CapSource.USER),
                ),
            ),
            Actor.SYSTEM,
        )
        val svc = ApprovalService(db, store, clockNowMs = { t0 })
        val outs = coroutineScope {
            val a = async { svc.approve("a1") }
            val b = async { svc.approveRun("run1") }
            listOf(a.await(), b.await())
        }
        assertEquals(1, outs.count { it is ApprovalOutcome.Committed }, outs.toString())
        assertEquals("approved", db.vaultFlowQueries.selectActionQueueById("a1").executeAsOne().status)
        val created = db.vaultFlowQueries.selectActiveItems().executeAsList().count { it.title == "Return library book" }
        assertEquals(1, created, "the queued create is committed exactly once")
    }

    @Test
    fun alarmsFollowUndoApprovalTaskDoneAndSyncWithoutARestart() = runBlockingTest {
        val e = env(hook = true)
        assertEquals(mapOf("r1" to due1), e.sched.armed.toMap())
        // Task done → disarmed; undo (Plan prompt) → re-armed.
        e.runtime.setTaskDone("u1", true)
        eventually("done disarms") { "r1" !in e.sched.armed }
        e.runtime.undoPlanPrompt(assertNotNull(e.runtime.uiState.value.plan.undo))
        eventually("undo re-arms") { e.sched.armed["r1"] == due1 }

        // Approval: reschedule moves the reminder (cancel r1 + new one at 18:00) → armed at once.
        e.queue("a-move", "run-move", "reschedule", """{"id":"u1","due":"2026-01-05T18:00"}""")
        val out = e.runtime.approveAction("a-move")
        assertTrue(out is ApprovalOutcome.Committed, out.toString())
        eventually("approval arms the moved reminder") { e.sched.armed.values.toSet() == setOf(due2) && "r1" !in e.sched.armed }
        // Undo of the approval saga → r1 is active again and its alarm is back.
        e.runtime.undoSaga(out.sagaId)
        eventually("undoSaga re-arms r1") { e.sched.armed.toMap() == mapOf("r1" to due1) }

        // Sync: a peer's event applied behind the runtime's back, then the transport's onRemoteEventsApplied().
        val peer = EventStore(e.db, node = "n_peer01", clockNowMs = { e.clock[0] })
        peer.append(listOf(Command.ScheduleReminder(Id("r-peer"), ReminderSnapshot(fireAt = due2 + 600_000L, deviceAffinity = "phone"))), Actor.USER)
        assertFalse("r-peer" in e.sched.armed)
        e.runtime.onRemoteEventsApplied()
        eventually("sync apply arms the synced reminder") { e.sched.armed["r-peer"] == due2 + 600_000L }
        assertTrue(e.engine.checkInvariant(e.clock[0]).ok)
    }

    @Test
    fun secondApproveClickWhileDecidingIsIgnoredAndButtonsUnlockAfter() = runBlockingTest {
        val e = env()
        e.queue("a-ui", "run-ui", "create_item", """{"title":"Water the plants"}""")
        e.runtime.refreshStateAwait()
        val paused = PausedDispatcher()
        val handler = AskIntentHandler(e.runtime, CoroutineScope(paused))
        assertNotNull(handler.handle(AskIntent.Approve("a-ui")))
        assertTrue("a-ui" in e.runtime.uiState.value.ask.deciding, "card is marked deciding → buttons disabled")
        assertNull(handler.handle(AskIntent.Approve("a-ui")), "double click is ignored")
        assertNull(handler.handle(AskIntent.Reject("a-ui")), "no other decision while one is in flight")
        paused.drain()
        eventually("decision finished") { "a-ui" !in e.runtime.uiState.value.ask.deciding }
        assertEquals("approved", e.q.selectActionQueueById("a-ui").executeAsOne().status)
        assertEquals(1, e.q.selectActiveItems().executeAsList().count { it.title == "Water the plants" })
    }
}

/** Queues dispatched blocks until [drain]: makes "click twice before the first decision runs" deterministic. */
private class PausedDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.addLast(block)
    }

    fun drain() {
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 10_000) queue.removeFirst().run()
    }
}
