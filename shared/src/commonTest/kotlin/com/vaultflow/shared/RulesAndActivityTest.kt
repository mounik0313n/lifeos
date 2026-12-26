package com.vaultflow.shared

import com.vaultflow.shared.activity.ActivityActor
import com.vaultflow.shared.activity.ActivityCategory
import com.vaultflow.shared.activity.ActivityFilter
import com.vaultflow.shared.activity.ActivityFormatter
import com.vaultflow.shared.activity.ActivityLookups
import com.vaultflow.shared.activity.ActivityService
import com.vaultflow.shared.activity.HealthState
import com.vaultflow.shared.activity.LogEvent
import com.vaultflow.shared.connectors.RecordedSignal
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleActions
import com.vaultflow.shared.rules.RuleDevices
import com.vaultflow.shared.rules.RuleEditResult
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RuleSignal
import com.vaultflow.shared.rules.RuleTemplates
import com.vaultflow.shared.rules.RuleValidator
import com.vaultflow.shared.rules.RuleWords
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.rules.UserRuleCompiler
import com.vaultflow.shared.rules.UserRuleFold
import com.vaultflow.shared.rules.UserRuleService
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.ActivityController
import com.vaultflow.shared.ui.RulesController
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Owner rules + Activity log (owner decision 2026-12-26) end to end through the REAL path:
 * Rules UI intent (RulesController) → UserRuleService → EventStore (`rule.*`, USER, undoable) → fold → RulesEngine
 * (synthetic read-model facts / signals, same gates + budget) → nudge card / task event / approval → ActivityService
 * → ActivityController state. Fakes only at the boundaries: clock and notification sink. Synthetic data only.
 */
