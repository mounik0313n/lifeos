package com.vaultflow.shared

import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderCancelledPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Records scheduler calls; every call happens under the engine's lock, but keep it thread-safe anyway. */
private class RecordingScheduler : PlatformAlarmScheduler {
    val armed = MutableStateFlow<Map<String, Long>>(emptyMap())
    val cancelled = MutableStateFlow<List<String>>(emptyList())
    override fun canScheduleExactAlarms() = true
    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) = arm(reminderId, fireAtMs)
    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) = arm(reminderId, fireAtMs)
    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) = arm(reminderId, fireAtMs)
    override fun cancelAlarm(reminderId: String, requestCode: Int) {
        armed.update { it - reminderId }
        cancelled.update { it + reminderId }
    }
    private fun arm(id: String, at: Long) = armed.update { it + (id to at) }
}

/**
 * Lead-audit fixes in `ReminderEngine` / capture undo:
 * 1. no ghost reminders for deleted items (armable/missed/onFired/armSingle) and undoing a capture
 *    undoes the reminder of the same batch (saga) + disarms it;
 * 2. single-flight engine: concurrent onFired / rearmAll / missed scan give exactly one ReminderFired,
 *    and a reminder due within the 2-min grace window is fired, never relabelled "missed".
 */
class ReminderSafetyTest {
    private val now = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 10, 0))

    private fun firedCount(store: EventStore, id: String) =
        store.readAllRawEvents().count { it.type == ReminderFiredPayload.TYPE_NAME && it.entityId == id }

    private suspend fun env(clock: () -> Long = { now }): Triple<com.vaultflow.shared.store.VaultFlowDatabase, EventStore, RecordingScheduler> {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_safe01", clockNowMs = clock)
        return Triple(db, store, RecordingScheduler())
    }

    @Test
    fun deletedItemReminderIsNeverArmedFiredOrMissed() = runBlockingTest {
        val (db, store, sched) = env()
        val missed = mutableListOf<String>()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { now }, onMissedReminder = { id, _ -> missed += id })
        val snap = ItemSnapshot(kind = "task", title = "synthetic ghost")
        store.append(
            listOf(
                Command.CreateItem(Id("it-1"), snap),
                Command.ScheduleReminder(Id("r-future"), ReminderSnapshot(itemId = "it-1", fireAt = now + 3_600_000L)),
                Command.ScheduleReminder(Id("r-past"), ReminderSnapshot(itemId = "it-1", fireAt = now - 3_600_000L)),
                Command.ScheduleReminder(Id("r-alive"), ReminderSnapshot(itemId = null, fireAt = now + 7_200_000L)),
            ),
            Actor.USER,
        )
        engine.rearmAll(now)
        assertEquals(setOf("r-future", "r-alive"), sched.armed.value.keys)
        assertEquals(listOf("r-past"), missed)

        // Item deleted afterwards → next reconcile disarms; fire is refused; no ReminderFired.
        store.append(listOf(Command.DeleteItem(Id("it-1"), snap)), Actor.USER)
        engine.rearmAll(now)
        assertEquals(setOf("r-alive"), sched.armed.value.keys)
        assertTrue("r-future" in sched.cancelled.value)
        assertFalse(engine.onFired("r-future", now + 3_600_000L))
        assertEquals(0, firedCount(store, "r-future"))
        assertEquals(null, db.vaultFlowQueries.selectLocalAlarmById("r-future").executeAsOneOrNull())
        // A late arm callback for the ghost does not arm it either.
        engine.armSingle("r-future", now + 3_600_000L)
        assertFalse("r-future" in sched.armed.value)
        assertTrue(engine.checkInvariant(now).ok)
        assertEquals(listOf("r-past"), missed, "deleted item never reported as missed")
    }

    @Test
    fun undoCaptureAlsoUndoesItsReminderAndDisarms() = runBlockingTest {
        val disarmed = MutableStateFlow<List<String>>(emptyList())
        val runtime = VaultFlowRuntime(
            nodeId = "n_safe02",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { createTestDatabase() },
            onReminderCancelled = { id -> disarmed.update { it + id } },
        )
        runtime.start()
        val ready = runtime.awaitReady()
        val keep = runtime.submitCapture("synthetic keep call in 30 mins")
        val handle = runtime.submitCapture("synthetic undo call in 15 mins")
        val q = ready.database.vaultFlowQueries
        val reminders = q.selectAllReminders().executeAsList()
        assertEquals(2, reminders.size)
        val undoneRem = reminders.single { it.item_id == handle.itemId.value }

        assertTrue(runtime.undoCapture(handle))
        assertEquals(1L, q.selectItemById(handle.itemId.value).executeAsOne().deleted)
        assertEquals(1L, q.selectReminderById(undoneRem.id).executeAsOne().cancelled)
        assertEquals(listOf(undoneRem.id), disarmed.value)
        val cancelEvent = assertNotNull(ready.eventStore.readAllRawEvents().singleOrNull { it.type == ReminderCancelledPayload.TYPE_NAME })
        assertEquals(undoneRem.id, cancelEvent.entityId)
        assertNotNull(cancelEvent.undoOf, "reminder cancel is an undo of the capture batch's schedule")
        // The other capture's reminder is untouched and still armable.
        assertEquals(listOf(keep.itemId.value), q.selectArmableReminders("phone", now).executeAsList().map { it.item_id })

        // Rebuild from the log gives the same state.
        ready.eventStore.rebuildProjections()
        assertEquals(1L, q.selectReminderById(undoneRem.id).executeAsOne().cancelled)
    }

    @Test
    fun reminderDueWithinGraceIsFiredNotMissed() = runBlockingTest {
        val (db, store, sched) = env()
        val missed = mutableListOf<String>()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { now }, onMissedReminder = { id, _ -> missed += id })
        store.append(
            listOf(
                Command.ScheduleReminder(Id("r-grace"), ReminderSnapshot(fireAt = now - 30_000L)),
                Command.ScheduleReminder(Id("r-old"), ReminderSnapshot(fireAt = now - ReminderEngine.MISSED_GRACE_MS - 1)),
            ),
            Actor.USER,
        )
        engine.rearmAll(now)
        assertEquals(listOf("r-old"), missed)
        assertEquals(now - 30_000L, sched.armed.value["r-grace"], "grace reminder armed (fires at once)")
        assertTrue(engine.checkInvariant(now).ok)
        assertTrue(engine.onFired("r-grace", now + 10))
        assertFalse(engine.onFired("r-grace", now + 20), "second delivery of the same occurrence is a no-op")
        assertEquals(1, firedCount(store, "r-grace"))
        engine.rearmAll(now + 60_000L)
        assertEquals(listOf("r-old"), missed, "never relabelled missed after it fired")
        assertEquals(1, firedCount(store, "r-grace"))
    }

    @Test
    fun concurrentOnFiredAndRearmAllRecordExactlyOneFire() = runBlockingTest {
        repeat(60) { round ->
            val (db, store, sched) = env()
            val missed = MutableStateFlow<List<String>>(emptyList())
            val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { now }, onMissedReminder = { id, _ -> missed.update { it + id } })
            store.append(
                listOf(
                    // Cold start: alarm delivered while the app's rearmAll runs.
                    Command.ScheduleReminder(Id("r-cold"), ReminderSnapshot(fireAt = now - 5_000L)),
                    // Long-missed reminder whose late fire races the missed scan.
                    Command.ScheduleReminder(Id("r-late"), ReminderSnapshot(fireAt = now - 3_600_000L)),
                    // Recurring: concurrent double fire must advance the series once.
                    Command.ScheduleReminder(Id("r-daily"), ReminderSnapshot(fireAt = now - 1_000L, rrule = "FREQ=DAILY")),
                ),
                Actor.USER,
            )
            withContext(Dispatchers.Default) {
                coroutineScope {
                    listOf(
                        async { engine.rearmAll(now) },
                        async { engine.onFired("r-cold", now) },
                        async { engine.onFired("r-late", now) },
                        async { engine.onFired("r-daily", now) },
                        async { engine.onFired("r-daily", now) },
                        async { engine.onFired("r-cold", now) },
                        async { engine.rearmAll(now) },
                    ).awaitAll()
                }
            }
            assertEquals(1, firedCount(store, "r-cold"), "round $round")
            assertEquals(1, firedCount(store, "r-late"), "round $round")
            assertEquals(1, firedCount(store, "r-daily"), "round $round")
            assertFalse("r-cold" in missed.value, "a reminder due 5 s ago is never labelled missed (round $round)")
            assertTrue(missed.value.count { it == "r-late" } <= 1, "round $round")
            val daily = db.vaultFlowQueries.selectReminderById("r-daily").executeAsOne()
            assertEquals(now - 1_000L + 86_400_000L, daily.fire_at, "series advanced exactly once (round $round)")
            assertEquals(daily.fire_at, sched.armed.value["r-daily"])
        }
    }
}
