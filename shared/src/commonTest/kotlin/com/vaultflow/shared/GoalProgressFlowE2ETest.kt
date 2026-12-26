package com.vaultflow.shared

import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.goals.GoalPer
import com.vaultflow.shared.goals.GoalSource
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.GoalsIntent
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Goal progress + Life bento end to end (visual-revamp-rest, synthetic data):
 * GoalsIntent → VaultFlowRuntime → EventStore → projectors → goals / life / signals read models →
 * CoachEngine days → GoalProgressEngine → GoalsUiState.goals[].progress; and LifeHub.dashboard → bento model.
 * Only the clock is faked.
 */
class GoalProgressFlowE2ETest {
    private val today = LocalDate(2027, 1, 14) // Thursday
    private fun at(d: LocalDate, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    @Test
    fun goalsShowRealProgressFromSleepFocusSkillsTasksAndHabits() = runBlockingTest {
        var now = at(today, 20)
        val runtime = VaultFlowRuntime(nodeId = "n_goalp01", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { createTestDatabase() })
        runtime.start()
        val ready = runtime.awaitReady()
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
        suspend fun send(i: VaultFlowIntent) { handler.handle(i)?.join() }
        val hub = LifeHub(ready.database, ready.eventStore, { now }, "phone")

        // Goals through the UI intents.
        send(GoalsIntent.AddGoal("Sleep 7 hours", "health", "", "", ""))
        send(GoalsIntent.AddGoal("Deep work 2h a day", "work", "", "", ""))
        send(GoalsIntent.AddGoal("Practice Kotlin 30 min", "skills", "", "", ""))
        send(GoalsIntent.AddGoal("Meditate more", "home", "", "", ""))
        send(GoalsIntent.AddGoal("Be calmer", "home", "", "", ""))
        send(GoalsIntent.AddGoal("Ship the beta", "work", "", "", ""))
        val ids = runtime.uiState.value.goals.goals.associate { it.title to it.id }

        // Before any data: measurable goals say "no data yet" (empty value), never a fake 0%.
        val before = runtime.uiState.value.goals.goals.associateBy { it.title }
        assertEquals(GoalSource.SLEEP, before.getValue("Sleep 7 hours").progress?.source)
        assertNull(before.getValue("Sleep 7 hours").progress?.fraction)
        assertEquals("", before.getValue("Sleep 7 hours").progress?.value)
        assertEquals(GoalSource.NONE, before.getValue("Be calmer").progress?.source)

        // 14 days of synthetic data: sleep 6h last week → 7h this week; 60 focus min / day; Kotlin 15 min / day.
        for (back in 13 downTo 0) {
            val d = today.minus(DatePeriod(days = back))
            val cmds = mutableListOf<Command>(
                RecordSignalCommand(
                    Id("sig-h-$back"), "android.health", SignalKinds.HEALTH_DAILY, at(d, 9),
                    buildJsonObject { put("day", d.toString()); put("steps", 6000); put("sleep_min", if (back >= 7) 360 else 420) },
                    at(d, 9) + 30L * 86_400_000L, "health", listOf(CapSource("SENSOR:android.health")),
                ),
            )
            for (k in 0 until 12) {
                val b = at(d, 10, k * 5)
                cmds += RecordSignalCommand(
                    Id("sig-w-$back-$k"), SignalRecordedPayload.SOURCE_DESK_WORK_SENSOR, SignalRecordedPayload.KIND_WORK_ACTIVITY, b,
                    EventCodec.json.encodeToJsonElement(WorkActivityData.serializer(), WorkActivityData(app = "code", title = "Main.kt", repo = "beta", seconds = 300, minutes = 5.0)) as JsonObject,
                    b + 30L * 86_400_000L,
                )
            }
            ready.eventStore.append(cmds, Actor.SYSTEM)
            now = at(d, 21)
            assertIs<LifeResult.Ok>(hub.service.logSkill("kotlin", 15, at = at(d, 19)))
        }
        now = at(today, 21, 30)

        // A habit that shares a word with "Meditate more", done today; a project with tasks under "Ship the beta".
        send(GoalsIntent.AddHabit("Meditate 10 min", "daily", "", "10"))
        val habit = runtime.uiState.value.goals.habits.single()
        send(GoalsIntent.SetHabitDoneToday(habit.id, true))
        send(GoalsIntent.AddProject("Beta launch", ids.getValue("Ship the beta"), "work", ""))
        send(VaultFlowIntent.SelectTab(VaultFlowTab.GOALS))

        val g = runtime.uiState.value.goals.goals.associateBy { it.title }
        val sleep = assertNotNull(g.getValue("Sleep 7 hours").progress)
        assertEquals(GoalSource.SLEEP, sleep.source)
        assertEquals(100, sleep.percent)
        assertEquals("7h", sleep.value)
        assertEquals(GoalPer.NIGHT_AVG, sleep.per)
        assertEquals(14, sleep.deltaPts, "6h → 7h a night = +14 points")

        val focus = assertNotNull(g.getValue("Deep work 2h a day").progress)
        assertEquals(GoalSource.FOCUS, focus.source)
        assertEquals(50, focus.percent, "60 of 120 focus minutes a day")
        assertEquals("1h", focus.value)

        val skill = assertNotNull(g.getValue("Practice Kotlin 30 min").progress)
        assertEquals(GoalSource.SKILL, skill.source)
        assertEquals(50, skill.percent, "15 of 30 Kotlin minutes a day")

        val med = assertNotNull(g.getValue("Meditate more").progress)
        assertEquals(GoalSource.HABITS, med.source)
        assertTrue((med.fraction ?: 0f) > 0f, "habit check-in counts: $med")

        // The project has no tasks yet → the goal falls back to its area (work → focus minutes).
        assertEquals(GoalSource.FOCUS, g.getValue("Ship the beta").progress?.source)
        assertEquals(GoalSource.NONE, g.getValue("Be calmer").progress?.source)

        // Life bento: the same real data, ready for the Life hub.
        val bento = assertNotNull(hub.dashboard.build(now).bento)
        assertEquals(6, bento.goalCount)
        assertEquals(420, bento.sleep.lastMin)
        assertEquals(6000, bento.health.steps)
        assertEquals(7 * 15, bento.skills.weekMin)
        assertEquals(60, bento.work.focusMin)
        assertEquals(1, bento.habitsDoneToday)
        assertTrue(bento.goals.first().progress?.fraction != null, "measurable goals first: ${bento.goals.map { it.title }}")
    }
}
