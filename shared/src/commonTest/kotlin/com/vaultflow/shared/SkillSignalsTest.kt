package com.vaultflow.shared

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.SkillTargetEntry
import com.vaultflow.shared.events.SkillTargetProfile
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.life.LifeService
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.skills.PracticeRow
import com.vaultflow.shared.skills.SignalHabit
import com.vaultflow.shared.skills.SignalLog
import com.vaultflow.shared.skills.SignalTask
import com.vaultflow.shared.skills.SignalTitle
import com.vaultflow.shared.skills.SignalWork
import com.vaultflow.shared.skills.SkillEngine
import com.vaultflow.shared.skills.SkillResult
import com.vaultflow.shared.skills.SkillRow
import com.vaultflow.shared.skills.SkillService
import com.vaultflow.shared.skills.SkillSignalInput
import com.vaultflow.shared.skills.SkillSignals
import com.vaultflow.shared.skills.SkillSource
import com.vaultflow.shared.skills.SkillState
import com.vaultflow.shared.skills.SkillStep
import com.vaultflow.shared.skills.SkillTrend
import com.vaultflow.shared.skills.TargetKind
import com.vaultflow.shared.skills.TargetReason
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.SkillCommand
import com.vaultflow.shared.ui.SkillsController
import com.vaultflow.shared.store.DbState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dynamic skill map (skill-map-dynamic, 2026-12-26): the SkillSignals engine on synthetic data + E2E. */
class SkillSignalsTest {
    private val t0 = 1_767_587_400_000L // 2026-01-05 (Mon) 10:00 IST
    private val day = 86_400_000L
    private val min = 60_000L

    private fun tracked(id: String, name: String, level: Int = 1) =
        SkillRow(id, name, "", level, SkillEngine.defaultKeywords(name), setOf(CapSource.USER), 0L, listOf(0L to level))

    private fun work(id: String, at: Long, title: String?, repo: String? = "lifeos", app: String = "idea64", minutes: Double = 5.0) =
        SignalWork(id, at, app, title, repo, minutes)

    @Test
    fun termsSplitCamelCaseKeepCppAndBigrams() {
        val t = SkillSignals.terms("MainActivity.kt - lifeos")
        assertTrue("kt" in t && "main" in t && "activity" in t && "lifeos" in t, t.toString())
        assertTrue("c++" in SkillSignals.terms("Learn C++ templates"))
        assertTrue("system design" in SkillSignals.terms("Read a system design book"))
        assertTrue("ios" in SkillSignals.terms("iOS widgets"), "iOS is not split")
        assertFalse("the" in SkillSignals.terms("the plan"), "stopwords dropped")
    }

    @Test
    fun workTitlesMapToSkillsAndRepoCoOccurrenceAttributesTheRest() {
        val w = listOf(
            work("w1", t0 - 2 * day, "SkillsScreen.kt - lifeos", minutes = 150.0),
            work("w2", t0 - 2 * day + 30 * min, "Composable preview", minutes = 50.0),
            work("w3", t0 - day, "lifeos — notes", minutes = 100.0), // no skill words: learned from the repo
            work("w4", t0 - day, "Compose - Gmail", repo = null, app = "chrome", minutes = 15.0), // mail compose ≠ Jetpack Compose
            work("w5", t0 - day, null, repo = null, app = "chrome", minutes = 60.0), // private app: title hashed, nothing
        )
        val r = SkillSignals.compute(SkillSignalInput(work = w), t0)
        val kotlin = r.signals.single { it.name == "Kotlin" }
        val compose = r.signals.single { it.name == "Jetpack Compose" }
        // Repo "lifeos" explained 200 min: Kotlin 150 (75%), Compose 50 (25%) → the 100 unexplained minutes split 75 / 25.
        assertEquals(225, kotlin.minutes7d)
        assertEquals(75, compose.minutes7d)
        assertEquals(listOf("lifeos"), kotlin.contexts)
        assertEquals(mapOf(SkillSource.WORK to 225), kotlin.bySource)
        assertEquals(300, r.minutes7d, "each unit counted once (w1 + w2 + w3)")
        // Nothing is tracked yet → both are suggestions, best first.
        assertEquals(listOf("Kotlin"), r.suggestions.map { it.name }.take(1))
        assertTrue(r.suggestions.none { it.name == "Linux & shell" })
        assertEquals(r, SkillSignals.compute(SkillSignalInput(work = w), t0), "deterministic")
    }

