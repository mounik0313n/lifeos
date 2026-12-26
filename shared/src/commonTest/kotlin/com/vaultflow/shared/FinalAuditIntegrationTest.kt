package com.vaultflow.shared

import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.NextBestAction
import com.vaultflow.shared.health.HealthController
import com.vaultflow.shared.health.HealthRoutines
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.life.LifeResult
import com.vaultflow.shared.life.MedicationInput
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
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

/**
 * Final end-to-end audit 2026-12-26: cross-lane flows through the REAL runtime (synthetic data only).
 * Fakes only at true boundaries (clock, OS alarm).
 */
class FinalAuditIntegrationTest {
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

    /** Capture box order: health vital → life log → food log → ordinary task; no parser steals another's capture. */
    @Test
    fun captureBoxRoutesHealthLifeFoodAndTasksWithoutConflicts() = runBlockingTest {
        var now = at(13)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "desk_audit", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val hub = LifeHub(db, ready.eventStore, { now }, "desk")
        val health = HealthController(runtime, scope, { now }, "desk")
        val handler = VaultFlowIntentHandler(runtime, scope, nanoTime = { 0L }, lifeRoute = { hub }, healthQuickLog = health::quickLogFromCapture)
        suspend fun submit(text: String) {
            now += 60_000
            handler.handle(VaultFlowIntent.CaptureInputChanged(text))
            handler.handle(VaultFlowIntent.SubmitCapture())?.join()
        }
        fun items() = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.title }

        submit("bp 130/85")
        assertEquals(1, db.healthQueries.selectAllHealthRecords().executeAsList().count { it.deleted == 0L }, "bp → one vital")
        submit("gym 45 min")
        assertEquals(1, db.lifeQueries.selectAllLifeLogs().executeAsList().count { it.deleted == 0L }, "gym → one life log")
        submit("lunch 2 roti dal")
        assertEquals(2, db.lifeQueries.selectAllFoodLogs().executeAsList().count { it.deleted == 0L }, "lunch → two food rows (roti, dal)")
        assertTrue(items().isEmpty(), "no log became a task: ${items()}")

