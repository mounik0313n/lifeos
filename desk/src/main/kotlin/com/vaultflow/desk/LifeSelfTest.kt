package com.vaultflow.desk

import com.vaultflow.shared.engines.CoroutineAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.LifeDashboard
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.LifeService
import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --phase life` (id 111; 108–110 are taken by sync/sync-peer/ui): on the real file DB of a temp
 * profile and a fixed synthetic day (2027-01-04 IST): add a medication → Flow D reminders armed on the Desk
 * scheduler → fire + Done → `dose.taken` → adherence; quick logs (English + Tenglish) → fitness/skill minutes;
 * next morning → missed-dose card; evening → review card. Prints outcomes only (no names, no content).
 */
internal fun runLifeSelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    fun ist(d: Int, h: Int, m: Int = 0) = java.time.LocalDateTime.of(2027, 1, d, h, m).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
    val clock = longArrayOf(ist(4, 7))
    val store = EventStore(db, node = nodeId, clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.IO)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val steps = mutableListOf<String>()
    try {
        val scheduler = CoroutineAlarmScheduler(scope, { clock[0] }, onFire = { _, _ -> }, maxSleepMs = 1_000L)
        // Medication reminders have affinity "phone" (§7): this phase plays the phone engine on the Desk scheduler.
        val engine = ReminderEngine(db, store, scheduler, deviceAffinity = MedSchedule.REMINDER_AFFINITY, clockNowMs = { clock[0] })
        val hub = LifeHub(db, store, { clock[0] }, MedSchedule.REMINDER_AFFINITY, { id, t -> runBlocking { engine.armSingle(id, t) } })
        val service: LifeService = hub.service
        val coach: CoachEngine = hub.coach
        val dashboard: LifeDashboard = hub.dashboard
        val rules = RulesEngine(db, store, { clock[0] }, NudgeSink { }, CoachRules.ALL, deviceAffinity = DESK_AFFINITY)

        val med = service.addMedication(MedicationInput("Selftest med", "1 tab", "8:00, 21:00", pillsOnHand = 20))
        val medId = (med as? LifeResult.Ok)?.id ?: return@runBlocking fail("add_medication")
        val armed = db.vaultFlowQueries.selectAllLocalAlarms().executeAsList().map { it.reminder_id }.toSet()
        if (armed != setOf("med:$medId:0800", "med:$medId:2100")) return@runBlocking fail("armed=${armed.size}")
        steps += "armed=2"

        clock[0] = ist(4, 8)
        engine.onFired("med:$medId:0800", clock[0])
        clock[0] = ist(4, 8, 3)
        engine.markDone("med:$medId:0800")
        val taken = db.lifeQueries.selectDoseById("dose:$medId:${ist(4, 8)}").executeAsOneOrNull()?.status
        val seriesKept = db.vaultFlowQueries.selectReminderById("med:$medId:0800").executeAsOne().cancelled == 0L
        if (taken != "taken" || !seriesKept) return@runBlocking fail("done taken=$taken series=$seriesKept")
        steps += "done=taken"

        clock[0] = ist(4, 18)
        val logs = listOf(hub.handleCapture("gym ki vellanu 45 min"), hub.handleCapture("studied Kotlin 30 min"), hub.handleCapture("took my selftest tablet"))
        if (logs.any { it == null }) return@runBlocking fail("quick_log")
        steps += "logs=3"

        // Wave 2: offline food log + ideal-week template through the same hub.
        val meal = hub.handleCapture("dinner 2 roti dal")
        val slot = service.addSlotTemplate("gym mon wed fri 07:00-08:00")
        val kcal = coach.dayOf("2027-01-04", clock[0]).kcal
        val insights = dashboard.insights(clock[0])
        if (meal == null || slot !is com.vaultflow.shared.life.LifeResult.Ok || kcal != 380 || insights.kcalWeek.last() != 380 || dashboard.templates().size != 1) {
            return@runBlocking fail("wave2 meal=$meal slot=$slot kcal=$kcal")
        }
        steps += "food=380kcal slot=1"

        clock[0] = ist(4, 21, 45)
        val evening = coach.issueDueCards(clock[0])
        val day = coach.dayOf("2027-01-04", clock[0])
        if ("coach:evening_review:2027-01-04" !in evening || day.workoutMin != 45 || day.skillMin != 30) return@runBlocking fail("evening workout=${day.workoutMin} skill=${day.skillMin}")
        steps += "evening=ok"

        clock[0] = ist(5, 7)
        val morning = coach.issueDueCards(clock[0])
        val missedCard = "coach:missed_dose:2027-01-04:$medId" in morning
        val tick = coach.tick(rules, clock[0])
        val model = dashboard.build(clock[0])
        val adherence = model.meds.single().adherence7d
        // 08:00 taken; "took my … tablet" at 18:00 finds nothing due (21:00 is > 60 min ahead), so 21:00 stays unmarked.
        if (!missedCard || adherence != 50) return@runBlocking fail("morning missed=$missedCard adherence=$adherence")
        steps += "morning=${if (missedCard) "missed_card" else "no_missed"} adherence=$adherence rows=${model.rows.size} firings=${tick.firings.size}"
        println("DESK_SELFTEST_LIFE=PASS steps=$steps")
        0
    } catch (t: Throwable) {
        fail("${t::class.simpleName}")
    } finally {
        scope.cancel()
    }
}

private fun fail(why: String): Int {
    println("DESK_SELFTEST_LIFE=FAIL $why")
    return 1
}