    @Test
    fun trackedSkillsAreNotSuggestedAndHiddenSuggestionsStayHidden() {
        val w = listOf(work("w1", t0 - day, "Main.kt", minutes = 120.0), work("w2", t0 - day, "pytest run", repo = "tools", minutes = 120.0))
        val r = SkillSignals.compute(SkillSignalInput(skills = listOf(tracked("k", "Kotlin")), work = w, hidden = setOf("python")), t0)
        val k = r.signals.first()
        assertEquals("k", k.skillId)
        assertEquals(120, k.minutes7d)
        assertTrue(r.suggestions.none { it.key == "kotlin" || it.key == "python" })
        assertEquals(1, r.activeSkills)
        assertEquals(120, r.minutes7d, "hidden python work is not counted in the week")
    }

    @Test
    fun logsHabitsTasksAndMentionsAllCount() {
        val input = SkillSignalInput(
            skills = listOf(tracked("g", "Guitar")),
            practice = listOf(PracticeRow("p1", "g", 30, t0 - 3 * day)),
            logs = listOf(SignalLog("l1", "guitar", 20, t0 - day), SignalLog("l2", "carnatic-singing", 40, t0 - 2 * day)),
            habits = listOf(SignalHabit("h1", "Practice guitar", 15, listOf("2026-01-04", "2026-01-03"))),
            tasks = listOf(
                SignalTask("t1", "Finish Rust ownership chapter", null, null, done = true, estimateMin = 60, at = t0 - 5 * day),
                SignalTask("t2", "Rust: write a CLI", null, null, done = false, estimateMin = null, at = t0),
            ),
            goals = listOf(SignalTitle("goal1", "Learn Rust this year", "skills")),
        )
        val r = SkillSignals.compute(input, t0)
        val g = r.signals.single { it.name == "Guitar" }
        // practice 30 + log 20 (2026-01-04) + habit 2026-01-03 15 (2026-01-04 is skipped: a log already counted it)
        assertEquals(65, g.minutes7d)
        assertEquals(setOf(SkillSource.PRACTICE, SkillSource.LOG, SkillSource.HABIT), g.bySource.keys)
        val singing = r.suggestions.single { it.name == "Carnatic singing" }
        assertEquals(SkillSource.LOG, singing.topSource)
        val rust = r.signals.single { it.name == "Rust" }
        assertEquals(60, rust.minutes7d)
        assertEquals(2, rust.mentions.size, "open task + goal")
        assertTrue(rust.confidence > SkillSignals.confidence(60, setOf(SkillSource.TASK), 0))
        // Streak: 2026-01-05 has nothing yet, so it counts back from yesterday: 4th, 3rd, 2nd (1st is empty).
        assertEquals(3, r.streakDays)
        assertEquals(7, r.days7.size)
    }

    @Test
    fun trendWeeksAndConfidenceAreBounded() {
        assertEquals(SkillTrend.NEW, SkillSignals.trend(30, 0))
        assertEquals(SkillTrend.UP, SkillSignals.trend(200, 100))
        assertEquals(SkillTrend.DOWN, SkillSignals.trend(40, 100))
        assertEquals(SkillTrend.FLAT, SkillSignals.trend(100, 95))
        assertEquals(SkillTrend.NONE, SkillSignals.trend(0, 0))
        assertEquals(0.0, SkillSignals.confidence(0, emptySet(), 0))
        assertEquals(1.0, SkillSignals.confidence(100_000, SkillSource.entries.toSet(), 9))
        val r = SkillSignals.compute(SkillSignalInput(work = listOf(work("a", t0 - 7 * day - 60 * min, "x.kt", minutes = 50.0), work("b", t0, "y.kt", minutes = 20.0))), t0)
        val k = r.signals.single { it.name == "Kotlin" }
        assertEquals(8, k.weeks.size)
        assertEquals(listOf(50, 20), k.weeks.takeLast(2))
        assertEquals(20, k.minutes7d); assertEquals(50, k.minutesPrev7d); assertEquals(SkillTrend.DOWN, k.trend)
    }