        // Ordinary captures still become items (nothing above claims them).
        for (t in listOf("buy milk", "call doctor about bp tomorrow", "pay rent", "milk", "order biryani tonight")) submit(t)
        // Typo "bp 310/85": first Add asks (text stays in the box, nothing stored); Add again saves it as a task.
        submit("bp 310/85")
        assertEquals(5, items().size, items().toString())
        assertEquals("bp 310/85", runtime.uiState.value.captureInput)
        submit("bp 310/85")
        assertEquals(1, db.healthQueries.selectAllHealthRecords().executeAsList().count { it.deleted == 0L }, "no new vital from tasks / typos")
        assertEquals(1, db.lifeQueries.selectAllLifeLogs().executeAsList().count { it.deleted == 0L })
        assertEquals(2, db.lifeQueries.selectAllFoodLogs().executeAsList().count { it.deleted == 0L }, "no new food row from 'buy milk' / 'milk'")
        assertEquals(6, items().size, items().toString())
    }

    /** Guide next-best-action sees medication doses due, the current ideal-week slot, and Close-the-day pins. */
    @Test
    fun guideNextBestActionIncludesMedsSlotsAndPinnedTasks() = runBlockingTest {
        var now = at(8, 0)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "desk_audit", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val hub = LifeHub(db, ready.eventStore, { now }, "desk")
        assertIs<LifeResult.Ok>(hub.service.addMedication(MedicationInput("Synthetic tablet", "5 mg", "09:00")))
        assertIs<LifeResult.Ok>(hub.service.addSlotTemplate("gym mon tue wed thu fri sat sun 09:00-10:00"))
        ready.eventStore.append(
            listOf(
                Command.CreateItem(Id("audit-pinned"), ItemSnapshot("task", "Pinned synthetic task")),
                Command.CreateItem(Id("audit-plain"), ItemSnapshot("task", "Plain synthetic task")),
            ),
            Actor.USER,
        )
        val guide = runtime.guideService()
        guide.pinTop(day, listOf("audit-pinned"))

        now = at(9, 20)
        val snap = guide.snapshot(now)
        val dose = assertNotNull(snap.meds.singleOrNull(), "dose due 09:00 reaches the Guide: ${snap.meds}")
        assertEquals("Synthetic tablet 5 mg", dose.label)
        assertTrue(snap.slots.any { it.label.contains("gym", ignoreCase = true) }, "gym slot reaches the Guide: ${snap.slots}")
        assertTrue(snap.tasks.single { it.id == "audit-pinned" }.pinned)
        val ranking = NextBestAction.rank(snap)
        assertEquals(GuideKind.MED, ranking.primary.kind, "a dose 20 min late outranks everything: ${ranking.all.map { it.key }}")
        assertTrue(ranking.all.any { it.kind == GuideKind.SLOT })
        val pinned = ranking.all.indexOfFirst { it.itemId == "audit-pinned" }
        val plain = ranking.all.indexOfFirst { it.itemId == "audit-plain" }
        assertTrue(pinned in 0 until plain || plain < 0, "pinned task ranks above the unpinned one: ${ranking.all.map { it.key }}")

        // Ask "what now" (EN / Telugu) → deterministic Guide answer (no model) naming the due dose.
        for (q in listOf("what should I do now?", "nenu ippudu emi cheyyali")) {
            val run = runtime.runAgentRequest(q)
            assertTrue("${run.reply}".contains("Synthetic tablet"), "$q → ${run.outcome}: ${run.reply}")
        }

        // Taken from the Guide → one dose event → the Guide stops asking.
        assertTrue(guide.markMedTaken(dose.id))
        assertTrue(guide.snapshot(now).meds.single().taken)
        assertTrue(NextBestAction.rank(guide.snapshot(now)).all.none { it.kind == GuideKind.MED })
    }

    /** Known bug from the health lane: a condition routine's notification Done must NOT end the daily series. */
    @Test
    fun healthRoutineDoneAcknowledgesOneOccurrenceAndKeepsTheSeries() = runBlockingTest {
        var now = at(6, 0)
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { now })
        val alarms = Alarms()
        val engine = ReminderEngine(db, store, alarms, deviceAffinity = "phone", clockNowMs = { now })
        val svc = HealthService(db, store, { now }, deviceAffinity = "phone")
        assertTrue(svc.setRoutine("sugar_fasting", true).ok)
        engine.rearmAll(now)
        val r = HealthRoutines.byKey("sugar_fasting")!!
        assertEquals(at(7), alarms.armed[r.reminderId])

        // Fires at 07:00 → Done from the notification.
        now = at(7)
        assertTrue(engine.onFired(r.reminderId, now))
        now = at(7, 5)
        engine.markDone(r.reminderId)
        val rem = db.vaultFlowQueries.selectReminderById(r.reminderId).executeAsOne()
        assertEquals(0L, rem.cancelled, "Done never cancels the series")
        assertEquals(at(7, d = LocalDate(2027, 1, 5)), rem.fire_at)
        assertEquals(at(7, d = LocalDate(2027, 1, 5)), alarms.armed[r.reminderId], "tomorrow's 07:00 is armed")

        // Snooze → Done on the snooze copy → the series is still live.
        val snooze = engine.snooze10m(r.reminderId, now)
        engine.markDone(snooze)
        assertEquals(0L, db.vaultFlowQueries.selectReminderById(r.reminderId).executeAsOne().cancelled)

        // Early Done (within 60 min before tomorrow's fire) skips only that occurrence.
        now = at(6, 30, LocalDate(2027, 1, 5))
        engine.markDone(r.reminderId)
        val after = db.vaultFlowQueries.selectReminderById(r.reminderId).executeAsOne()
        assertEquals(0L, after.cancelled)
        assertEquals(at(7, d = LocalDate(2027, 1, 6)), after.fire_at)
        assertTrue(svc.profile().routines.contains("sugar_fasting"), "the toggle and the series agree")

        // Reschedule from the notification → an extra one-shot; Done on it leaves the series running.
        val moved = assertNotNull(engine.rescheduleWithItem(r.reminderId, now + 2 * 3_600_000L))
        assertEquals(0L, db.vaultFlowQueries.selectReminderById(r.reminderId).executeAsOne().cancelled)
        engine.markDone(moved)
        assertEquals(1L, db.vaultFlowQueries.selectReminderById(moved).executeAsOne().cancelled, "the one-shot is acknowledged")
        assertEquals(0L, db.vaultFlowQueries.selectReminderById(r.reminderId).executeAsOne().cancelled, "the series is not")
    }
    /** Dashboard shows the health / work-life tiles; Money is removed (owner decision 2026-12-26): no money tile even with ledger data. */
    @Test
    fun dashboardFeedsShowHealthAndWorkLifeButNoMoney() = runBlockingTest {
        val now = at(19)
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "desk_audit", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { db })
        runtime.start()
        val ready = runtime.awaitReady()
        val hub = LifeHub(db, ready.eventStore, { now }, "desk")
        val feeds = com.vaultflow.shared.life.CompanionDashboardFeeds.all(hub) { null }
        assertTrue(feeds.flatMap { it.tiles(now) }.isEmpty(), "no data → no empty tiles")

        assertTrue(HealthService(db, ready.eventStore, { now }).quickLog("bp 130/85", now).ok)
        com.vaultflow.shared.connectors.ConnectorService(db, ready.eventStore, { now }, connectors = emptyList())
            .onNotification(com.vaultflow.shared.connectors.RawNotification("com.google.android.apps.nbu.paisa.user", "₹250 paid to Demo Cafe", "Paid via UPI", now - 60_000, "audit-k1"))
        val workLife = runtime.workLifeSource()
        val tiles = com.vaultflow.shared.life.CompanionDashboardFeeds.all(hub) { workLife }.flatMap { it.tiles(now) }.associateBy { it.key }
        assertEquals("130/85", tiles["health"]?.value, tiles.toString())
        assertNull(tiles["money"], "Money is removed from the UI: no money tile, " + tiles.keys)
        assertTrue(tiles.values.none { t -> t.lines.any { "Demo Cafe" in it } }, "payee text is on no tile")
    }
    /** Errands / future times with a workout or study word stay tasks; real logs still parse. */
    @Test
    fun lifeParserDoesNotSwallowFutureErrands() {
        for (t in listOf("book cricket ground for 2 hours tomorrow", "walk the dog at 6pm for 30 min", "pick up kids from swimming in 30 min",
            "pay gym fees 1 hour", "gym kal 45 min", "study for exam at 7 for 2 hours")) {
            assertEquals(null, com.vaultflow.shared.life.LifeCapture.parse(t), t)
        }
        assertEquals(com.vaultflow.shared.life.LifeCaptureIntent.Workout("gym", 45), com.vaultflow.shared.life.LifeCapture.parse("gym 45 min"))
        assertEquals(com.vaultflow.shared.life.LifeCaptureIntent.Workout("run", 30), com.vaultflow.shared.life.LifeCapture.parse("ran 5k in 30 mins"))
        assertEquals(com.vaultflow.shared.life.LifeCaptureIntent.Workout("walk", 30), com.vaultflow.shared.life.LifeCapture.parse("walked 30 min"))
        assertIs<com.vaultflow.shared.life.LifeCaptureIntent.Skill>(com.vaultflow.shared.life.LifeCapture.parse("Kotlin chadivanu 30 min"))
    }
}
