package com.vaultflow.shared

import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.LifeCapture
import com.vaultflow.shared.life.LifeCaptureIntent
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Life areas + Coach end to end (synthetic data): UI/service intent → EventStore → LifeProjector →
 * read model → Flow D reminders / CoachEngine / RulesEngine → observable reminders, cards, nudges.
 */
class LifeFlowE2ETest {
    private val day = LocalDate(2027, 1, 4) // Monday
    private fun at(h: Int, m: Int = 0, d: LocalDate = day) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))

    private class Alarms : PlatformAlarmScheduler {
        val armed = mutableMapOf<String, Long>()
        override fun canScheduleExactAlarms() = true
        override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun cancelAlarm(reminderId: String, requestCode: Int) { armed.remove(reminderId) }
    }

    private class Rig(start: Long) {
        var now = start
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { now })
        val alarms = Alarms()
        val engine = ReminderEngine(db, store, alarms, deviceAffinity = "phone", clockNowMs = { now })
        val nudges = mutableListOf<RuleNudge>()
        val rules = RulesEngine(db, store, { now }, NudgeSink { nudges += it }, CoachRules.ALL, deviceAffinity = "phone")
        val scheduled = mutableListOf<Pair<String, Long>>()
        val hub = LifeHub(db, store, { now }, "phone", { id, t -> scheduled += id to t })
        suspend fun armScheduled() { scheduled.forEach { (id, t) -> engine.armSingle(id, t) }; scheduled.clear() }
    }

    @Test
    fun medicationScheduleArmsRemindersDoneLogsDoseAndAdherence() = runBlockingTest {
        val r = Rig(at(7))
        val added = r.hub.service.addMedication(MedicationInput("Amlo BP", "5 mg", "8:00, 9pm", pillsOnHand = 30))
        val medId = assertIs<LifeResult.Ok>(added).id
        r.armScheduled()
        val am = "med:$medId:0800"
        val pm = "med:$medId:2100"
        assertEquals(mapOf(am to at(8), pm to at(21)), r.alarms.armed, "one recurring alarm per time of day")
        assertEquals("FREQ=DAILY", r.db.vaultFlowQueries.selectReminderById(am).executeAsOne().rrule)

        // 08:00 fires → series advances to tomorrow; Done = dose taken, series kept.
        r.now = at(8)
        assertTrue(r.engine.onFired(am, r.now))
        r.now = at(8, 5)
        r.engine.markDone(am)
        val amRow = r.db.vaultFlowQueries.selectReminderById(am).executeAsOne()
        assertEquals(0L, amRow.cancelled, "Done must not cancel the medication series")
        assertEquals(at(8, d = LocalDate(2027, 1, 5)), amRow.fire_at)
        assertEquals("taken", r.db.lifeQueries.selectDoseById("dose:$medId:${at(8)}").executeAsOne().status)

        // 21:00 fires, user snoozes, then marks the snooze Done → same 21:00 slot taken, snooze cancelled.
        r.now = at(21)
        assertTrue(r.engine.onFired(pm, r.now))
        val snooze = r.engine.snooze10m(pm, r.now)
        r.now = at(21, 10)
        assertTrue(r.engine.onFired(snooze, r.now))
        r.engine.markDone(snooze)
        assertEquals("taken", r.db.lifeQueries.selectDoseById("dose:$medId:${at(21)}").executeAsOne().status)
        assertEquals(1L, r.db.vaultFlowQueries.selectReminderById(snooze).executeAsOne().cancelled)

        // Next day: 08:00 skipped from the notification, 21:00 never marked.
        val d2 = LocalDate(2027, 1, 5)
        r.now = at(8, 2, d2)
        r.engine.markSkipped(am)
        assertEquals("skipped", r.db.lifeQueries.selectDoseById("dose:$medId:${at(8, d = d2)}").executeAsOne().status)
        r.now = at(23, 30, d2)
        val d = r.hub.coach.day(d2, r.now)
        assertEquals(2, d.dosesScheduled)
        assertEquals(0, d.dosesTaken)
        assertEquals(1, d.dosesMissed, "21:00 unmarked after the 2 h grace")
        val model = r.hub.dashboard.build(r.now)
        val med = model.meds.single()
        assertEquals(50, med.adherence7d, "2 taken of 4 counted (1 skipped, 1 missed)")
        assertEquals(28, med.left, "30 on hand - 2 taken")

        // Stop → reminders cancelled through Flow D.
        r.hub.service.stopMedication(medId)
        assertEquals(1L, r.db.vaultFlowQueries.selectReminderById(am).executeAsOne().cancelled)
        assertEquals(1L, r.db.vaultFlowQueries.selectReminderById(pm).executeAsOne().cancelled)
    }

    @Test
    fun missedDoseAndLowRefillGiveMorningCardsOnce() = runBlockingTest {
        val r = Rig(at(7))
        val medId = assertIs<LifeResult.Ok>(r.hub.service.addMedication(MedicationInput("Metro", "500 mg", "21:00", pillsOnHand = 3))).id
        val next = LocalDate(2027, 1, 5)
        r.now = at(6, 0, next)
        assertTrue(r.hub.coach.issueDueCards(r.now).isEmpty(), "no cards before 06:30")
        r.now = at(6, 45, next)
        val ids = r.hub.coach.issueDueCards(r.now)
        assertTrue("coach:missed_dose:2027-01-04:$medId" in ids, ids.toString())
        assertTrue(ids.any { it.startsWith("coach:low_refill:$medId") }, "3 doses = 3 days at 1/day → low")
        assertTrue(r.hub.coach.issueDueCards(r.now).isEmpty(), "idempotent: no duplicate cards")
        val card = r.db.lifeQueries.selectCardById("coach:missed_dose:2027-01-04:$medId").executeAsOne()
        assertTrue("21:00" in card.body && "doctor or pharmacist" in card.body)
        assertTrue(card.caps.contains("SENSOR:coach"), "coach cards are never USER-only (no planner context)")
        r.hub.service.dismissCard(card.id)
        assertTrue(r.hub.dashboard.build(r.now).cards.none { it.id == card.id })
    }

    @Test
    fun socialDuringDeepWorkNudgesWithinBudgetAndQuietHours() = runBlockingTest {
        val r = Rig(at(9))
        r.store.append(
            listOf(
                Command.CreateItem(Id("t1"), ItemSnapshot(kind = "task", title = "Write report")),
                Command.ProposePlan(day.toString(), "test", listOf(PlanBlockSnapshot(blockId = "b1", day = day.toString(), startAt = at(9), endAt = at(11), itemId = "t1", kind = "task")), emptyList(), emptyList()),
            ),
            Actor.USER,
        )
        fun usage(start: Long, min: Long) = RecordSignalCommand(
            Id("sig-u-$start"), "android.usage", SignalKinds.USAGE_APPS, start,
            buildJsonObject { put("window_start", start); put("window_end", start + 3_600_000L); put("apps", buildJsonObject { put("com.instagram.android", min); put("com.slack", 10) }) },
            start + 7 * 86_400_000L, "normal", listOf(CapSource("SENSOR:android.usage")),
        )
        r.store.append(listOf(usage(at(9), 35)), Actor.SYSTEM)
        r.now = at(10)
        val f = r.hub.coach.tick(r.rules, r.now).firings
        assertEquals("nudged", f.single { it.ruleId == CoachRules.DISTRACTION_IN_BLOCK }.outcome)
        assertTrue(r.nudges.single().title.startsWith("35 min on social during Write report"), r.nudges.single().title)
        // Cooldown: same block again 10 min later → no second nudge.
        r.now = at(10, 10)
        assertEquals("cooldown", r.hub.coach.tick(r.rules, r.now).firings.single { it.ruleId == CoachRules.DISTRACTION_IN_BLOCK }.outcome)
        // Over a user limit (social 30) → second nudge; then budget (3/day) and quiet hours hold.
        r.hub.service.setLimit("social", 30)
        assertEquals("nudged", r.hub.coach.tick(r.rules, r.now).firings.single { it.ruleId == CoachRules.OVER_LIMIT }.outcome)
        assertEquals(2, r.nudges.size)
        r.rules.mute(CoachRules.OVER_LIMIT)
        r.now = at(23)
        r.rules.unmute(CoachRules.OVER_LIMIT)
        val quiet = r.hub.coach.tick(r.rules, r.now).firings
        assertTrue(quiet.filter { it.ruleId == CoachRules.OVER_LIMIT }.all { it.outcome == "suppressed:quiet" || it.outcome == "cooldown" }, quiet.toString())
        assertEquals(2, r.nudges.size, "quiet hours: nothing posted")
        // Global budget (3/day, shared with every other rule): a day whose budget is used up gets no coach nudge.
        val d2 = LocalDate(2027, 1, 5)
        r.store.append(listOf(usage(at(11, d = d2), 40)), Actor.SYSTEM)
        r.now = at(12, d = d2)
        repeat(3) { r.db.workQueries.insertNudge("pre-$it", d2.toString(), "rule", "rule:other", null, r.now) }
        assertEquals("suppressed:budget", r.hub.coach.tick(r.rules, r.now).firings.single { it.ruleId == CoachRules.OVER_LIMIT }.outcome)
        assertEquals(2, r.nudges.size)
    }

    @Test
    fun eveningReviewNumbersAreCorrect() = runBlockingTest {
        val r = Rig(at(8))
        val medId = assertIs<LifeResult.Ok>(r.hub.service.addMedication(MedicationInput("Vit D", "", "9:00"))).id
        r.now = at(9, 30)
        assertIs<LifeResult.Ok>(r.hub.service.recordDose(medId, at(9), true))
        assertEquals("Logged 45 min gym.", r.hub.handleCapture("gym ki vellanu 45 min"))
        assertEquals("Logged 30 min Kotlin.", r.hub.handleCapture("studied Kotlin 30 min"))
        assertEquals("Logged 20 min Kotlin.", r.hub.handleCapture("Kotlin chadivanu 20 min"))
        assertNull(r.hub.handleCapture("remind me to call mom at 5"), "ordinary capture is not a life log")
        r.store.append(
            listOf(
                RecordSignalCommand(Id("sig-h"), "android.health", SignalKinds.HEALTH_DAILY, at(9),
                    buildJsonObject { put("day", day.toString()); put("steps", 8123); put("sleep_min", 412) }, at(9) + 7 * 86_400_000L, "health",
                    listOf(CapSource("SENSOR:android.health"))),
            ),
            Actor.SYSTEM,
        )
        r.now = at(21, 45)
        val ids = r.hub.coach.issueDueCards(r.now)
        val card = r.db.lifeQueries.selectCardById("coach:evening_review:$day").executeAsOne()
        assertTrue("coach:evening_review:$day" in ids)
        val body = card.body
        assertTrue("Health: slept 6h52, 8123 steps" in body, body)
        assertTrue("Meds: 1/1 taken" in body, body)
        assertTrue("Fitness: 45 min" in body, body)
        assertTrue("Skills: Kotlin 50 min" in body, body)
        assertTrue(body.lines().last().startsWith("Tomorrow: "), body)
        val d = r.hub.coach.day(day, r.now)
        assertEquals(45, d.workoutMin)
        assertEquals(50, d.skillMin)
    }

    @Test
    fun deskAddedMedicationRingsOnThePhone() = runBlockingTest {
        val r = Rig(at(7))
        val desk = mutableListOf<String>()
        val deskHub = LifeHub(r.db, r.store, { r.now }, "desk", { id, _ -> desk += id })
        val medId = assertIs<LifeResult.Ok>(deskHub.service.addMedication(MedicationInput("Demo med", "1 tab", "8:00"))).id
        val row = r.db.vaultFlowQueries.selectReminderById("med:$medId:0800").executeAsOne()
        assertEquals("phone", row.device_affinity, "§7: medication reminders ring on the phone")
        assertTrue(desk.isEmpty(), "Desk never arms a phone-affinity alarm")
        r.engine.rearmAll(r.now) // phone: start / Guardian re-arm after sync
        assertEquals(at(8), r.alarms.armed["med:$medId:0800"])
    }

    @Test
    fun mainCaptureBoxLogsLifeEntriesAndUndoRevertsThem() = runBlockingTest {
        var now = at(18)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "phone_life", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val hub = LifeHub(db, ready.eventStore, { now }, "phone")
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L }, lifeRoute = { hub })
        suspend fun submit(text: String) {
            now += 60_000
            handler.handle(VaultFlowIntent.CaptureInputChanged(text))
            handler.handle(VaultFlowIntent.SubmitCapture())?.join()
        }
        submit("gym ki vellanu 45 min")
        val prompt = assertNotNull(runtime.uiState.value.undoPrompt)
        assertTrue(prompt.lifeLog && prompt.lifeEventIds.size == 1, prompt.toString())
        assertEquals("Logged 45 min gym.", prompt.label)
        assertTrue(db.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty(), "a life log never becomes a task")
        assertEquals(45, hub.coach.day(day, now).workoutMin)
        // Undo from the snackbar reverts the log (life.log.removed).
        handler.handle(VaultFlowIntent.UndoLast(prompt))?.join()
        assertEquals(0, hub.coach.day(day, now).workoutMin, "undone log no longer counts")
        // Everything else is unchanged Flow A: a dose with no medication and a plain task become items.
        submit("took my BP tablet")
        submit("call the plumber tomorrow")
        val titles = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.title }
        assertEquals(2, titles.size, titles.toString())
    }

    @Test
    fun captureParserEnglishAndTenglish() {
        assertEquals(LifeCaptureIntent.Workout("gym", 45), LifeCapture.parse("gym ki vellanu 45 min"))
        assertEquals(LifeCaptureIntent.Workout("run", 30), LifeCapture.parse("ran 5k in 30 mins"))
        assertEquals(LifeCaptureIntent.Workout("yoga", 90), LifeCapture.parse("yoga chesanu 1.5 hours"))
        assertEquals(LifeCaptureIntent.Skill("kotlin", 30), LifeCapture.parse("Kotlin chadivanu 30 min"))
        assertEquals(LifeCaptureIntent.Skill("guitar", 60), LifeCapture.parse("practiced guitar for 1 hr"))
        assertEquals(LifeCaptureIntent.Dose("bp"), LifeCapture.parse("took my BP tablet"))
        assertEquals(LifeCaptureIntent.Dose("bp"), LifeCapture.parse("BP tablet vesukunna"))
        for (no in listOf("buy tablets", "remind me to take my tablet at 9", "meeting 30 min", "what is my BP?", "call gym 10 min")) {
            assertNull(LifeCapture.parse(no), no)
        }
        assertNotNull(LifeCapture.parse("walked 20 min"))
    }
}