    @Test
    fun dynamicTargetComesFromGoalsPracticeAndTheOwnersOwnTarget() {
        val st = SkillState(listOf(tracked("k", "Kotlin", 2)), emptyList(), null, emptyList())
        val goals = listOf(SignalTitle("g1", "Practice a skill 20 minutes a day", "skills"), SignalTitle("g2", "Ship a Rust side project", "work"))
        val input = SkillSignalInput(skills = st.skills, work = listOf(work("w", t0 - day, "Main.kt", minutes = 60.0)), goals = goals)
        val sig = SkillSignals.compute(input, t0)
        val dyn = assertNotNull(SkillSignals.dynamicTarget(st, sig, goals, emptyList()))
        assertEquals(TargetKind.GOALS, dyn.kind)
        assertEquals(140, dyn.profile.weeklyMinutes, "20 min a day × 7")
        assertEquals(TargetReason.GOAL, dyn.reasons["rust"])
        assertEquals(3, dyn.profile.targets.single { it.skill == "Rust" }.level)
        assertEquals(TargetReason.ACTIVE, dyn.reasons["kotlin"])
        assertEquals(3, dyn.profile.targets.single { it.skill == "Kotlin" }.level, "practised → own level + 1")
        // The owner's typed target wins for name and budget; derived skills are added around it.
        val custom = st.copy(target = SkillTargetProfile("Staff engineer", listOf(SkillTargetEntry("System design", 4)), 300))
        val d2 = assertNotNull(SkillSignals.dynamicTarget(custom, sig, goals, emptyList()))
        assertEquals(TargetKind.CUSTOM, d2.kind)
        assertEquals("Staff engineer", d2.profile.name)
        assertEquals(300, d2.profile.weeklyMinutes)
        assertEquals(TargetReason.YOURS, d2.reasons["system design"])
        assertTrue(d2.profile.targets.any { it.skill == "Rust" })
        // Nothing at all → no target (the screen shows how one appears).
        assertNull(SkillSignals.dynamicTarget(SkillState(emptyList(), emptyList(), null, emptyList()), SkillSignals.compute(SkillSignalInput(), t0), emptyList(), emptyList()))
        assertEquals(300 to "Study 5 hours a week", SkillSignals.budgetFromGoals(listOf(SignalTitle("x", "Study 5 hours a week", ""))))
    }