class RulesAndActivityTest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m)) // Dec 2026: 25 = Fri, 27 = Sun

    private class Env(
        val db: VaultFlowDatabase,
        val store: EventStore,
        val engine: RulesEngine,
        val svc: UserRuleService,
        val activity: ActivityService,
        val posted: MutableList<RuleNudge>,
        val clock: LongArray,
        val device: String,
    ) {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        fun controller() = RulesController(scope, { DbState.Ready(db, store) }, { engine }, { clock[0] }, device)
        fun log() = ActivityController(scope, { activity })
    }

    private fun env(start: Long, device: String = RuleDevices.PHONE, node: String = "phone01"): Env {
        val clock = longArrayOf(start)
        val db = createTestDatabase()
        val store = EventStore(db, node = node, clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.Unconfined)
        val posted = mutableListOf<RuleNudge>()
        val engine = RulesEngine(db, store, { clock[0] }, NudgeSink { posted += it }, DefaultRules.ALL, deviceAffinity = device)
        return Env(db, store, engine, UserRuleService(db, store) { clock[0] }, ActivityService(db, store, { clock[0] }, device) { engine.views() }, posted, clock, device)
    }

    private suspend fun Env.addTask(title: String, dueAt: Long?, caps: List<CapSource> = listOf(CapSource.USER)): String {
        val id = Id.uuidv7(clock[0])
        store.append(listOf(Command.CreateItem(id, ItemSnapshot(kind = "task", title = title, dueAt = dueAt), caps)), com.vaultflow.shared.model.Actor.USER)
        return id.value
    }

    private fun Env.eventTypes() = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().map { it.type }

    @Test
    fun builderToEventsToEngineToActivity() = runBlockingTest {
        val e = env(ist(25, 10))
        val ui = e.controller()
        // UI intent: quick start "Overdue sweep" → save → one USER rule.created event.
        ui.newRule("overdue_sweep")
        assertEquals("Overdue sweep", ui.state.value.draft?.spec?.title)
        ui.saveDraft()
        assertNull(ui.state.value.draft, "builder closes after save")
        val rule = e.svc.list().single()
        assertEquals(RuleSignal.TASK_OVERDUE.id, rule.spec.whenKind)
        assertEquals(listOf("rule.created"), e.eventTypes())
        assertEquals("[\"USER\"]", e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().single().caps)

        // Dry run with no overdue task: would not fire, and writes nothing.
        ui.test(rule.id)
        val dry = assertNotNull(ui.state.value.tests[rule.id])
        assertFalse(dry.wouldAct)
        assertTrue("not_matching" in dry.blockers)
        assertEquals(listOf(RuleSignal.TASK_OVERDUE.key to "0"), dry.facts)
        assertEquals(listOf("rule.created"), e.eventTypes())

        // Synthetic overdue task → time tick → quiet card (no notification, no budget) + firing count.
        e.addTask("Pay bill", dueAt = ist(24, 18))
        e.clock[0] = ist(25, 11)
        val firings = e.engine.onTimeTick()
        assertEquals("card", firings.single { it.ruleId == rule.id }.outcome)
        assertTrue(e.posted.isEmpty(), "a quiet nudge never posts a notification")
        assertEquals(0, e.engine.nudgesToday())
        val card = e.engine.cards().single()
        assertEquals("Overdue sweep", card.title)
        assertEquals("Some tasks are past due. Pick one, or move them.", card.text)
        ui.refresh()
        val view = ui.state.value.rules.single { it.id == rule.id }
        assertEquals(1L, view.firesThisWeek)
        assertTrue(view.isUser && view.enabled && view.runsHere)

        // Cooldown: once a day.
        e.clock[0] = ist(25, 12)
        assertEquals("cooldown", e.engine.onTimeTick().single { it.ruleId == rule.id }.outcome)

        // Activity: readable rows, owner titles, rule firing with the owner's own words, no ids / JSON.
        val log = e.log()
        log.refresh(UiLang.EN)
        val rows = log.state.value.view.days.flatMap { it.rows }
        val texts = rows.map { it.text }
        assertTrue("Created the rule “Overdue sweep”" in texts, texts.toString())
        assertTrue("Added “Pay bill”" in texts, texts.toString())
        val fired = rows.single { it.text == "Rule “Overdue sweep” fired" }
        assertEquals(ActivityActor.RULE, fired.actor)
        assertEquals("Some tasks are past due. Pick one, or move them.", fired.detail)
        assertTrue(rows.none { r -> r.text.contains(rule.id) || r.text.contains("{") || r.who.contains("vf", ignoreCase = true) })
        assertEquals("Today", log.state.value.view.days.first().label)
        // Filters + search.
        log.setFilter(ActivityFilter.RULES)
        assertTrue(log.state.value.view.days.flatMap { it.rows }.all { it.category == ActivityCategory.RULES })
        log.setFilter(ActivityFilter.ALL)
        log.setQuery("pay bill")
        assertEquals(listOf("Added “Pay bill”"), log.state.value.view.days.flatMap { it.rows }.map { it.text })

        // Toggle off (undoable event) → the engine skips it.
        ui.setEnabled(view, false)
        assertEquals("rule.enabled.set", e.eventTypes().last())
        e.clock[0] = ist(26, 11)
        assertTrue(e.engine.onTimeTick().none { it.ruleId == rule.id }, "a disabled rule is not evaluated")
        ui.undoLast()
        assertTrue(e.svc.list().single().enabled, "undo turns it back on")

        // Delete from the builder list, then Undo from the Activity log.
        ui.delete(rule.id)
        assertTrue(e.svc.list().isEmpty())
        log.setQuery("")
        log.refresh(UiLang.EN)
        val del = log.state.value.view.days.flatMap { it.rows }.first { it.text == "Deleted the rule “Overdue sweep”" }
        assertTrue(del.undoIds.isNotEmpty())
        log.undo(del)
        assertEquals("Overdue sweep", e.svc.list().single().spec.title)
        assertTrue(log.state.value.view.days.flatMap { it.rows }.first { it.key == del.key }.undone)
    }

    /** Owner decision (2026-12-26): the phone arms one wake-up at the next time-rule moment, so time rules fire on time. */
    @Test
    fun timeRuleNextWakeUpIsItsOwnTimeAndMovesToTomorrowAfterFiring() = runBlockingTest {
        val e = env(ist(25, 10))
        val engine = RulesEngine(e.db, e.store, { e.clock[0] }, NudgeSink { e.posted += it }, emptyList(), deviceAffinity = RuleDevices.PHONE)
        assertNull(engine.nextTimeTriggerAt(), "no time rule = no wake-up")
        e.svc.create(RuleSpec("Walk", "time", atMin = 18 * 60, action = RuleActions.REMIND, text = "Walk now", runsOn = RuleDevices.PHONE))
        e.svc.create(RuleSpec("Laptop", "time", atMin = 11 * 60, action = RuleActions.REMIND, text = "Stand up", runsOn = RuleDevices.DESK))
        e.svc.create(RuleSpec("Overdue", RuleSignal.TASK_OVERDUE.id, threshold = 1, action = RuleActions.NUDGE, text = "t", runsOn = RuleDevices.PHONE))
        assertEquals(ist(25, 18), engine.nextTimeTriggerAt(), "only this device's time rules; fact rules use the tick")

        // The wake-up fires at 18:00 → the rule acts at once (not up to 15 min late) → next is tomorrow 18:00.
        val walkId = e.svc.list().single { it.spec.title == "Walk" }.id
        e.clock[0] = ist(25, 18)
        val f = engine.onTimeTick().single { it.ruleId == walkId }
        assertTrue(f.outcome != "no_match" && f.outcome != "cooldown", f.outcome)
        assertEquals(1, e.posted.size, "one notification, inside the budget")
        assertEquals(ist(26, 18), engine.nextTimeTriggerAt())
        e.clock[0] = ist(25, 18, 30)
        assertTrue(engine.onTimeTick().none { it.ruleId == walkId }, "once per day")
        assertEquals(ist(26, 18), engine.nextTimeTriggerAt())

        // Next morning: still today's 18:00; a rule edited to an earlier time moves the wake-up.
        e.clock[0] = ist(26, 9)
        assertEquals(ist(26, 18), engine.nextTimeTriggerAt())
        val walk = e.svc.list().single { it.spec.title == "Walk" }
        e.svc.update(walk.id, walk.spec.copy(atMin = 12 * 60))
        assertEquals(ist(26, 12), engine.nextTimeTriggerAt())
    }

    @Test
    fun taskAndHabitActionsGoThroughTheGates() = runBlockingTest {
        val e = env(ist(27, 17, 30)) // Sunday
        val task = assertIs<RuleEditResult.Done>(e.svc.create(RuleTemplates.of("weekly_review")!!.spec(RuleDevices.PHONE)))
        val habit = assertIs<RuleEditResult.Done>(
            e.svc.create(RuleSpec("Low energy", RuleSignal.LOW_ENERGY.id, threshold = 2, action = RuleActions.HABIT, text = "10 minute walk", cooldownMin = 180, runsOn = RuleDevices.PHONE)),
        )
        // Not yet 18:00 → nothing.
        assertTrue(e.engine.onTimeTick().none { it.ruleId == task.ruleId })
        e.clock[0] = ist(27, 18, 5)
        val f = e.engine.onTimeTick().single { it.ruleId == task.ruleId }
        assertEquals("tool:allow+card", f.outcome)
        val item = e.db.vaultFlowQueries.selectActiveItems().executeAsList().single()
        assertEquals("Weekly review", item.title)
        val ev = e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().last { it.type == "item.created" }
        assertEquals("rule:${task.ruleId}", ev.actor)
        assertEquals("[\"USER\"]", ev.caps)

        // Low energy check-in (synthetic) → habit SUGGESTED: queued for approval, nothing created.
        e.store.append(listOf(Command.RecordCheckin(Id.uuidv7(e.clock[0]), "energy", 1, e.clock[0])), com.vaultflow.shared.model.Actor.USER)
        e.clock[0] = ist(27, 18, 20)
        val h = e.engine.onTimeTick().single { it.ruleId == habit.ruleId }
        assertEquals("tool:ask+card", h.outcome)
        assertNotNull(h.actionId)
        assertEquals("create_habit", e.db.vaultFlowQueries.selectPendingActions().executeAsList().single().tool)
        assertTrue(e.db.goalsQueries.selectVisibleHabits().executeAsList().isEmpty(), "suggest = ask first")

        // Activity shows the rule as the actor of the new task, and the approval request.
        val rows = e.activity.view(UiLang.EN).days.flatMap { it.rows }
        val added = rows.first { it.text == "Added “Weekly review”" }
        assertEquals(ActivityActor.RULE, added.actor)
        assertEquals("Rule · Weekly review", added.who)
        assertTrue(rows.any { it.text == "Asked for your OK on a change" })
    }

    @Test
    fun deviceAffinityDriftSignalAndValidation() = runBlockingTest {
        val phone = env(ist(25, 10))
        // A laptop-only signal is forced to the laptop and never evaluated on the phone.
        assertEquals("device", RuleValidator.check(RuleSpec("x", RuleSignal.LAPTOP_DRIFT.id, threshold = 15, action = RuleActions.REMIND, text = "t", runsOn = RuleDevices.PHONE)))
        val ui = phone.controller()
        ui.newRule("back_to_plan")
        assertEquals(RuleDevices.DESK, ui.state.value.draft!!.spec.runsOn)
        ui.saveDraft()
        val r = phone.svc.list().single()
        assertTrue(phone.engine.activeRules().none { it.id == r.id }, "desk rule is not active on the phone")
        assertFalse(phone.engine.views().single { it.id == r.id }.runsHere)
        assertEquals(listOf("other_device", "not_matching"), phone.engine.dryRun(r.id)!!.blockers.filter { it != "cooldown" })

        // The same events on Desk: the drift signal fires it (a notification, budgeted).
        val desk = env(ist(25, 10), device = RuleDevices.DESK, node = "desk01")
        val created = assertIs<RuleEditResult.Done>(desk.svc.create(r.spec))
        val sig = RecordedSignal(
            Signal(Id.uuidv7(desk.clock[0]), "desk.work", SignalKinds.WORK_DRIFT, desk.clock[0], JsonObject(mapOf("distraction_min" to JsonPrimitive(20), "app" to JsonPrimitive("Video")))),
            listOf(CapSource("SENSOR:desk.work")),
        )
        val fired = desk.engine.onSignal(sig).single { it.ruleId == created.ruleId }
        assertEquals("nudged", fired.outcome)
        assertEquals(r.spec.text, desk.posted.single { it.ruleId == created.ruleId }.text)
        assertTrue(desk.engine.nudgesToday() >= 1)

        // Validation codes for the builder.
        assertEquals("title", RuleValidator.check(RuleSpec(" ", "time", action = RuleActions.REMIND, text = "t")))
        assertEquals("text", RuleValidator.check(RuleSpec("a", "time", action = RuleActions.REMIND, text = "")))
        assertEquals("threshold", RuleValidator.check(RuleSpec("a", RuleSignal.SCREEN_TIME.id, threshold = 1, action = RuleActions.REMIND, text = "t")))
        assertEquals("window", RuleValidator.check(RuleSpec("a", RuleSignal.TASK_OVERDUE.id, threshold = 1, fromMin = 600, toMin = 500, action = RuleActions.NUDGE, text = "t")))
        assertEquals("cooldown", RuleValidator.check(RuleSpec("a", "time", action = RuleActions.REMIND, text = "t", cooldownMin = 5)))
        assertNull(RuleValidator.check(RuleSpec("a", "time", days = listOf(1, 5), action = RuleActions.REMIND, text = "t")))
        for (t in RuleTemplates.ALL) assertNull(RuleValidator.check(t.spec(RuleDevices.DESK)), t.id)
    }

    @Test
    fun foldUndoConflictAndReplay() = runBlockingTest {
        val e = env(ist(25, 9))
        val base = RuleSpec("Walk", "time", atMin = 18 * 60, action = RuleActions.REMIND, text = "Walk now", runsOn = RuleDevices.PHONE)
        val id = assertIs<RuleEditResult.Done>(e.svc.create(base)).ruleId
        val u1 = assertIs<RuleEditResult.Done>(e.svc.update(id, base.copy(text = "Walk 20 min")))
        e.clock[0] += 1000
        assertIs<RuleEditResult.Done>(e.svc.update(id, base.copy(text = "Walk 30 min")))
        // Undo of the first edit conflicts (the text changed since) and is refused.
        val out = e.store.append(listOf(Command.Undo(Id(u1.eventIds.single()))), com.vaultflow.shared.model.Actor.USER).single()
        assertIs<AppendOutcome.Conflict>(out)
        assertEquals("Walk 30 min", e.svc.list().single().spec.text)
        assertIs<RuleEditResult.Invalid>(e.svc.update(id, base.copy(text = "Walk 30 min")), "unchanged")
        // A toggle keeps the latest spec; the fold is deterministic over the log.
        e.svc.setEnabled(id, false)
        val folded = UserRuleFold.read(e.db).single()
        assertFalse(folded.enabled)
        assertEquals("Walk 30 min", folded.spec.text)
        assertEquals(folded, UserRuleFold.fold(UserRuleFold.records(e.db)).single())
        // rebuildProjections() has nothing to wipe for rules (no table): the fold is unchanged.
        e.store.rebuildProjections()
        assertEquals(folded, UserRuleFold.read(e.db).single())
        // Compiles to the engine's Rule with the weekday / time conditions.
        val compiled = UserRuleCompiler.compile(folded.copy(enabled = true, spec = folded.spec.copy(days = listOf(1, 2))))!!
        assertIs<com.vaultflow.shared.rules.RuleTrigger.AtTime>(compiled.trigger)
        assertEquals(24 * 60 * 60_000L, compiled.cooldownMs)
    }

    @Test
    fun activityFormattingIsPlainAndProvenanceSafe() {
        val now = ist(25, 20)
        val l = ActivityLookups(UiLang.EN, "desk01", "desk", now, userTitle = { ent, id -> if (ent == "item" && id == "i-user") "Call amma" else null })
        fun ev(id: String, at: Long, payload: com.vaultflow.shared.events.EventPayload, actor: String = "user", node: String = "desk01", caps: List<CapSource> = listOf(CapSource.USER), entityId: String = "i-user") =
            LogEvent(id, at, node, payload.typeName, "item", entityId, payload, actor, caps)

        val user = ActivityFormatter.row(ev("e1", now, ItemCreatedPayload(ItemSnapshot("task", "Pay bill"))), l)!!
        assertEquals("Added “Pay bill”", user.text)
        assertEquals(ActivityActor.YOU, user.actor)
        assertEquals(listOf("e1"), user.undoIds)
        // Untrusted provenance: never the title.
        val notif = ActivityFormatter.row(ev("e2", now, ItemCreatedPayload(ItemSnapshot("task", "Send OTP to x")), actor = "system", caps = listOf(CapSource.notif("com.demo"))), l)!!
        assertEquals("Added an item from outside content", notif.text)
        assertEquals("Saathi", notif.who)
        val done = ActivityFormatter.row(ev("e3", now, ItemUpdatedPayload(mapOf("status" to FieldChange(JsonPrimitive("open"), JsonPrimitive("done"))))), l)!!
        assertEquals("Finished “Call amma”", done.text)
        val unknown = ActivityFormatter.row(ev("e4", now, ItemUpdatedPayload(mapOf("title" to FieldChange(JsonPrimitive("a"), JsonPrimitive("b")))), entityId = "i-other"), l)!!
        assertEquals("Renamed a task", unknown.text)
        // Three plan moves by Saathi within minutes collapse into one row.
        val moves = (0 until 3).map { i -> ActivityFormatter.row(ev("p$i", now - i * 60_000L, PlanBlockUpdatedPayload(mapOf("start_at" to FieldChange(JsonPrimitive(1), JsonPrimitive(2)))), actor = "system", entityId = "b$i"), l)!! }
        val grouped = ActivityFormatter.group(moves, l)
        assertEquals(1, grouped.size)
        assertEquals("Re-planned 3 blocks", grouped.single().text)
        assertEquals(3, grouped.single().undoIds.size)
        // A burst from the phone becomes one sync row.
        val phone = (0 until 4).map { i -> ActivityFormatter.row(ev("x$i", now - 3_600_000L - i * 1000L, ItemCreatedPayload(ItemSnapshot("task", "T$i")), node = "phone01"), l)!! }
        val burst = ActivityFormatter.group(phone, l).single()
        assertEquals("4 changes came from your phone", burst.text)
        assertEquals(ActivityActor.OTHER_DEVICE, burst.actor)
        assertEquals("Your phone", burst.who)
        // Check-ins: only energy is "N of 5" (device pass: a 10-min break showed as "energy 10 of 5").
        val ci = { kind: String, v: Int -> ActivityFormatter.row(ev("c-$kind", now, com.vaultflow.shared.events.CheckinRecordedPayload(kind, v, now)), l)!!.text }
        assertEquals("Checked in: energy 4 of 5", ci("energy", 4))
        assertEquals("Took a 10-min break", ci("break", 10))
        assertEquals("Checked in", ci("mood", 7))
        val breaks = (0 until 3).map { i -> ActivityFormatter.row(ev("b$i", now - i * 1000L, com.vaultflow.shared.events.CheckinRecordedPayload("break", 10, now)), l)!! }
        assertEquals("Took 3 breaks", ActivityFormatter.group(breaks, l).single().text, "a burst of breaks is one row")
        // Hidden: signals and money never appear.
        assertNull(ActivityFormatter.row(ev("s", now, com.vaultflow.shared.events.SignalRecordedPayload("x", "usage.apps", now, JsonObject(emptyMap()), now)), l))
        // Days + Telugu.
        val days = ActivityFormatter.days(listOf(user, user.copy(key = "old", at = ist(23, 9))), l)
        assertEquals(listOf("Today", "Wednesday, 23 December"), days.map { it.label })
        val te = ActivityLookups(UiLang.TE, "desk01", "desk", now)
        assertEquals("“Pay bill” జోడించారు", ActivityFormatter.row(ev("e1", now, ItemCreatedPayload(ItemSnapshot("task", "Pay bill"))), te)!!.text)
    }

    @Test
    fun systemHealthAndWords() = runBlockingTest {
        val e = env(ist(25, 10))
        val health = e.activity.view().health.associateBy { it.key }
        assertEquals(HealthState.OK, health.getValue("checks").state)
        assertEquals("All checks passing", health.getValue("checks").detail)
        assertEquals(HealthState.NONE, health.getValue("sync").state)
        assertEquals(HealthState.NONE, health.getValue("night").state)
        e.db.guardianQueries.insertIncident("inc1", "fp", "reminders", "warn", ist(25, 9))
        e.db.vaultFlowQueries.upsertSyncPeer("desk01", "00", null, null, ist(23, 9))
        val h2 = e.activity.view().health.associateBy { it.key }
        assertEquals(HealthState.ATTENTION, h2.getValue("checks").state)
        assertEquals("1 problems open", h2.getValue("checks").detail)
        assertEquals(HealthState.ATTENTION, h2.getValue("sync").state)
        val rows = e.activity.view(filter = ActivityFilter.SYSTEM).days.flatMap { it.rows }
        assertEquals("Found a problem with reminders", rows.single().text)
        assertTrue(rows.single().attention)

        // Plain-words summaries (EN + HI).
        val walk = RuleTemplates.of("evening_walk")!!.spec(RuleDevices.PHONE)
        assertEquals("Every day · 18:30 → Remind me: “Time for a 20 minute walk.”", RuleWords.summary(walk, UiLang.EN))
        val sweep = RuleTemplates.of("overdue_sweep")!!.spec(RuleDevices.PHONE)
        assertTrue(RuleWords.summary(sweep, UiLang.EN).startsWith("A task is overdue (1 or more) · Daytime → Quiet nudge"))
        assertTrue(RuleWords.summary(walk, UiLang.HI).contains("हर दिन"))
        assertEquals("Mon, Fri", RuleWords.daysLabel(listOf(5, 1), UiLang.EN))
    }
}
