package com.vaultflow.shared

import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProfileSetPayload
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.onboarding.OnboardingAnswers
import com.vaultflow.shared.onboarding.OnboardingResult
import com.vaultflow.shared.onboarding.OnboardingService
import com.vaultflow.shared.onboarding.ProfileFold
import com.vaultflow.shared.onboarding.RescheduleOptions
import com.vaultflow.shared.onboarding.StarterGoal
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.HumanFormat
import com.vaultflow.shared.ui.onboarding.OnboardingController
import com.vaultflow.shared.ui.onboarding.OnboardingPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Onboarding (3-minute setup) end to end: UI controller → runtime → EventStore (`profile.set` + `goal.created`, one
 * saga) → profile fold → DayPlanService / DayPlanner → plan_blocks. Plus skip, re-run, undo, replay order, the
 * reminder Reschedule sheet and the jargon formatter.
 */
class OnboardingFlowTest {
    private val day = kotlinx.datetime.LocalDate(2026, 12, 28) // a Monday
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(day, kotlinx.datetime.LocalTime(h, m)))

    private object DeskPlatform : OnboardingPlatform {
        override val isPhone: Boolean = false
    }

    private class Harness(val db: VaultFlowDatabase, val runtime: VaultFlowRuntime, val controller: OnboardingController, val clock: LongArray)

    private suspend fun harness(): Harness {
        val db = createTestDatabase()
        val clock = longArrayOf(ist(5))
        val runtime = VaultFlowRuntime("n_onb", Dispatchers.Unconfined, { clock[0] }, { db })
        runtime.start()
        runtime.awaitReady().eventStore.append(
            listOf(
                Command.CreateItem(Id("deep"), ItemSnapshot("task", "Write design doc", energy = 5, estimateMin = 60), listOf(CapSource.USER)),
                Command.CreateItem(Id("light"), ItemSnapshot("task", "Reply to landlord", energy = 2, estimateMin = 30), listOf(CapSource.USER)),
            ),
            Actor.USER,
        )
        val controller = OnboardingController(runtime, CoroutineScope(Dispatchers.Unconfined), DeskPlatform) { clock[0] }
        controller.start().join()
        return Harness(db, runtime, controller, clock)
    }

    private fun types(db: VaultFlowDatabase) = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().map { it.type }

    private fun blocks(db: VaultFlowDatabase) = db.vaultFlowQueries.selectActivePlanBlocksForDay(day.toString()).executeAsList()

    @Test
    fun finishingSetupAppendsOneProfileEventPlusGoalsAndThePlannerUsesTheOwnersHours() = runBlockingTest {
        val h = harness()
        assertTrue(h.controller.state.value.visible, "first run shows setup")
        h.controller.edit { it.copy(displayName = "Asha", language = UserProfile.LANG_TE, wakeMin = 7 * 60, sleepMin = 23 * 60, energyPeak = DayProfile.PEAK_EVENING) }
        h.controller.toggleGoal(OnboardingService.STARTER_GOALS[0])
        h.controller.setGoalInput("Learn Kotlin coroutines")
        h.controller.addOwnGoal()
        h.controller.finish().join()

        assertFalse(h.controller.state.value.visible)
        val t = types(h.db)
        assertEquals(1, t.count { it == ProfileSetPayload.TYPE_NAME })
        assertEquals(2, t.count { it == GoalCreatedPayload.TYPE_NAME })
        val profileRow = h.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().single { it.type == ProfileSetPayload.TYPE_NAME }
        assertEquals("user", profileRow.actor)
        assertEquals(listOf("USER"), EventCodec.decodeCaps(profileRow.caps).map { it.tag })

        val p = UserProfileReader(h.db).read()
        assertEquals("Asha", p.displayName)
        assertEquals(UserProfile.LANG_TE, p.language)
        assertNotNull(p.onboardedAt)

        val bs = blocks(h.db)
        assertTrue(bs.isNotEmpty())
        assertTrue(bs.all { it.start_at >= ist(7) }, "no block before the 07:00 wake time")
        assertTrue(bs.all { it.end_at <= ist(23) }, "no block after the 23:00 sleep time")
        val deep = bs.single { it.item_id == "deep" }
        assertTrue(IstTime.toLocalDateTime(deep.start_at).hour >= 17, "deep work goes to the evening peak")
    }

    @Test
    fun skipLeavesEveryPlannerDefault() = runBlockingTest {
        val h = harness()
        h.controller.later().join()
        assertFalse(h.controller.state.value.visible)
        val reader = UserProfileReader(h.db)
        assertTrue(reader.read().onboarded)
        assertEquals(DayProfile(), reader.dayProfile(), "skip = the historic 06:30-22:30 morning-peak profile")
        val only = h.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().single { it.type == ProfileSetPayload.TYPE_NAME }
        assertEquals(setOf(UserProfile.F_ONBOARDED_AT), (EventCodec.decodePayload(only.payload) as ProfileSetPayload).changes.keys)

        h.runtime.replanToday()
        val deep = blocks(h.db).single { it.item_id == "deep" }
        assertTrue(IstTime.toLocalDateTime(deep.start_at).hour in 9..11, "default morning peak")
        // A second start does not show setup again.
        val again = OnboardingController(h.runtime, CoroutineScope(Dispatchers.Unconfined), DeskPlatform) { h.clock[0] }
        again.start().join()
        assertFalse(again.state.value.visible)
    }

    @Test
    fun reRunFromSettingsEditsOnlyWhatChangedAndNeverDuplicatesGoals() = runBlockingTest {
        val h = harness()
        h.controller.edit { it.copy(wakeMin = 7 * 60) }
        h.controller.toggleGoal(OnboardingService.STARTER_GOALS[1])
        h.controller.finish().join()

        h.controller.reopen().join()
        assertTrue(h.controller.state.value.visible && h.controller.state.value.rerun)
        assertEquals(7 * 60, h.controller.state.value.draft.wakeMin, "re-run starts from the stored answers")
        h.controller.edit { it.copy(wakeMin = 8 * 60) }
        h.controller.toggleGoal(OnboardingService.STARTER_GOALS[1]) // same goal again → skipped
        h.controller.finish().join()

        val rows = h.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().filter { it.type == ProfileSetPayload.TYPE_NAME }
        assertEquals(2, rows.size)
        val second = EventCodec.decodePayload(rows.last().payload) as ProfileSetPayload
        assertEquals(mapOf(UserProfile.F_WAKE to FieldChange(JsonPrimitive(7 * 60), JsonPrimitive(8 * 60))), second.changes)
        assertEquals(1, types(h.db).count { it == GoalCreatedPayload.TYPE_NAME })
        assertTrue(blocks(h.db).all { it.start_at >= ist(8) }, "planner follows the edited wake time")

        // Close on a re-run writes nothing.
        val before = types(h.db).size
        h.controller.reopen().join()
        h.controller.later().join()
        assertEquals(before, types(h.db).size)
    }

    @Test
    fun undoOfTheProfileEventRestoresTheDefaults() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_undo", clockNowMs = { ist(6) })
        val svc = OnboardingService(db, store) { ist(6) }
        val saved = svc.complete(OnboardingAnswers(wakeMin = 9 * 60, sleepMin = 60, energyPeak = DayProfile.PEAK_AFTERNOON)) as OnboardingResult.Saved
        val reader = UserProfileReader(db)
        assertEquals(9 * 60, reader.dayProfile().dayStartMin)
        assertEquals(23 * 60 + 45, reader.dayProfile().dayEndMin, "a 01:00 bedtime plans until 23:45")
        assertEquals(5, reader.dayProfile().energyAtHour(13), "afternoon peak")

        val out = store.append(listOf(Command.Undo(saved.profileEventId!!)), Actor.USER).single()
        assertTrue(out is AppendOutcome.Applied)
        assertEquals(DayProfile(), reader.dayProfile())
        assertFalse(reader.read().onboarded, "undo also clears onboarded_at, so setup shows again")
        // Redo (undo of the undo) brings the answers back.
        store.append(listOf(Command.Undo(out.event.id)), Actor.USER)
        assertEquals(9 * 60, reader.dayProfile().dayStartMin)
    }

    @Test
    fun profileFoldIsTheSameForLiveShuffledAndRebuiltOrder() = runBlockingTest {
        val db = createTestDatabase()
        val clock = longArrayOf(ist(6))
        val store = EventStore(db, node = "n_fold", clockNowMs = { clock[0] })
        val svc = OnboardingService(db, store) { clock[0] }
        for ((i, wake) in listOf(6 * 60, 7 * 60, 6 * 60 + 30, 8 * 60).withIndex()) {
            clock[0] = ist(6) + i * 60_000L
            svc.complete(OnboardingAnswers(wakeMin = wake, energyPeak = UserProfile.PEAKS[i % 3], displayName = "n$i"))
        }
        val entries = UserProfileReader(db).entries()
        val live = svc.profile()
        repeat(20) { seed ->
            assertEquals(live, ProfileFold.profile(entries.shuffled(Random(seed))))
        }
        assertEquals(8 * 60, live.wakeMin)
        assertEquals("n3", live.displayName)
    }

    @Test
    fun rejectsBadAnswersWithoutWriting() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_bad", clockNowMs = { ist(6) })
        val svc = OnboardingService(db, store) { ist(6) }
        assertEquals(OnboardingResult.Rejected("work_end_before_start"), svc.complete(OnboardingAnswers(workStartMin = 18 * 60, workEndMin = 9 * 60)))
        assertEquals(
            OnboardingResult.Rejected("too_many_goals"),
            svc.complete(OnboardingAnswers(goals = (1..4).map { StarterGoal("g$it") })),
        )
        assertTrue(store.readAllRawEvents().isEmpty())
    }

    private class Alarms : PlatformAlarmScheduler {
        val armed = mutableMapOf<String, Long>()
        override fun canScheduleExactAlarms(): Boolean = true
        override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun cancelAlarm(reminderId: String, requestCode: Int) { armed.remove(reminderId) }
    }

    @Test
    fun rescheduleSheetMovesTheTaskDueAndItsReminderTogetherAndUndoRestoresBoth() = runBlockingTest {
        val db = createTestDatabase()
        val clock = longArrayOf(ist(17, 5))
        val store = EventStore(db, node = "n_resched", clockNowMs = { clock[0] })
        val due = ist(17)
        store.append(
            listOf(
                Command.CreateItem(Id("pay"), ItemSnapshot("task", "Pay electricity bill", dueAt = due)),
                Command.ScheduleReminder(Id("r1"), ReminderSnapshot(itemId = "pay", fireAt = due, deviceAffinity = "phone")),
            ),
            Actor.USER,
        )
        val alarms = Alarms()
        val engine = ReminderEngine(db, store, alarms, deviceAffinity = "phone", clockNowMs = { clock[0] })

        val options = RescheduleOptions.quick(clock[0])
        assertEquals(listOf(RescheduleOptions.PLUS_1H, RescheduleOptions.TONIGHT, RescheduleOptions.TOMORROW_MORNING), options.map { it.code })
        assertEquals(ist(20), options[1].atMs)
        val tomorrow7 = IstTime.toEpochMs(LocalDateTime(kotlinx.datetime.LocalDate(2026, 12, 29), kotlinx.datetime.LocalTime(7, 0)))
        assertEquals(tomorrow7, options[2].atMs)

        val newId = engine.rescheduleWithItem("r1", options[1].atMs)
        assertNotNull(newId)
        assertEquals(ist(20), db.vaultFlowQueries.selectItemById("pay").executeAsOne().due_at)
        assertEquals(ist(20), alarms.armed[newId])
        assertEquals(1L, db.vaultFlowQueries.selectReminderById("r1").executeAsOne().cancelled)

        // Undo the saga (newest first) → due and the original reminder are back.
        val sagaRows = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().filter { it.saga_id != null }
        for (row in sagaRows.reversed()) store.append(listOf(Command.Undo(Id(row.id))), Actor.USER)
        assertEquals(due, db.vaultFlowQueries.selectItemById("pay").executeAsOne().due_at)
        assertEquals(0L, db.vaultFlowQueries.selectReminderById("r1").executeAsOne().cancelled)

        // Past times are refused; at 19:45 "Tonight" is no longer offered.
        assertNull(engine.rescheduleWithItem("r1", clock[0] - 1))
        assertFalse(RescheduleOptions.quick(ist(19, 45)).any { it.code == RescheduleOptions.TONIGHT })
        assertNull(RescheduleOptions.pick(ist(19, 45), 0, 9 * 60))
    }

    @Test
    fun jargonFormatterSpeaksPlainWords() {
        val now = ist(9)
        assertEquals("Today 5:30 PM", HumanFormat.friendly(ist(17, 30), now))
        assertEquals("Tomorrow", HumanFormat.friendly(IstTime.toEpochMs(LocalDateTime(kotlinx.datetime.LocalDate(2026, 12, 29), kotlinx.datetime.LocalTime(23, 59))), now))
        assertEquals("Tomorrow", HumanFormat.friendlyDay("2026-12-29", now))
        assertEquals("Sat 2 Jan", HumanFormat.friendlyDay("2027-01-02", now))
        assertEquals("Medium priority", HumanFormat.priority(2))
        assertNull(HumanFormat.priority(0))
        assertEquals("Low", HumanFormat.energy(2))
        assertEquals("High", HumanFormat.energy(5))
        assertEquals("Changes your data", HumanFormat.risk("MEDIUM"))
        assertFalse(HumanFormat.risk("MEDIUM").contains("Risk"))
    }
}
