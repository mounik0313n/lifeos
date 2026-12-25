package com.vaultflow.shared

import com.vaultflow.shared.engines.CoroutineAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Flow D on Desk (Slice 6), real path with only the clock faked:
 * capture on a `desk` runtime → reminder row with `device_affinity = desk` → ReminderEngine(desk)
 * arms a CoroutineAlarmScheduler timer → clock passes fire time → ReminderFired event + callback.
 * Plus: phone-affinity reminders are never armed on Desk, missed reminders are reported once,
 * cancel/re-arm, recurrence re-arms the next occurrence.
 */
class DeskReminderFlowTest {
    private val start = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 10, 0))

    private class Harness(val runtime: VaultFlowRuntime, val engine: CompletableDeferred<ReminderEngine>, val scheduler: CompletableDeferred<CoroutineAlarmScheduler>, val firedFlow: MutableStateFlow<List<String>>, val missed: MutableList<String>, val scope: CoroutineScope)

    private suspend fun harness(clock: () -> Long): Harness {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engineD = CompletableDeferred<ReminderEngine>()
        val schedD = CompletableDeferred<CoroutineAlarmScheduler>()
        val fired = MutableStateFlow<List<String>>(emptyList())
        val missed = mutableListOf<String>()
        val runtime = VaultFlowRuntime(
            nodeId = "n_desk01",
            ioDispatcher = Dispatchers.Default,
            clockNowMs = clock,
            openDatabase = { createTestDatabase() },
            appLabel = "DESK",
            deviceAffinity = "desk",
            onReminderScheduled = { id, at -> scope.launch { engineD.await().armSingle(id, at) } },
        )
        runtime.start()
        val ready = runtime.awaitReady()
        lateinit var engine: ReminderEngine
        val scheduler = CoroutineAlarmScheduler(
            scope = scope,
            clockNowMs = clock,
            onFire = { id, _ ->
                if (engine.onFired(id, clock())) fired.update { it + id }
            },
            maxSleepMs = 5,
        )
        engine = ReminderEngine(ready.database, ready.eventStore, scheduler, deviceAffinity = "desk", clockNowMs = clock, onMissedReminder = { id, _ -> missed += id })
        engineD.complete(engine)
        schedD.complete(scheduler)
        return Harness(runtime, engineD, schedD, fired, missed, scope)
    }

    private val Harness.fired: List<String> get() = firedFlow.value

    private suspend fun awaitTrue(what: String, cond: () -> Boolean) {
        withTimeout(5_000) { while (!cond()) delay(5) }
        assertTrue(cond(), what)
    }

    @Test
    fun deskCaptureSchedulesDeskReminderThatFiresThroughTheEngine() = runBlockingTest {
        val now = MutableStateFlow(start)
        val h = harness { now.value }
        try {
            h.runtime.submitCapture("Check oven in 15 mins", source = "desk_hotkey")
            val ready = h.runtime.awaitReady()
            val q = ready.database.vaultFlowQueries
            val rem = q.selectAllReminders().executeAsList().single()
            assertEquals("desk", rem.device_affinity, "Desk captures must schedule desk-affinity reminders")
            assertEquals(start + 15 * 60_000L, rem.fire_at)
            val sched = h.scheduler.await()
            awaitTrue("armed") { sched.armed.value.containsKey(rem.id) }
            assertNotNull(q.selectLocalAlarmById(rem.id).executeAsOneOrNull())

            now.value = start + 14 * 60_000L
            delay(50)
            assertTrue(h.fired.isEmpty(), "must not fire early")
            now.value = start + 15 * 60_000L + 1
            awaitTrue("fired") { h.fired == listOf(rem.id) }
            awaitTrue("last_fired projected") { q.selectReminderById(rem.id).executeAsOne().last_fired != null }
            assertTrue(ready.eventStore.readAllRawEvents().any { it.type == ReminderFiredPayload.TYPE_NAME && it.entityId == rem.id })
            assertTrue(sched.armed.value.isEmpty())
            assertEquals(null, q.selectLocalAlarmById(rem.id).executeAsOneOrNull())
        } finally {
            h.scope.cancel()
        }
    }

    @Test
    fun rearmAllArmsOnlyDeskAffinityAndReportsMissedOnce() = runBlockingTest {
        val now = MutableStateFlow(start)
        val h = harness { now.value }
        try {
            val ready = h.runtime.awaitReady()
            ready.eventStore.append(
                listOf(
                    Command.ScheduleReminder(Id("r-desk"), ReminderSnapshot(fireAt = start + 3_600_000L, deviceAffinity = "desk")),
                    Command.ScheduleReminder(Id("r-phone"), ReminderSnapshot(fireAt = start + 3_600_000L, deviceAffinity = "phone")),
                    Command.ScheduleReminder(Id("r-missed"), ReminderSnapshot(fireAt = start - 10 * 60_000L, deviceAffinity = "desk")),
                    Command.ScheduleReminder(Id("r-missed-phone"), ReminderSnapshot(fireAt = start - 10 * 60_000L, deviceAffinity = "phone")),
                ),
                Actor.USER,
            )
            val engine = h.engine.await()
            val sched = h.scheduler.await()
            engine.rearmAll(now.value)
            assertEquals(listOf("r-missed"), h.missed.toList())
            awaitTrue("desk armed") { sched.armed.value.keys == setOf("r-desk") }
            assertTrue(engine.checkInvariant(now.value).ok)
            // Next start: nothing missed again, same alarm set (idempotent).
            engine.rearmAll(now.value)
            assertEquals(listOf("r-missed"), h.missed.toList())
            awaitTrue("still only desk") { sched.armed.value.keys == setOf("r-desk") }

            // Cancel (Done) removes the timer; it never fires.
            engine.markDone("r-desk")
            awaitTrue("cancelled") { sched.armed.value.isEmpty() }
            now.value = start + 2 * 3_600_000L
            delay(50)
            assertTrue(h.fired.isEmpty())
        } finally {
            h.scope.cancel()
        }
    }

    @Test
    fun recurringDeskReminderReArmsNextOccurrenceAfterFiring() = runBlockingTest {
        val now = MutableStateFlow(start)
        val h = harness { now.value }
        try {
            val ready = h.runtime.awaitReady()
            ready.eventStore.append(
                listOf(Command.ScheduleReminder(Id("r-daily"), ReminderSnapshot(fireAt = start + 60_000L, rrule = "FREQ=DAILY", deviceAffinity = "desk"))),
                Actor.USER,
            )
            val engine = h.engine.await()
            val sched = h.scheduler.await()
            engine.rearmAll(now.value)
            awaitTrue("armed") { sched.armed.value["r-daily"] == start + 60_000L }
            now.value = start + 61_000L
            awaitTrue("fired once") { h.fired == listOf("r-daily") }
            awaitTrue("re-armed for tomorrow") { sched.armed.value["r-daily"] == start + 60_000L + 86_400_000L }
            assertEquals(start + 60_000L + 86_400_000L, ready.database.vaultFlowQueries.selectReminderById("r-daily").executeAsOne().fire_at)
        } finally {
            h.scope.cancel()
        }
    }
}
