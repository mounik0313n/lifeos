package com.vaultflow.shared

import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.engines.Rrule
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class FakeAlarmScheduler(
    var exactAllowed: Boolean = true,
) : PlatformAlarmScheduler {
    val exactClock = mutableListOf<Pair<String, Long>>()
    val exactIdle = mutableListOf<Pair<String, Long>>()
    val inexactIdle = mutableListOf<Pair<String, Long>>()
    val cancelled = mutableListOf<String>()

    override fun canScheduleExactAlarms(): Boolean = exactAllowed

    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) {
        exactClock.add(reminderId to fireAtMs)
    }

    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        exactIdle.add(reminderId to fireAtMs)
    }

    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        inexactIdle.add(reminderId to fireAtMs)
    }

    override fun cancelAlarm(reminderId: String, requestCode: Int) {
        cancelled.add(reminderId)
    }
}

class ReminderEngineTest {
    private val ist = IstTime.OFFSET
    private val nowMs = LocalDateTime(2026, 12, 24, 14, 0).toInstant(ist).toEpochMilliseconds()

    private fun newEnv(exactAllowed: Boolean = true): Triple<VaultFlowDatabase, EventStore, FakeAlarmScheduler> {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_rem01", clockNowMs = { nowMs })
        val sched = FakeAlarmScheduler(exactAllowed)
        return Triple(db, store, sched)
    }

    @Test
    fun stableRequestCodeIsDeterministicAndNonNegative() {
        val c1 = ReminderEngine.stableRequestCode("rem-abc-123")
        val c2 = ReminderEngine.stableRequestCode("rem-abc-123")
        val c3 = ReminderEngine.stableRequestCode("rem-xyz-999")
        assertEquals(c1, c2)
        assertTrue(c1 >= 0)
        assertTrue(c1 != c3)
    }

    @Test
    fun placeholderReminderIsNeverArmed() = runBlockingTest {
        val (db, store, sched) = newEnv()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })

        // ReminderFired before ReminderScheduled creates a placeholder row (fire_at = 0, no fireAt in field_hlc)
        store.append(listOf(Command.RecordReminderFired(Id("rem-placeholder"), nowMs - 1_000L)), Actor.SYSTEM)

        val armable = db.vaultFlowQueries.selectArmableReminders("phone", nowMs).executeAsList()
        assertEquals(0, armable.size)

        engine.rearmAll(nowMs)
        assertEquals(0, sched.exactClock.size + sched.exactIdle.size + sched.inexactIdle.size)
        assertTrue(engine.checkInvariant(nowMs).ok)
    }

    @Test
    fun wrongDeviceAffinityIsSkipped() = runBlockingTest {
        val (db, store, sched) = newEnv()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })

        store.append(
            listOf(
                Command.ScheduleReminder(
                    reminderId = Id("rem-desk-1"),
                    snapshot = ReminderSnapshot(fireAt = nowMs + 3_600_000L, deviceAffinity = "desk"),
                ),
            ),
            Actor.USER,
        )

        engine.rearmAll(nowMs)
        assertEquals(0, sched.exactClock.size + sched.exactIdle.size + sched.inexactIdle.size)
        assertTrue(engine.checkInvariant(nowMs).ok)
    }

    @Test
    fun exactAlarmFallbackWritesLocalWarning() = runBlockingTest {
        val (db, store, sched) = newEnv(exactAllowed = false)
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })

        store.append(
            listOf(
                Command.ScheduleReminder(
                    reminderId = Id("rem-fb-1"),
                    snapshot = ReminderSnapshot(fireAt = nowMs + 3_600_000L, deviceAffinity = "phone"),
                ),
            ),
            Actor.USER,
        )

        engine.rearmAll(nowMs)
        assertEquals(1, sched.inexactIdle.size)
        assertEquals(0, sched.exactClock.size)
        val warnings = db.vaultFlowQueries.selectActiveWarnings().executeAsList()
        assertTrue(warnings.any { it.kind == ReminderEngine.WARN_EXACT_ALARM_FALLBACK })
        assertTrue(engine.checkInvariant(nowMs).ok)
    }

    @Test
    fun rruleDailyWeekdaysWeeklyInIst() {
        val fri = LocalDateTime(2026, 12, 25, 9, 0).toInstant(ist).toEpochMilliseconds()
        val nextDaily = assertNotNull(Rrule.nextOccurrence("FREQ=DAILY", fri, ist))
        assertEquals(LocalDateTime(2026, 12, 26, 9, 0), IstTime.toLocalDateTime(nextDaily))

        // Friday -> next weekday is Monday 2026-12-28
        val nextWeekday = assertNotNull(Rrule.nextOccurrence("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", fri, ist))
        assertEquals(LocalDateTime(2026, 12, 28, 9, 0), IstTime.toLocalDateTime(nextWeekday))

        val nextWeekly = assertNotNull(Rrule.nextOccurrence("FREQ=WEEKLY", fri, ist))
        assertEquals(LocalDateTime(2027, 1, 1, 9, 0), IstTime.toLocalDateTime(nextWeekly))
    }

    @Test
    fun snooze10mCreatesFutureAlarm() = runBlockingTest {
        val (db, store, sched) = newEnv(exactAllowed = true)
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })
        val remId = Id("rem-snz-1")

        store.append(
            listOf(Command.ScheduleReminder(remId, ReminderSnapshot(fireAt = nowMs + 60_000L, deviceAffinity = "phone"))),
            Actor.USER,
        )
        engine.snooze10m(remId.value, nowMs)
        val updated = assertNotNull(db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull())
        assertEquals(nowMs + 10L * 60L * 1000L, updated.fire_at)
        assertFalse(updated.cancelled == 1L)
    }
}
