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
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private val nowMs = IstTime.toEpochMs(LocalDateTime(2026, 12, 24, 14, 0))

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

        store.append(listOf(Command.RecordReminderFired(Id("rem-placeholder"), nowMs - 1_000L)), Actor.SYSTEM)

        assertEquals(0, db.vaultFlowQueries.selectArmableReminders("phone", nowMs).executeAsList().size)
        engine.rearmAll(nowMs)
        assertEquals(0, sched.exactClock.size + sched.exactIdle.size + sched.inexactIdle.size)
        assertTrue(engine.checkInvariant(nowMs).ok)
    }

    @Test
    fun wrongDeviceAffinityIsSkipped() = runBlockingTest {
        val (db, store, sched) = newEnv()
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })

        store.append(
            listOf(Command.ScheduleReminder(Id("rem-desk-1"), ReminderSnapshot(fireAt = nowMs + 3_600_000L, deviceAffinity = "desk"))),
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
            listOf(Command.ScheduleReminder(Id("rem-fb-1"), ReminderSnapshot(fireAt = nowMs + 3_600_000L, deviceAffinity = "phone"))),
            Actor.USER,
        )

        engine.rearmAll(nowMs)
        assertEquals(1, sched.inexactIdle.size)
        assertTrue(db.vaultFlowQueries.selectActiveWarnings().executeAsList().any { it.kind == ReminderEngine.WARN_EXACT_ALARM_FALLBACK })
        assertTrue(engine.checkInvariant(nowMs).ok)
    }

    @Test
    fun rruleDailyAnchoredToScheduledTimeNotFiredTime() = runBlockingTest {
        val scheduled = IstTime.toEpochMs(LocalDateTime(2026, 12, 24, 9, 0))
        val firedLate = IstTime.toEpochMs(LocalDateTime(2026, 12, 24, 11, 30))
        val expectedNext = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 0))

        val db = createTestDatabase()
        val store = EventStore(db, node = "n_rrule", clockNowMs = { firedLate })
        val sched = FakeAlarmScheduler(true)
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { firedLate })

        val remId = Id("rem-daily-anchor")
        store.append(
            listOf(Command.ScheduleReminder(remId, ReminderSnapshot(fireAt = scheduled, rrule = "FREQ=DAILY", deviceAffinity = "phone"))),
            Actor.USER,
        )

        engine.onFired(remId.value, firedLate)
        val updated = assertNotNull(db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull())
        assertEquals(expectedNext, updated.fire_at, "Next daily occurrence must stay anchored to 09:00 IST, not 11:30")
    }

    @Test
    fun snoozeTwiceDoesNotMoveRecurringSeries() = runBlockingTest {
        val scheduled = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 0))
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_snooze", clockNowMs = { nowMs })
        val sched = FakeAlarmScheduler(true)
        val engine = ReminderEngine(db, store, sched, deviceAffinity = "phone", clockNowMs = { nowMs })

        val remId = Id("rem-series-09")
        store.append(
            listOf(Command.ScheduleReminder(remId, ReminderSnapshot(fireAt = scheduled, rrule = "FREQ=DAILY", deviceAffinity = "phone"))),
            Actor.USER,
        )

        val s1 = engine.snooze10m(remId.value, nowMs)
        val s2 = engine.snooze10m(remId.value, nowMs + 60_000L)

        val series = assertNotNull(db.vaultFlowQueries.selectReminderById(remId.value).executeAsOneOrNull())
        assertEquals(scheduled, series.fire_at, "Snooze must NEVER move the recurring series fire_at")
        assertTrue(s1 != remId.value && s2 != remId.value && s1 != s2)
        val snoozeRow1 = assertNotNull(db.vaultFlowQueries.selectReminderById(s1).executeAsOneOrNull())
        assertEquals(nowMs + 10L * 60_000L, snoozeRow1.fire_at)
        assertEquals(null, snoozeRow1.rrule)
    }

    @Test
    fun missedRemindersPostNotificationRecordFiredAndAdvanceRecurring() = runBlockingTest {
        val missedOneShotTime = IstTime.toEpochMs(LocalDateTime(2026, 12, 23, 18, 0))
        val missedDailyTime = IstTime.toEpochMs(LocalDateTime(2026, 12, 22, 9, 0))
        val currentNow = IstTime.toEpochMs(LocalDateTime(2026, 12, 24, 14, 0))
        val expectedNextDaily = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 0))

        val db = createTestDatabase()
        val store = EventStore(db, node = "n_missed", clockNowMs = { currentNow })
        val sched = FakeAlarmScheduler(true)
        val missedNotifs = mutableListOf<Pair<String, Long>>()
        val engine = ReminderEngine(
            database = db,
            eventStore = store,
            scheduler = sched,
            deviceAffinity = "phone",
            clockNowMs = { currentNow },
            onMissedReminder = { id, scheduledAt -> missedNotifs.add(id to scheduledAt) },
        )

        store.append(
            listOf(
                Command.ScheduleReminder(Id("rem-miss-1"), ReminderSnapshot(fireAt = missedOneShotTime, deviceAffinity = "phone")),
                Command.ScheduleReminder(Id("rem-miss-rec"), ReminderSnapshot(fireAt = missedDailyTime, rrule = "FREQ=DAILY", deviceAffinity = "phone")),
            ),
            Actor.USER,
        )

        engine.rearmAll(currentNow)

        assertEquals(2, missedNotifs.size)
        assertTrue(missedNotifs.any { it.first == "rem-miss-1" && it.second == missedOneShotTime })
        assertTrue(missedNotifs.any { it.first == "rem-miss-rec" && it.second == missedDailyTime })

        val oneShot = assertNotNull(db.vaultFlowQueries.selectReminderById("rem-miss-1").executeAsOneOrNull())
        assertEquals(currentNow, oneShot.last_fired)

        val rec = assertNotNull(db.vaultFlowQueries.selectReminderById("rem-miss-rec").executeAsOneOrNull())
        assertEquals(expectedNextDaily, rec.fire_at, "Recurring missed reminder must skip to first occurrence > now (2026-12-25 09:00)")
        assertEquals(1, sched.exactClock.count { it.first == "rem-miss-rec" && it.second == expectedNextDaily })

        // Re-running rearmAll must NOT post duplicate missed notifications
        missedNotifs.clear()
        engine.rearmAll(currentNow)
        assertEquals(0, missedNotifs.size)
    }

    @Test
    fun rruleDailyWeekdaysWeeklyInIst() {
        val fri = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 9, 0))
        val nextDaily = assertNotNull(Rrule.nextOccurrence("FREQ=DAILY", fri, fri))
        assertEquals(LocalDateTime(2026, 12, 26, 9, 0), IstTime.toLocalDateTime(nextDaily))

        val nextWeekday = assertNotNull(Rrule.nextOccurrence("FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", fri, fri))
        assertEquals(LocalDateTime(2026, 12, 28, 9, 0), IstTime.toLocalDateTime(nextWeekday))

        val nextWeekly = assertNotNull(Rrule.nextOccurrence("FREQ=WEEKLY", fri, fri))
        assertEquals(LocalDateTime(2027, 1, 1, 9, 0), IstTime.toLocalDateTime(nextWeekly))
    }
}
