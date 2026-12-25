package com.vaultflow.shared

import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.RecordedSignal
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.connectors.UpiParseResult
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.CmpOp
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.Expr
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.Rule
import com.vaultflow.shared.rules.RuleAction
import com.vaultflow.shared.rules.RuleArg
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RuleToolCall
import com.vaultflow.shared.rules.RuleTrigger
import com.vaultflow.shared.rules.RuleValue
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.rules.RuleFiring
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Slice 10 end to end through the REAL path, faking only the OS boundary (notification text, clock)
 * and the notification poster: synthetic UPI notification → UpiNotificationParser → ConnectorService →
 * EventStore.append (`signal.recorded` + `ledger.recorded`) → Projector → `signals` / `ledger` read models
 * → RulesEngine (nudge budget, quiet hours, cooldown, mute, gates) → fake NudgeSink / action_queue / items.
 */
class ConnectorsFlowE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))
    private val gpay = "com.google.android.apps.nbu.paisa.user"
    private val sms = "com.google.android.apps.messaging"

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val svc: ConnectorService, val rules: RulesEngine, val posted: MutableList<RuleNudge>, val clock: LongArray)

    private fun env(start: Long, rules: List<Rule> = DefaultRules.ALL): Env {
        val clock = longArrayOf(start)
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { clock[0] })
        val posted = mutableListOf<RuleNudge>()
        val engine = RulesEngine(db, store, { clock[0] }, NudgeSink { posted += it }, rules)
        val svc = ConnectorService(db, store, { clock[0] }, connectors = emptyList())
        return Env(db, store, svc, engine, posted, clock)
    }

    private suspend fun Env.pay(rupees: Int, to: String, key: String): List<RecordedSignal> {
        val n = RawNotification(gpay, "₹$rupees paid to $to", "Paid via UPI", clock[0], key)
        val res = svc.onNotification(n)
        assertTrue(res is UpiParseResult.Transaction, "expected a transaction, got $res")
        return db.workQueries.selectAllSignals().executeAsList().filter { it.at == clock[0] }.map { row ->
            RecordedSignal(
                Signal(Id(row.id), row.source, row.kind, row.at, EventCodec.json.parseToJsonElement(row.data_) as JsonObject),
                listOf(CapSource.notif(gpay)),
            )
        }
    }

    private fun Env.eventTypes() = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().map { it.type }

    @Test
    fun upiNotificationBecomesSignalLedgerAndBudgetedNudge() = runBlockingTest {
        val e = env(ist(10))
        val recorded = mutableListOf<RecordedSignal>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { e.svc.signalBus.signals.collect { recorded += it } }
        val res = e.svc.onNotification(RawNotification(gpay, "₹2,500 paid to Demo Electronics", "Paid via UPI", e.clock[0], "k1"))
        job.cancel()
        assertEquals(UpiParseResult.Transaction(250_000, "debit", "Demo Electronics", "gpay"), res)

        // Events: exactly one signal + one ledger entry, actor system, NOTIF provenance (never USER).
        val events = e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList()
        assertEquals(listOf("signal.recorded", "ledger.recorded"), events.map { it.type })
        assertTrue(events.all { it.actor == "system" && it.caps == "[\"NOTIF:$gpay\"]" })
        assertTrue(events.none { it.payload.decodeToString().contains("Paid via UPI") }, "raw text must never be stored")

        val ledger = e.db.connectorsQueries.selectAllLedger().executeAsList().single()
        assertEquals(250_000L, ledger.amount_paise)
        assertEquals("debit", ledger.direction)
        assertEquals("Demo Electronics", ledger.counterparty)
        assertEquals("upi.gpay", ledger.source)
        val signal = e.db.workQueries.selectAllSignals().executeAsList().single()
        assertEquals(SignalKinds.MONEY_UPI, signal.kind)
        assertEquals(signal.id, ledger.raw_ref)
        assertEquals("money", signal.sensitivity)

        // SignalBus → RulesEngine → budgeted nudge through the fake sink.
        assertEquals(1, recorded.size)
        val firings = e.rules.onSignal(recorded.single())
        assertEquals("nudged", firings.single { it.ruleId == DefaultRules.UPI_LARGE_DEBIT }.outcome)
        assertEquals("₹2,500 paid to Demo Electronics", e.posted.single().title)
        assertEquals(1, e.rules.nudgesToday())
        assertEquals(1L, e.db.workQueries.countNudgesForDay("2026-12-25").executeAsOne())
    }

    @Test
    fun otpNotificationStoresNothingButADropCount() = runBlockingTest {
        val e = env(ist(10))
        val before = e.eventTypes().size
        val secret = "482913"
        val res = e.svc.onNotification(RawNotification(sms, "AD-DEMO", "$secret is your OTP for Rs 5,000 at SHOPDEMO", e.clock[0], "otp1"))
        assertEquals(UpiParseResult.DroppedSensitive, res)
        assertEquals(before, e.eventTypes().size, "no event for an OTP")
        assertTrue(e.db.workQueries.selectAllSignals().executeAsList().isEmpty())
        assertTrue(e.db.connectorsQueries.selectAllLedger().executeAsList().isEmpty())
        val c = e.svc.counters(ConnectorIds.NOTIFICATIONS)
        assertEquals(1L, c.droppedSensitive)
        assertEquals(0L, c.recorded)
        val health = e.db.nightQueries.selectHealth("connector.${ConnectorIds.NOTIFICATIONS}").executeAsOne()
        assertFalse(health.metric_json.orEmpty().contains(secret), "the drop counter row holds no content")
        assertFalse(health.metric_json.orEmpty().contains("SHOPDEMO"))
    }

    @Test
    fun repostedNotificationIsDedupedAndIgnoredPackagesAreNotParsed() = runBlockingTest {
        val e = env(ist(10))
        val n = RawNotification(gpay, "₹300 paid to Demo Cafe", null, e.clock[0], "same")
        e.svc.onNotification(n)
        e.svc.onNotification(n)
        assertEquals(1, e.db.connectorsQueries.selectAllLedger().executeAsList().size)
        assertEquals(1L, e.svc.counters(ConnectorIds.NOTIFICATIONS).deduped)
        assertEquals(UpiParseResult.IgnoredPackage, e.svc.onNotification(RawNotification("com.example.chat", "x", "Paid ₹5 to y", e.clock[0], "c")))
        assertEquals(1L, e.svc.counters(ConnectorIds.NOTIFICATIONS).ignoredPackage)
    }

    @Test
    fun cooldownBudgetQuietHoursAndMute() = runBlockingTest {
        val e = env(ist(10))
        fun outcome(f: List<RuleFiring>) = f.single { it.ruleId == DefaultRules.UPI_LARGE_DEBIT }.outcome
        assertEquals("nudged", outcome(e.pay(2_500, "Shop A", "a").flatMap { e.rules.onSignal(it) }))
        e.clock[0] = ist(10, 10)
        assertEquals("cooldown", outcome(e.pay(3_000, "Shop B", "b").flatMap { e.rules.onSignal(it) }))
        e.clock[0] = ist(10, 45)
        assertEquals("nudged", outcome(e.pay(3_000, "Shop C", "c").flatMap { e.rules.onSignal(it) }))
        e.clock[0] = ist(11, 20)
        assertEquals("nudged", outcome(e.pay(3_000, "Shop D", "d").flatMap { e.rules.onSignal(it) }))
        e.clock[0] = ist(12, 0)
        assertEquals("suppressed:budget", outcome(e.pay(3_000, "Shop E", "e").flatMap { e.rules.onSignal(it) }), "max 3 per day")
        assertEquals(3, e.posted.size)
        e.clock[0] = ist(12, 5)
        // Small payments never match the rule.
        assertEquals("no_match", outcome(e.pay(50, "Tea", "f").flatMap { e.rules.onSignal(it) }))

        val q = env(ist(23, 0))
        assertEquals("suppressed:quiet", outcome(q.pay(2_500, "Late", "q").flatMap { q.rules.onSignal(it) }))
        q.clock[0] = IstTime.toEpochMs(LocalDateTime(2026, 12, 26, 6, 0))
        assertEquals("suppressed:quiet", outcome(q.pay(2_500, "Early", "q2").flatMap { q.rules.onSignal(it) }), "quiet until 06:30")
        assertTrue(q.posted.isEmpty())

        val m = env(ist(10))
        m.rules.mute(DefaultRules.UPI_LARGE_DEBIT)
        assertEquals("muted", outcome(m.pay(2_500, "Muted", "m").flatMap { m.rules.onSignal(it) }))
        assertTrue(m.rules.views().single { it.id == DefaultRules.UPI_LARGE_DEBIT }.muted)
        m.rules.unmute(DefaultRules.UPI_LARGE_DEBIT)
        m.clock[0] = ist(10, 5)
        assertEquals("nudged", outcome(m.pay(2_500, "Unmuted", "m2").flatMap { m.rules.onSignal(it) }))
    }

    @Test
    fun budgetIsSharedWithTheDeskDriftNudge() = runBlockingTest {
        val e = env(ist(10))
        repeat(3) { e.db.workQueries.insertNudge("drift-$it", "2026-12-25", "drift", "youtube", null, ist(9, it)) }
        val f = e.pay(2_500, "Shop", "s").flatMap { e.rules.onSignal(it) }
        assertEquals("suppressed:budget", f.single { it.ruleId == DefaultRules.UPI_LARGE_DEBIT }.outcome)
    }

    @Test
    fun ruleToolActionsGoThroughTheBrainGates() = runBlockingTest {
        // Allow: the evening rule's create_item carries only rule-author constants (USER) → committed as rule:<id>.
        val e = env(ist(12))
        e.pay(100, "A", "1"); e.pay(200, "B", "2"); e.pay(300, "C", "3")
        assertTrue(e.rules.onTimeTick(ist(20, 59)).isEmpty(), "before 21:00 nothing fires")
        val f = e.rules.onTimeTick(ist(21, 5)).single()
        assertEquals("tool:allow+nudged", f.outcome)
        val item = e.db.vaultFlowQueries.selectActiveItems().executeAsList().single()
        assertEquals("Review today's payments", item.title)
        val ev = e.db.vaultFlowQueries.selectEventById(f.eventIds.single()).executeAsOne()
        assertEquals("rule:${DefaultRules.EVENING_SPEND_REVIEW}", ev.actor)
        assertEquals("3 payments today", e.posted.single().title)
        assertTrue(e.rules.onTimeTick(ist(21, 40)).isEmpty(), "time rules fire once per IST day")

        // Ask: a context value from a SENSOR signal into a CREATE tool without UNTRUSTED_DATA_OK → action_queue.
        val askRule = Rule("energy_from_battery", "test", RuleTrigger.OnSignal(SignalKinds.DEVICE_BATTERY),
            Expr.Cmp("level", CmpOp.LE, RuleValue.Num(5.0)),
            RuleAction(tool = RuleToolCall("log_checkin", mapOf("kind" to RuleArg.Const("energy"), "value" to RuleArg.FromContext("level")))), 0)
        // Deny: EXTERNAL-local with an untrusted arg.
        val denyRule = Rule("script_from_battery", "test", RuleTrigger.OnSignal(SignalKinds.DEVICE_BATTERY), Expr.Always,
            RuleAction(tool = RuleToolCall("run_script", mapOf("scriptId" to RuleArg.FromContext("level")))), 0)
        val g = env(ist(12), listOf(askRule, denyRule))
        val battery = g.svc.ingest(ConnectorIds.DEVICE, listOf(DeviceSignals.battery(3, false, g.clock[0])), ConnectorIds.caps(ConnectorIds.DEVICE), 86_400_000L)
        val firings = g.rules.onSignal(battery.recorded.single())
        assertEquals("tool:ask", firings.single { it.ruleId == "energy_from_battery" }.outcome)
        assertEquals("tool:deny", firings.single { it.ruleId == "script_from_battery" }.outcome)
        val queued = g.db.vaultFlowQueries.selectPendingActions().executeAsList().single()
        assertEquals("log_checkin", queued.tool)
        assertTrue(queued.caps.contains("SENSOR:android.device"))
        assertTrue(g.db.vaultFlowQueries.selectAllCheckins().executeAsList().isEmpty(), "Ask never auto-commits")
        assertTrue("action.rejected" in g.eventTypes())
    }

    @Test
    fun lowBatteryBeforeAPlannedBlockSuggestsCharging() = runBlockingTest {
        val e = env(ist(9, 30))
        e.store.append(
            listOf(
                Command.CreateItem(Id("t1"), ItemSnapshot(kind = "task", title = "Deep work", estimateMin = 60)),
                Command.ProposePlan("2026-12-25", "manual", listOf(PlanBlockSnapshot("plan:2026-12-25:t1", "2026-12-25", ist(10), ist(11), "t1", "task")), emptyList(), emptyList()),
            ),
            Actor.USER,
        )
        val rec = e.svc.ingest(ConnectorIds.DEVICE, listOf(DeviceSignals.battery(22, false, e.clock[0])), ConnectorIds.caps(ConnectorIds.DEVICE), 86_400_000L)
        val f = e.rules.onSignal(rec.recorded.single()).single { it.ruleId == DefaultRules.LOW_BATTERY_DEEP_WORK }
        assertEquals("nudged", f.outcome)
        assertEquals("Charge before your 10:00 block.", e.posted.single().text)
        // Charging → no match.
        e.clock[0] = ist(9, 50)
        val rec2 = e.svc.ingest(ConnectorIds.DEVICE, listOf(DeviceSignals.battery(22, true, e.clock[0])), ConnectorIds.caps(ConnectorIds.DEVICE), 86_400_000L)
        assertEquals("no_match", e.rules.onSignal(rec2.recorded.single()).single { it.ruleId == DefaultRules.LOW_BATTERY_DEEP_WORK }.outcome)
        assertNotNull(e.rules.views().single { it.id == DefaultRules.LOW_BATTERY_DEEP_WORK }.lastFiredAt)
    }
}
