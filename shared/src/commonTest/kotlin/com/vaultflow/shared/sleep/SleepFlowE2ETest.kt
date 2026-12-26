package com.vaultflow.shared.sleep

import com.vaultflow.shared.createTestDatabase
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HealthRecordAddedPayload
import com.vaultflow.shared.events.HealthRecordUpdatedPayload
import com.vaultflow.shared.health.HealthFields
import com.vaultflow.shared.health.HealthPlannerContext
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsService
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.GoalUiModel
import com.vaultflow.shared.ui.GoalsUiState
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * END-TO-END: platform screen moments → SleepTracker → SleepService → EventStore (health.record.*) →
 * HealthProjector → health_records → SleepReadModel / summary → HealthView.sleep (the screen state), Health
 * dashboard minutes, the sleep goal's measured progress, owner fix + undo, "not sleep", sync replay.
 * Fakes only at the boundary (the platform sensor, the clock). Synthetic data only.
 */
class SleepFlowE2ETest {
    private fun ist(d: Int, h: Int, m: Int) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))

    private class FakeSensor(var events: List<ScreenEvent>?, var sessions: List<SleepSession> = emptyList()) : SleepSensor {
        override suspend fun screenEvents(fromMs: Long, toMs: Long) = events?.filter { it.at in fromMs..toMs }
        override suspend fun sleepSessions(fromMs: Long, toMs: Long) = sessions
    }

    private inner class Env(val db: VaultFlowDatabase = createTestDatabase(), node: String = "n_sleep") {
        var clock = ist(26, 8, 0)
        val store = EventStore(db, node = node, clockNowMs = { clock })
        val sleep = SleepService(db, store) { clock }
        val sensor = FakeSensor(null)
        val tracker = SleepTracker(sleep, sensor) { clock }
    }

    /** Phone used in the evening until 23:40, checked once at 03:10 (unlocked), up at 06:52. */
    private fun lastNight(): List<ScreenEvent> = listOf(
        ScreenEvent(ist(25, 21, 0), ScreenEvent.Kind.ON), ScreenEvent(ist(25, 21, 0) + 1000, ScreenEvent.Kind.UNLOCK),
        ScreenEvent(ist(25, 23, 40), ScreenEvent.Kind.OFF),
        ScreenEvent(ist(26, 3, 10), ScreenEvent.Kind.ON), ScreenEvent(ist(26, 3, 10) + 1000, ScreenEvent.Kind.UNLOCK),
        ScreenEvent(ist(26, 3, 13), ScreenEvent.Kind.OFF),
        ScreenEvent(ist(26, 6, 52), ScreenEvent.Kind.ON), ScreenEvent(ist(26, 6, 52) + 1000, ScreenEvent.Kind.UNLOCK),
        ScreenEvent(ist(26, 7, 30), ScreenEvent.Kind.OFF),
    )

    @Test
    fun screenMomentsBecomeATrackedNightOnceAndReachTheScreens() = runTest {
        val env = Env()
        // No usage access yet: nothing recorded, the reason is a code.
        assertEquals("no_usage_access", env.tracker.run().skipped["all"])

        env.sensor.events = lastNight()
        val first = env.tracker.run()
        assertEquals(listOf("2026-12-26"), first.recorded)

        // One Undoable health.record.added event, SENSOR provenance (never USER), system actor.
        val events = env.store.readAllRawEvents().filter { it.entityId == "sleep:2026-12-26" }
        assertEquals(1, events.size)
        assertEquals(HealthRecordAddedPayload.TYPE_NAME, events.single().type)
        assertEquals("[\"SENSOR:android.usage\"]", events.single().caps)
        assertEquals(Actor.SYSTEM.value, events.single().actor)

        // Idempotent: a second run (hourly worker / app start) appends nothing.
        val again = env.tracker.run()
        assertTrue(again.recorded.isEmpty())
        assertEquals(1, env.store.readAllRawEvents().count { it.entityId == "sleep:2026-12-26" })

        // Read model + repository interface (what the overnight review reads).
        val repo: SleepRepository = env.sleep.reader
        val n = assertNotNull(repo.night(LocalDate(2026, 12, 26)))
        assertEquals(ist(25, 23, 40), n.bedMs)
        assertEquals(ist(26, 6, 52), n.wakeMs)
        assertEquals(429, n.asleepMin)
        assertEquals(1, n.interruptions)
        assertEquals(SleepSource.SCREEN, n.source)
        assertEquals(listOf(n), repo.lastNights(7, env.clock))

        // Screen state: HealthView.sleep drives the card ("7h 09m · 23:40 → 06:52").
        val view = HealthService(env.db, env.store, { env.clock }).view(env.clock)
        val s = assertNotNull(view.sleep)
        assertEquals(n, s.lastNight)
        assertEquals("7h 09m", sleepHm(s.lastNight!!.asleepMin))
        assertEquals("23:40 → 06:52", "${sleepClock(n.bedMs)} → ${sleepClock(n.wakeMs)}")
        assertEquals(7, s.bars.size)
        assertEquals(429, s.bars.last().asleepMin)
        assertTrue(s.bars.last().metGoal) // default goal 7 h (suggested)
        assertFalse(s.goal.fromUser)
        // Health dashboard "Sleep" uses the tracked night when Health Connect has no total.
        assertEquals(429L, view.dash.days.last().sleepMin)
        // Never planner context, even with consent on.
        HealthService(env.db, env.store, { env.clock }).setPlannerConsent(true)
        assertTrue(HealthPlannerContext.rows(env.db).none { "sleep:" in it.id })
    }

    @Test
    fun sleepGoalProgressComesFromTrackedNights() = runTest {
        val env = Env()
        GoalsService(env.db, env.store) { env.clock }.createGoal(GoalSnapshot(title = "Sleep 7.5 hours", area = "health"))
        assertEquals(SleepGoal(450, true), env.sleep.goal())
        env.sensor.events = lastNight()
        env.tracker.run()
        val goals = GoalsUiState(listOf(GoalUiModel("g", "Sleep 7.5 hours", "health", "", "", "", false), GoalUiModel("w", "Ship v1", "work", "", "", "", false)))
        val measured = SleepGoals.withMeasures(goals, env.db, env.clock)
        assertEquals(GoalMeasureUiOf(0, 7), measured.goals[0].measure?.let { GoalMeasureUiOf(it.done, it.total) }) // 7h09 < 7h30
        assertNull(measured.goals[1].measure)
        // The health profile target wins over a goal.
        HealthService(env.db, env.store, { env.clock }).setProfileValues(mapOf(HealthFields.TARGET_SLEEP_H to 7.0))
        assertEquals(SleepGoal(420, true), env.sleep.goal())
        assertEquals(1, env.sleep.summary(env.clock).nightsMet)
    }

    private data class GoalMeasureUiOf(val done: Int, val total: Int)

    @Test
    fun ownerFixIsUndoableAndRemovedNightsStayRemoved() = runTest {
        val env = Env()
        env.sensor.events = lastNight()
        env.tracker.run()
        val day = LocalDate(2026, 12, 26)
        val fix = env.sleep.fixTimes(day, ist(25, 23, 0), ist(26, 6, 30))
        assertTrue(fix.ok, fix.error)
        val fixed = assertNotNull(env.sleep.reader.night(day))
        assertEquals(ist(25, 23, 0), fixed.bedMs)
        assertEquals(ist(26, 6, 30), fixed.wakeMs)
        assertEquals(450 - 3, fixed.asleepMin) // the tracked 3 min awake are kept
        assertTrue(fixed.corrected)
        val upd = env.store.readAllRawEvents().last()
        assertEquals(HealthRecordUpdatedPayload.TYPE_NAME, upd.type)
        assertTrue(CapSource.USER_TAG in upd.caps.orEmpty())

        // A later automatic run never overwrites the owner's times.
        env.clock = ist(26, 9, 0)
        env.tracker.run()
        assertEquals(ist(25, 23, 0), env.sleep.reader.night(day)?.bedMs)

        // Undo restores the tracked times.
        val undo = env.sleep.undo(fix.eventIds)
        assertTrue(undo.ok, undo.error)
        assertEquals(ist(25, 23, 40), env.sleep.reader.night(day)?.bedMs)
        assertEquals(SleepSource.SCREEN, env.sleep.reader.night(day)?.source)

        // "Not sleep" tombstones the night; the next run does not add it back.
        assertTrue(env.sleep.remove(day).ok)
        assertNull(env.sleep.reader.night(day))
        env.tracker.run()
        assertNull(env.sleep.reader.night(day))
        // Adding it by hand afterwards works (owner wins).
        assertTrue(env.sleep.fixTimes(day, ist(25, 23, 30), ist(26, 7, 0)).ok)
        assertEquals(SleepSource.MANUAL, env.sleep.reader.night(day)?.source)

        // Validation.
        assertEquals("too_short", env.sleep.fixTimes(day, ist(26, 6, 0), ist(26, 6, 30)).error)
        assertEquals("future", env.sleep.fixTimes(day, ist(26, 8, 0), ist(26, 12, 0)).error)
    }

    @Test
    fun healthConnectSessionUpgradesAScreenNight() = runTest {
        val env = Env()
        env.sensor.events = lastNight()
        env.tracker.run()
        env.sensor.sessions = listOf(SleepSession(ist(25, 23, 20), ist(26, 6, 40)))
        val r = env.tracker.run()
        assertEquals(listOf("2026-12-26"), r.upgraded)
        val n = assertNotNull(env.sleep.reader.night(LocalDate(2026, 12, 26)))
        assertEquals(SleepSource.HEALTH_CONNECT, n.source)
        assertEquals(ist(25, 23, 20), n.bedMs)
        assertEquals(440 - 3, n.asleepMin)
    }

    @Test
    fun syncedToDeskAndRebuiltFromTheLogGiveTheSameNight() = runTest {
        val phone = Env()
        phone.sensor.events = lastNight()
        phone.tracker.run()
        phone.sleep.fixTimes(LocalDate(2026, 12, 26), ist(25, 23, 10), ist(26, 6, 50))
        val before = phone.sleep.reader.lastNights(7, phone.clock)
        phone.store.rebuildProjections()
        assertEquals(before, phone.sleep.reader.lastNights(7, phone.clock))

        // Desk receives the raw events (as sync does) and shows the same night without any sensor.
        val desk = Env(node = "n_desk")
        for (e in phone.store.readAllRawEvents()) desk.store.applyRemote(e)
        assertEquals(before, desk.sleep.reader.lastNights(7, desk.clock))
        assertNotNull(HealthService(desk.db, desk.store, { desk.clock }).view(desk.clock).sleep?.lastNight)
    }
}
