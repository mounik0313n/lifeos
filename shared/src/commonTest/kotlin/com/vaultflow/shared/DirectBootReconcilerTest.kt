package com.vaultflow.shared

import com.vaultflow.shared.engines.DirectBootReconciler
import com.vaultflow.shared.engines.PendingDirectBootAction
import com.vaultflow.shared.engines.PendingDirectBootFire
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

private class NoopScheduler : PlatformAlarmScheduler {
    override fun canScheduleExactAlarms(): Boolean = true
    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) = Unit
    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) = Unit
    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) = Unit
    override fun cancelAlarm(reminderId: String, requestCode: Int) = Unit
}

class DirectBootReconcilerTest {
    private val scheduled = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 0))
    private val firedWhileLocked = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 1))
    private val expectedNextDaily = IstTime.toEpochMs(LocalDateTime(2026, 12, 26, 9, 0))

    @Test
    fun reconcileNoDoubleFireAndRecurringAdvancesOnce() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_db_rec", clockNowMs = { firedWhileLocked })
        val engine = ReminderEngine(db, store, NoopScheduler(), "phone", { firedWhileLocked })
        val remId = Id("rem-locked-daily")

        store.append(
            listOf(Command.ScheduleReminder(remId, ReminderSnapshot(fireAt = scheduled, rrule = "FREQ=DAILY", deviceAffinity = "phone"))),
            Actor.USER,
        )

        val fires = listOf(
            PendingDirectBootFire(remId.value, firedWhileLocked),
            PendingDirectBootFire(remId.value, firedWhileLocked), // duplicate
        )
        val r1 = DirectBootReconciler.reconcile(
            engine = engine,
            lastFiredLookup = { id -> db.vaultFlowQueries.selectReminderById(id).executeAsOneOrNull()?.last_fired },
            fires = fires,
            actions = emptyList(),
        )
        assertEquals(1, r1.firesApplied)

        val row = assertNotNull(db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull())
        assertEquals(firedWhileLocked, row.last_fired)
        assertEquals(expectedNextDaily, row.fire_at)

        // Second reconcile pass must be a complete no-op
        val r2 = DirectBootReconciler.reconcile(
            engine = engine,
            lastFiredLookup = { id -> db.vaultFlowQueries.selectReminderById(id).executeAsOneOrNull()?.last_fired },
            fires = fires,
            actions = emptyList(),
        )
        assertEquals(0, r2.firesApplied)
        val row2 = assertNotNull(db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull())
        assertEquals(expectedNextDaily, row2.fire_at)
    }

    @Test
    fun queuedDoneAndSnoozeApplyAfterUnlock() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_db_act", clockNowMs = { firedWhileLocked })
        val engine = ReminderEngine(db, store, NoopScheduler(), "phone", { firedWhileLocked })
        val doneId = Id("rem-locked-done")
        val snoozeId = Id("rem-locked-snooze")

        store.append(
            listOf(
                Command.ScheduleReminder(doneId, ReminderSnapshot(fireAt = scheduled, deviceAffinity = "phone")),
                Command.ScheduleReminder(snoozeId, ReminderSnapshot(fireAt = scheduled, rrule = "FREQ=DAILY", deviceAffinity = "phone")),
            ),
            Actor.USER,
        )

        val res = DirectBootReconciler.reconcile(
            engine = engine,
            lastFiredLookup = { id -> db.vaultFlowQueries.selectReminderById(id).executeAsOneOrNull()?.last_fired },
            fires = emptyList(),
            actions = listOf(
                PendingDirectBootAction(doneId.value, DirectBootReconciler.ACTION_DONE, firedWhileLocked),
                PendingDirectBootAction(snoozeId.value, DirectBootReconciler.ACTION_SNOOZE_10M, firedWhileLocked),
            ),
        )
        assertEquals(2, res.actionsApplied)

        val doneRow = assertNotNull(db.vaultFlowQueries.selectReminderById(doneId.value).executeAsOneOrNull())
        assertEquals(1L, doneRow.cancelled)

        // Recurring series stays anchored at 09:00; separate one-shot snooze reminder created at +10m.
        val seriesRow = assertNotNull(db.vaultFlowQueries.selectReminderById(snoozeId.value).executeAsOneOrNull())
        assertEquals(scheduled, seriesRow.fire_at)
        assertEquals(2, db.vaultFlowQueries.selectActiveReminders().executeAsList().size)
    }
}
