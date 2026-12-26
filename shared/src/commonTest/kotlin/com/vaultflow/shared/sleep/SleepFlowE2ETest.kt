package com.vaultflow.shared.sleep

import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.createTestDatabase
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HealthRecordAddedPayload
import com.vaultflow.shared.events.HealthRecordUpdatedPayload
import com.vaultflow.shared.health.HealthFields
import com.vaultflow.shared.health.HealthPlannerContext
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsService
import com.vaultflow.shared.store.HealthCommand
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

    private fun use(from: Long, to: Long): List<ScreenEvent> =
        listOf(ScreenEvent(from, ScreenEvent.Kind.ON), ScreenEvent(from + 1000, ScreenEvent.Kind.UNLOCK), ScreenEvent(to, ScreenEvent.Kind.OFF))

    private fun glow(at: Long, seconds: Int): List<ScreenEvent> =
        listOf(ScreenEvent(at, ScreenEvent.Kind.ON), ScreenEvent(at + seconds * 1000L, ScreenEvent.Kind.OFF))

    /**
     * Two noisy nights (synthetic, modelled on a real phone's pattern): notifications light the screen through the
     * night, one real 2-min check, and after waking many short bursts of use with the screen off in between.
     */
    private fun twoNoisyNights(): List<ScreenEvent> {
        val out = mutableListOf<ScreenEvent>()
        out += use(ist(24, 21, 0), ist(24, 23, 10))
        var t = ist(24, 23, 25)
        while (t < ist(25, 6, 50)) { out += glow(t, 20); t += 13 * 60_000L }
        out += use(ist(25, 3, 0), ist(25, 3, 2))
        for ((a, b) in listOf(7 * 60 + 5 to 7 * 60 + 8, 7 * 60 + 12 to 7 * 60 + 15, 7 * 60 + 25 to 7 * 60 + 30, 7 * 60 + 38 to 7 * 60 + 40,
            8 * 60 to 8 * 60 + 10, 8 * 60 + 20 to 8 * 60 + 25, 9 * 60 to 9 * 60 + 30)) {
            out += use(ist(25, a / 60, a % 60), ist(25, b / 60, b % 60))
        }
        out += use(ist(25, 10, 0), ist(25, 23, 20))
        t = ist(25, 23, 40)
        while (t < ist(26, 6, 30)) { out += glow(t, 45); t += 17 * 60_000L }
        out += use(ist(26, 6, 50), ist(26, 6, 53))
        out += use(ist(26, 6, 56), ist(26, 7, 2))
        out += use(ist(26, 7, 9), ist(26, 7, 30))
        return out.sortedBy { it.at }
    }

    /** A night as an older estimator recorded it (system, SENSOR caps), through the event store like any device run. */
    private suspend fun seedOldNight(env: Env, day: LocalDate, bedMs: Long, wakeMs: Long, asleepMin: Int, wakes: Int) {
        val snap = HealthRecordSnapshot(
            kind = SleepReadModel.KIND, subkind = SleepSource.SCREEN.code, at = wakeMs, v1 = ((wakeMs - bedMs) / 60_000L).toDouble(),
            v2 = asleepMin.toDouble(), v3 = wakes.toDouble(), label = SleepConfidence.MEDIUM.code,
        )
        env.store.append(listOf(HealthCommand.AddRecord(Id(SleepReadModel.idOf(day)), snap, ConnectorIds.caps(ConnectorIds.USAGE))), Actor.SYSTEM)
    }

    @Test
    fun noisyScreenNightsAreReEstimatedButOwnerFixedNightsAreNot() = runTest {
        val env = Env()
        env.clock = ist(26, 11, 0)
        val d25 = LocalDate(2026, 12, 25)
        val d26 = LocalDate(2026, 12, 26)
        // What the older rules wrote: too long, dozens of wake-ups.
        seedOldNight(env, d25, ist(24, 23, 10), ist(25, 9, 0), 545, 50)
        seedOldNight(env, d26, ist(25, 23, 20), ist(26, 7, 30), 475, 15)
        // The owner already fixed the 26th by hand.
        assertTrue(env.sleep.fixTimes(d26, ist(25, 23, 0), ist(26, 6, 30)).ok)
        val fixedBefore = assertNotNull(env.sleep.reader.night(d26))

        env.sensor.events = twoNoisyNights()
        val r = env.tracker.run()
        assertEquals(listOf("2026-12-25"), r.reestimated)
        assertEquals("fixed_by_owner", r.skipped["2026-12-26"])

        // The 25th now holds the new rules' numbers: bed 23:10, up 07:05, one wake-up (the 2-min check), no glows.
        val n25 = assertNotNull(env.sleep.reader.night(d25))
        assertEquals(ist(24, 23, 10), n25.bedMs)
        assertEquals(ist(25, 7, 5), n25.wakeMs)
        assertEquals(1, n25.interruptions)
        assertEquals(475 - 2, n25.asleepMin)
        assertEquals(SleepSource.SCREEN, n25.source)
        assertEquals(SleepConfidence.HIGH, n25.confidence)
        // Written as a system health.record.updated with SENSOR provenance (never USER).
        val upd = env.store.readAllRawEvents().last { it.entityId == "sleep:2026-12-25" }
        assertEquals(HealthRecordUpdatedPayload.TYPE_NAME, upd.type)
        assertEquals(Actor.SYSTEM.value, upd.actor)
        assertEquals("[\"SENSOR:android.usage\"]", upd.caps)
        // The owner's night is exactly as he set it.
        assertEquals(fixedBefore, env.sleep.reader.night(d26))

        // Idempotent: the next hourly run changes nothing.
        val count = env.store.readAllRawEvents().size
        val again = env.tracker.run()
        assertTrue(again.reestimated.isEmpty())
        assertEquals(count, env.store.readAllRawEvents().size)

        // Undoable like every other sleep change.
        assertTrue(env.sleep.undo(listOf(Id(upd.id))).ok)
        assertEquals(50, env.sleep.reader.night(d25)?.interruptions)
    }

    @Test
    fun noisyNightsRecordedFreshUseTheNewRulesAndLaterDataExtendsTheNight() = runTest {
        val env = Env()
        env.clock = ist(26, 11, 0)
        env.sensor.events = twoNoisyNights()
        val r = env.tracker.run()
        assertEquals(listOf("2026-12-25", "2026-12-26"), r.recorded)
        val n26 = assertNotNull(env.sleep.reader.night(LocalDate(2026, 12, 26)))
        assertEquals(ist(25, 23, 20), n26.bedMs)
        assertEquals(ist(26, 6, 50), n26.wakeMs)
        assertEquals(0, n26.interruptions)
        assertEquals(450, n26.asleepMin)

        // A night recorded right after a first wake-up is corrected when the owner goes back to sleep.
        val env2 = Env()
        val base = lastNight().filter { it.at < ist(26, 6, 52) } + use(ist(26, 6, 52), ist(26, 6, 58))
        env2.clock = ist(26, 7, 10)
        env2.sensor.events = base
        assertEquals(listOf("2026-12-26"), env2.tracker.run().recorded)
        assertEquals(ist(26, 6, 52), env2.sleep.reader.night(LocalDate(2026, 12, 26))?.wakeMs)
        env2.clock = ist(26, 9, 30)
        env2.sensor.events = base + use(ist(26, 8, 40), ist(26, 9, 0))
        assertEquals(listOf("2026-12-26"), env2.tracker.run().reestimated)
        val later = assertNotNull(env2.sleep.reader.night(LocalDate(2026, 12, 26)))
        assertEquals(ist(26, 8, 40), later.wakeMs)
        assertEquals(2, later.interruptions) // the 03:10 check and the 06:52 wake
    }
}
