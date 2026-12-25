package com.vaultflow.shared

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.PlanningHabit
import com.vaultflow.shared.engines.SlotTemplate
import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.FoodCapture
import com.vaultflow.shared.life.FoodCaptureIntent
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.NutritionTable
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Wave 2 (synthetic data): offline food log, ideal-week slot templates in the DayPlanner, dashboard model. */
class LifeWave2Test {
    private val day = LocalDate(2027, 1, 4) // Monday
    private fun at(h: Int, m: Int = 0, d: LocalDate = day) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    // ---------------- food parser + table ----------------

    @Test
    fun nutritionTableIsLargeUniqueAndSane() {
        val all = NutritionTable.ALL
        assertTrue(all.size >= 150, "table has ${all.size} foods")
        assertEquals(all.size, all.map { it.n }.toSet().size, "names are unique")
        for (e in all) {
            assertTrue(e.k in 0..1500 && e.p in 0.0..60.0 && e.s.isNotBlank(), e.toString())
            for (a in e.a) assertEquals(a, a.lowercase(), "aliases are lowercase: $a")
        }
    }

    @Test
    fun foodParserEnglishTelugHindi() {
        val lunch = assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("lunch 2 roti dal"))
        assertEquals(FoodCapture.LUNCH, lunch.meal)
        assertEquals(listOf("roti" to 2.0, "dal" to 1.0), lunch.items.map { it.name to it.qty })
        assertEquals(380, lunch.items.sumOf { it.kcal })
        val idli = assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("breakfast idli 3"))
        assertEquals(FoodCapture.BREAKFAST to listOf("idli" to 3.0), idli.meal to idli.items.map { it.name to it.qty })
        val biryani = assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("biryani"))
        assertEquals("", biryani.meal, "unlabeled: meal comes from the IST hour at log time")
        assertEquals("chicken biryani", biryani.items.single().name)
        val tiffin = assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("tiffin lo 2 dosa tinnanu"))
        assertEquals(FoodCapture.BREAKFAST to listOf("dosa" to 2.0), tiffin.meal to tiffin.items.map { it.name to it.qty })
        val dinner = assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("dinner: 3 chapati, paneer butter masala"))
        assertEquals(listOf("roti" to 3.0, "paneer butter masala" to 1.0), dinner.items.map { it.name to it.qty }, "longest name wins")
        assertIs<FoodCaptureIntent.Meal>(FoodCapture.parse("had milk"))
        assertEquals(FoodCaptureIntent.Water(2), FoodCapture.parse("2 glasses water"))
        assertEquals(FoodCaptureIntent.Water(3), FoodCapture.parse("neellu 3 glass"))
        assertEquals(FoodCaptureIntent.Water(1), FoodCapture.parse("paani piya"))
        for (no in listOf("buy milk", "milk", "eggs", "order biryani tonight", "what is in dal?", "call the plumber tomorrow", "gym 45 min",
            "lunch with Ravi at 1", "dal recipe", "100 roti")) {
            assertNull(FoodCapture.parse(no), no)
        }
    }

    // ---------------- slot templates: parser + planner (golden day) ----------------

    @Test
    fun slotTemplateParser() {
        val gym = assertNotNull(SlotTemplates.parse("gym mon wed fri 07:00-08:00"))
        assertEquals(SlotTemplates.AREA_FITNESS to listOf("MO", "WE", "FR"), gym.area to gym.days)
        assertEquals(7 * 60 to 8 * 60, gym.startMin to gym.endMin)
        val deep = assertNotNull(SlotTemplates.parse("Deep work weekdays 09:30 - 12:00"))
        assertEquals(SlotTemplates.AREA_WORK to 5, deep.area to deep.days.size)
        val learn = assertNotNull(SlotTemplates.parse("learning daily 9pm-9:30pm"))
        assertEquals(Triple(SlotTemplates.AREA_SKILLS, 21 * 60, 21 * 60 + 30), Triple(learn.area, learn.startMin, learn.endMin))
        assertEquals(7 * 60 to 8 * 60, SlotTemplates.parse("yoga sat sun 7-8")!!.let { it.startMin to it.endMin })
        for (no in listOf("gym 07:00-08:00", "gym mon", "mon 7-8", "gym mon 25:00-26:00", "gym mon 07:00-07:05", "gym mon 06:00-14:00")) {
            assertNull(SlotTemplates.parse(no), no)
        }
    }

    private val gymT = SlotTemplate("t-gym", SlotTemplates.AREA_FITNESS, "Gym", setOf("MO", "WE", "FR"), 7 * 60, 8 * 60)
    private val deepT = SlotTemplate("t-deep", SlotTemplates.AREA_WORK, "Deep work", setOf("MO", "TU", "WE", "TH", "FR"), 9 * 60 + 30, 12 * 60)
    private val learnT = SlotTemplate("t-learn", SlotTemplates.AREA_SKILLS, "Learning", SlotTemplates.DAY_CODES.toSet(), 21 * 60, 21 * 60 + 30)

    private fun goldenInputs() = Triple(
        listOf(
            CandidateTask("doc", "Write design doc", estimateMin = 120, priority = 2, energyNeed = 4, createdAtMs = at(6) - 86_400_000L),
            CandidateTask("bill", "Pay electricity bill", estimateMin = 30, priority = 2, energyNeed = 2, createdAtMs = at(6) - 86_400_000L),
            CandidateTask("mail", "Reply to landlord", estimateMin = 30, priority = 1, energyNeed = 2, createdAtMs = at(6)),
        ),
        listOf(PlanningHabit("h-gym", "Gym workout", 60), PlanningHabit("h-kt", "Kotlin practice", 30)),
        listOf(gymT, deepT, learnT),
    )

    @Test
    fun goldenDayWithTemplatesPlacesMatchingWorkInsideAndKeepsOthersOut() {
        val (tasks, habits, templates) = goldenInputs()
        val plan = DayPlanner().plan(day, at(6), tasks, habits = habits, templates = templates)
        val byItem = plan.blocks.associateBy { it.itemId }
        fun hm(ms: Long) = IstTime.toLocalDateTime(ms).let { it.hour * 60 + it.minute }
        // Golden: gym habit exactly in the gym slot, design doc inside deep work, Kotlin in the learning slot.
        assertEquals(7 * 60 to 8 * 60, byItem.getValue("h-gym").let { hm(it.startAtMs) to hm(it.endAtMs) })
        assertEquals(DayPlanner.REASON_TEMPLATE_PREFIX + "Gym", byItem.getValue("h-gym").reason)
        val doc = byItem.getValue("doc")
        assertTrue(hm(doc.startAtMs) >= 9 * 60 + 30 && hm(doc.endAtMs) <= 12 * 60, "doc ${hm(doc.startAtMs)}..${hm(doc.endAtMs)}")
        assertEquals(DayPlanner.REASON_TEMPLATE_PREFIX + "Deep work", doc.reason)
        assertEquals(21 * 60, hm(byItem.getValue("h-kt").startAtMs))
        // Shallow tasks stay out of every reserved slot (there is plenty of other capacity).
        val reserved = templates.map { at(0) + it.startMin * 60_000L until at(0) + it.endMin * 60_000L }
        for (id in listOf("bill", "mail")) {
            val b = byItem.getValue(id)
            assertTrue(reserved.none { r -> b.startAtMs < r.last + 1 && r.first < b.endAtMs }, "$id inside a reserved slot")
        }
        // Deterministic.
        assertEquals(plan, DayPlanner().plan(day, at(6), tasks, habits = habits, templates = templates))
        // Templates do not apply on other days (Tuesday: no gym slot, gym habit goes elsewhere but not into deep work).
        val tue = LocalDate(2027, 1, 5)
        val tPlan = DayPlanner().plan(tue, at(6, d = tue), tasks, habits = habits, templates = templates)
        val gymTue = tPlan.blocks.single { it.itemId == "h-gym" }
        val deepTue = at(9, 30, tue) until at(12, 0, tue)
        assertTrue(!(gymTue.startAtMs < deepTue.last + 1 && deepTue.first < gymTue.endAtMs), "gym habit kept out of Tuesday deep work")
    }

    @Test
    fun capacityForcesWorkIntoAForeignSlotOnlyWhenNothingElseFits() {
        val profile = DayProfile(dayStartMin = 9 * 60, dayEndMin = 10 * 60)
        val gym = SlotTemplate("t", SlotTemplates.AREA_FITNESS, "Gym", setOf("MO"), 9 * 60, 9 * 60 + 30)
        val task = CandidateTask("bill", "Pay electricity bill", estimateMin = 30, energyNeed = 2)
        val second = CandidateTask("mail", "Reply to landlord", estimateMin = 30, energyNeed = 2)
        val plan = DayPlanner(profile).plan(day, at(8), listOf(task, second), templates = listOf(gym))
        assertEquals(2, plan.blocks.size, "both tasks placed: capacity forces one into the gym slot")
        assertTrue(plan.notToday.isEmpty())
        val inGym = plan.blocks.count { it.startAtMs < at(9, 30) }
        assertEquals(1, inGym)
        // Without the second task the first one keeps out of the gym slot.
        val one = DayPlanner(profile).plan(day, at(8), listOf(task), templates = listOf(gym))
        assertEquals(at(9, 30), one.blocks.single().startAtMs)
    }

    // ---------------- end to end ----------------

    private class Rig(start: Long) {
        var now = start
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { now })
        val nudges = mutableListOf<RuleNudge>()
        val rules = RulesEngine(db, store, { now }, NudgeSink { nudges += it }, CoachRules.ALL, deviceAffinity = "phone")
        val hub = LifeHub(db, store, { now }, "phone")
    }

    @Test
    fun templateServiceFeedsTheDayPlanAndCoachComparesActualVsTemplate() = runBlockingTest {
        val r = Rig(at(6))
        assertIs<LifeResult.Ok>(r.hub.service.addSlotTemplate("gym mon wed fri 07:00-08:00"))
        assertIs<LifeResult.Ok>(r.hub.service.addSlotTemplate("deep work weekdays 09:30-12:00"))
        val clash = assertIs<LifeResult.Rejected>(r.hub.service.addSlotTemplate("run mon 07:30-08:30"))
        assertEquals("overlaps:Gym", clash.reason)
        assertIs<LifeResult.Rejected>(r.hub.service.addSlotTemplate("gym sometime"))
        r.store.append(listOf(GoalsCommand.CreateHabit(Id("h-gym"), HabitSnapshot("Gym workout", durationMin = 60))), Actor.USER)
        val plans = DayPlanService(r.db, r.store, { r.now })
        assertEquals(2, plans.slotTemplates().size)
        plans.planToday("test")
        val gymBlock = r.db.vaultFlowQueries.selectActivePlanBlocksForDay(day.toString()).executeAsList().single { it.item_id == "h-gym" }
        assertEquals(at(7) to at(8), gymBlock.start_at to gymBlock.end_at, "the habit lands in its ideal-week slot")
        assertEquals(DayPlanner.REASON_TEMPLATE_PREFIX + "Gym", gymBlock.reason)

        // 08:30: gym slot over, workout logged at 08:10 → kept. Deep work not over yet → not due.
        r.now = at(8, 10)
        assertNotNull(r.hub.tryLog("gym 50 min"))
        r.now = at(8, 30)
        val d = r.hub.coach.day(day, r.now)
        assertEquals(Triple(1, 1, emptyList<String>()), Triple(d.slotsDue, d.slotsKept, d.slotsMissed))
        // 13:00: deep work over with no focus → missed, shows on the evening card and as tomorrow's suggestion.
        r.now = at(13)
        val d2 = r.hub.coach.day(day, r.now)
        assertEquals(Triple(2, 1, listOf("Deep work 09:30")), Triple(d2.slotsDue, d2.slotsKept, d2.slotsMissed))
        assertTrue(r.hub.coach.summaryLines(d2).any { it == "Ideal week: 1/2 slots kept, missed Deep work 09:30" }, r.hub.coach.summaryLines(d2).toString())
        assertEquals(2, r.hub.dashboard.insights(r.now).slotsDueWeek)

        // Remove → undoable, planner no longer sees it.
        val id = r.hub.dashboard.templates().first { it.label == "Gym" }.id
        assertIs<LifeResult.Ok>(r.hub.service.removeSlotTemplate(id))
        assertEquals(listOf("Deep work"), plans.slotTemplates().map { it.label })
    }

    @Test
    fun mainCaptureBoxLogsMealsAndWaterUndoAndProteinNudge() = runBlockingTest {
        var now = at(12, 30)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "phone_food", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val hub = LifeHub(db, ready.eventStore, { now }, "phone")
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L }, lifeRoute = { hub })
        suspend fun submit(text: String) {
            now += 60_000
            handler.handle(VaultFlowIntent.CaptureInputChanged(text))
            handler.handle(VaultFlowIntent.SubmitCapture())?.join()
        }
        submit("lunch 2 roti dal")
        val p = assertNotNull(runtime.uiState.value.undoPrompt)
        assertTrue(p.lifeLog && p.lifeEventIds.size == 2, p.toString())
        assertEquals("Logged lunch: 2 roti, dal (~380 kcal, 15 g protein, estimate).", p.label)
        assertTrue(db.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty(), "a meal never becomes a task")
        submit("2 glasses water")
        val today = hub.dashboard.foodToday(day)
        assertEquals(Triple(380, 15, 2), Triple(today.kcal, today.proteinG, today.water))
        // Undo the water from the snackbar.
        handler.handle(VaultFlowIntent.UndoLast(runtime.uiState.value.undoPrompt!!))?.join()
        assertEquals(0, hub.dashboard.foodToday(day).water)
        // Shopping notes stay Flow A items.
        submit("buy milk")
        assertEquals(1, db.vaultFlowQueries.selectActiveItems().executeAsList().size)

        // Targets are undoable wellbeing.limit.set under target.* and never show up as screen limits.
        assertIs<LifeResult.Ok>(hub.service.setTarget(LifeCommand.TARGET_PROTEIN, 90))
        assertEquals(90, hub.dashboard.foodToday(day).proteinTarget)
        assertTrue(hub.service.limits().isEmpty() && hub.dashboard.build(now).limits.isEmpty())
        assertIs<LifeResult.Rejected>(hub.service.setTarget(LifeCommand.TARGET_KCAL, 50))

        // 14:30: 15 g < 15? no → no nudge; undo the dal-free lunch… instead log nothing and check a low day.
        val rules = RulesEngine(db, ready.eventStore, { now }, NudgeSink { }, CoachRules.ALL, deviceAffinity = "phone")
        now = at(14, 30)
        assertTrue(hub.coach.realtimeSignals(now).none { it.signal.kind == CoachRules.SIG_LOW_PROTEIN }, "15 g is not below the 15 g floor")
        // Next day: breakfast only tea → 2 g protein by 14:30 → one low-protein nudge (rules engine, budgeted).
        val d2 = LocalDate(2027, 1, 5)
        now = at(8, d = d2)
        assertNotNull(hub.tryLog("breakfast tea"))
        now = at(14, 30, d2)
        val sig = hub.coach.realtimeSignals(now).single { it.signal.kind == CoachRules.SIG_LOW_PROTEIN }
        val firings = rules.onSignal(sig)
        assertEquals("nudged", firings.single().outcome)
        assertEquals("cooldown", rules.onSignal(hub.coach.realtimeSignals(now + 60_000).single { it.signal.kind == CoachRules.SIG_LOW_PROTEIN }).single().outcome)
        // Dashboard food series.
        val dash = hub.dashboard.insights(now)
        assertEquals(listOf(380, 70), dash.kcalWeek.takeLast(2))
        assertEquals(90, dash.proteinTarget)
    }
}