    @Test
    fun endToEndRealDataBecomesSuggestionsThenSkillsThenAPlan() = runBlockingTest {
        val db = createTestDatabase()
        val clock = longArrayOf(t0)
        val store = EventStore(db, node = "n_dyn", clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.Unconfined)
        val svc = SkillService(db, store, { clock[0] })
        // Empty vault: nothing invented.
        val empty = svc.view()
        assertTrue(empty.signals.isEmpty() && empty.suggestions.isEmpty() && empty.target == null)
        assertEquals(SkillStep.Kind.SET_TARGET, empty.steps.first().kind)
        // Real owner data: a goal, a done task, laptop work and a quick log.
        store.append(
            listOf(
                GoalsCommand.CreateGoal(Id("g1"), GoalSnapshot("Practice a skill 20 minutes a day", area = "skills")),
                GoalsCommand.CreateGoal(Id("g2"), GoalSnapshot("Get better at system design", area = "work")),
                Command.CreateItem(Id("t1"), ItemSnapshot(kind = "task", title = "Refactor Compose screen", status = "done", estimateMin = 90)),
                Command.CreateItem(Id("t2"), ItemSnapshot(kind = "task", title = "Kotlin flows deep dive", status = "done", estimateMin = 60), listOf(CapSource.note("n1"))),
            ),
            Actor.USER,
        )
        fun sample(id: String, at: Long, title: String, minutes: Double) = RecordSignalCommand(
            Id(id), "desk.work", SignalRecordedPayload.KIND_WORK_ACTIVITY, at,
            EventCodec.json.encodeToJsonElement(WorkActivityData.serializer(), WorkActivityData(app = "idea64", title = title, repo = "lifeos", seconds = (minutes * 60).toInt(), minutes = minutes)).jsonObject,
            at + 30 * day,
        )
        store.append(listOf(sample("s1", t0 - day, "SkillSignals.kt - lifeos", 90.0), sample("s2", t0 - 2 * day, "lifeos - build", 30.0)), Actor.SYSTEM)
        LifeService(db, store, { clock[0] }).logSkill("guitar", 30, t0 - day)
        val v = svc.view()
        val names = v.suggestions.map { it.name }
        assertTrue("Kotlin" in names && "Jetpack Compose" in names && "Guitar" in names, names.toString())
        assertEquals(120, v.signals.single { it.name == "Kotlin" }.minutes7d, "90 direct + 30 learned from the repo; the NOTE task never counts")
        assertTrue(v.signals.none { it.mentions.any { m -> "flows" in m } }, "non-USER task titles are never read")
        val dyn = assertNotNull(v.dynamicTarget)
        assertEquals(TargetKind.GOALS, dyn.kind)
        assertEquals(140, v.target?.weeklyMinutes)
        assertTrue(v.gaps.any { it.skill == "System design" && it.gap > 0 })
        // Owner taps Add on Kotlin → an ordinary skill.created (USER), level from the evidence; it leaves the list.
        val add = assertIs<SkillResult.Done>(svc.addSuggested("kotlin"))
        val v2 = svc.view()
        val k = v2.skills.single { it.name == "Kotlin" }
        assertEquals(SkillEngine.evidenceLevel(120), k.level)
        assertTrue("kt" in k.keywords)
        assertTrue(v2.suggestions.none { it.key == "kotlin" })
        assertEquals(1, v2.activeSkills)
        // Hide Guitar → remembered (an event); undo brings it back.
        val hide = assertIs<SkillResult.Done>(svc.hideSuggestion("guitar", "Guitar"))
        assertTrue(svc.view().suggestions.none { it.key == "guitar" })
        assertTrue("guitar" in svc.state().hidden)
        svc.undo(hide.eventIds)
        assertTrue(svc.view().suggestions.any { it.key == "guitar" })
        // The weekly DRAFT uses the dynamic target and budget: 140 / 45 = 3 blocks.
        assertIs<SkillResult.Done>(svc.proposeWeek())
        assertEquals(3, svc.view().draft?.blocks?.size)
        // A typed target keeps the derived skills and its own name.
        assertIs<SkillResult.Done>(svc.setCustomTarget("Senior Android engineer"))
        val v3 = svc.view()
        assertEquals(TargetKind.CUSTOM, v3.dynamicTarget?.kind)
        assertTrue(v3.target!!.targets.any { it.skill == "Jetpack Compose" }, "template skills join the typed target")
        assertIs<SkillResult.Done>(svc.setCustomTarget(""))
        assertEquals(TargetKind.GOALS, svc.view().dynamicTarget?.kind)
        // Every skill event is USER; undo of Add removes the skill again.
        assertTrue(store.readAllRawEvents().filter { it.entity in SkillCommand.ENTITIES }.all { it.caps == "[\"USER\"]" && it.actor == "user" })
        svc.undo(add.eventIds)
        assertTrue(svc.state().skills.isEmpty())
    }

    @Test
    fun controllerIntentReachesTheReadModelAndUiState() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_ui", clockNowMs = { t0 }, ioDispatcher = Dispatchers.Unconfined)
        store.append(listOf(Command.CreateItem(Id("t1"), ItemSnapshot(kind = "task", title = "Python script for invoices", status = "done", estimateMin = 90))), Actor.USER)
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        val c = SkillsController(scope, { DbState.Ready(db, store) }, { t0 })
        c.refresh()
        repeat(5) { yield() }
        val sug = c.state.value.view.suggestions.single { it.name == "Python" }
        c.addSuggested(sug.key)
        repeat(5) { yield() }
        assertEquals(listOf("Python"), c.state.value.view.skills.map { it.name })
        assertTrue(c.state.value.lastEventIds.isNotEmpty())
        c.undoLast()
        repeat(5) { yield() }
        assertTrue(c.state.value.view.skills.isEmpty())
        scope.cancel()
    }
}
