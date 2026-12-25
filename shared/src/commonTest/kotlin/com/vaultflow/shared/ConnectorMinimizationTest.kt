package com.vaultflow.shared

import com.vaultflow.shared.connectors.CalendarSync
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.Minimize
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.connectors.SignalIds
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.connectors.SignalMinimizer
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.Expr
import com.vaultflow.shared.rules.CmpOp
import com.vaultflow.shared.rules.RuleContext
import com.vaultflow.shared.rules.RuleValue
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.EventStore
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slice 10: per-kind minimisation, calendar → fixed events (5b), usage / battery / storage pulls, Expr safety. */
class ConnectorMinimizationTest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))

    private fun sig(kind: String, data: JsonObject) = Signal(SignalIds.of(kind, data.toString()), "t", kind, 1_798_000_000_000L, data)

    @Test
    fun minimizerKeepsOnlyAllowlistedFieldsAndRanges() {
        val upi = SignalMinimizer.minimize(
            sig(SignalKinds.MONEY_UPI, buildJsonObject {
                put("amount_paise", 12_345); put("direction", "debit"); put("app", "gpay")
                put("counterparty", "Demo Shop A/c XX1234 9876543210"); put("raw_text", "Paid ₹123.45 to Demo Shop")
            }),
        )!!
        assertEquals(setOf("amount_paise", "direction", "counterparty", "app"), upi.data.keys)
        assertEquals("Demo Shop #", (upi.data["counterparty"] as JsonPrimitive).content)
        assertEquals(Signal.SENSITIVITY_MONEY, upi.sensitivity)
        assertNull(SignalMinimizer.minimize(sig(SignalKinds.MONEY_UPI, buildJsonObject { put("amount_paise", 0); put("direction", "debit"); put("app", "gpay") })))
        assertNull(SignalMinimizer.minimize(sig(SignalKinds.MONEY_UPI, buildJsonObject { put("amount_paise", 10); put("direction", "sideways"); put("app", "gpay") })))
        assertNull(SignalMinimizer.minimize(sig("contacts.dump", buildJsonObject { put("x", 1) })), "unknown kinds are dropped")

        val bat = SignalMinimizer.minimize(DeviceSignals.battery(55, true, 1_798_000_000_000L).let { it.copy(data = JsonObject(it.data + ("ssid" to JsonPrimitive("home")))) })!!
        assertEquals(setOf("level", "charging"), bat.data.keys)
        assertNull(SignalMinimizer.minimize(DeviceSignals.battery(140, true, 0)))
        assertNull(SignalMinimizer.minimize(DeviceSignals.storage(10, 5, 0)), "free > total is invalid")

        val health = SignalMinimizer.minimize(DeviceSignals.healthDaily("2026-12-24", 8_000, 420, 999, 0))!!
        assertEquals(setOf("day", "steps", "sleep_min"), health.data.keys, "out-of-range resting HR dropped")
        assertEquals(Signal.SENSITIVITY_HEALTH, health.sensitivity)
    }

    @Test
    fun usageIsPerAppMinutesTopTwentyNoContent() {
        val raw = (1..30).associate { "com.demo.app$it" to it * 60_000L } + ("bad pkg name!" to 600_000L) + ("com.demo.tiny" to 20_000L)
        val s = SignalMinimizer.minimize(DeviceSignals.usage(0, 3_600_000L, raw))!!
        val apps = s.data["apps"]!!.jsonObject
        assertEquals(SignalMinimizer.MAX_USAGE_APPS, apps.size)
        assertFalse("bad pkg name!" in apps)
        assertFalse("com.demo.tiny" in apps, "< 1 minute is dropped")
        assertEquals("30", apps["com.demo.app30"].toString())
        assertEquals(setOf("window_start", "window_end", "total_min", "apps"), s.data.keys)
    }

    @Test
    fun counterpartyMinimisation() {
        assertEquals("Asha Verma", Minimize.counterparty("  Asha   Verma. "))
        assertEquals("#@ybl", Minimize.counterparty("9876543210@ybl"))
        assertEquals("Demo Kirana", Minimize.counterparty("Demo Kirana A/c no. XX4321"))
        assertEquals(40, Minimize.counterparty("x".repeat(90)).length)
        assertEquals("", Minimize.counterparty(null))
    }

    private class FakeConnector(override val id: String, var signals: List<Signal>, var state: ConnectorState = ConnectorState.READY) : Connector {
        override val permissions = emptyList<String>()
        override val purpose = "test"
        override val retentionMs = 14 * 86_400_000L
        var pulls = 0
        override suspend fun status() = ConnectorStatus(state)
        override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> { pulls++; return signals }
    }

    @Test
    fun calendarBecomesPlannerFixedEventsIdempotentlyWithSensorCaps() = runBlockingTest {
        var now = ist(25, 8)
        val db = createTestDatabase()
        val store = EventStore(db, "phone01", { now })
        var replans = 0
        val cal = FakeConnector(ConnectorIds.CALENDAR, emptyList())
        val svc = ConnectorService(db, store, { now }, listOf(cal), onFixedEventsChanged = { replans++ })
        val standup = DeviceSignals.calendarEvent("evt-1|${ist(25, 10)}", "Team standup (synthetic)", ist(25, 10), ist(25, 10, 30), 6, now)
        val review = DeviceSignals.calendarEvent("evt-2|${ist(26, 15)}", "Design review", ist(26, 15), ist(26, 16), 3, now)
        val past = DeviceSignals.calendarEvent("evt-0|${ist(20, 9)}", "Old", ist(20, 9), ist(20, 10), 0, now)
        cal.signals = listOf(standup, review, past)

        val r1 = svc.pull(cal, now)
        assertEquals(2, r1.fixedCreated)
        assertEquals(1, replans)
        val (from, to) = CalendarSync.window(now)
        val rows = db.vaultFlowQueries.selectActiveFixedEventsBetween(from, to).executeAsList()
        assertEquals(listOf("Team standup (synthetic)", "Design review"), rows.map { it.title })
        assertTrue(rows.all { it.id.startsWith(CalendarSync.PREFIX) && it.caps == "[\"SENSOR:android.calendar\"]" })
        assertTrue(db.workQueries.selectAllSignals().executeAsList().isEmpty(), "calendar instances are not stored as signals")

        val events = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size
        now += 3_600_000L
        assertEquals(0, svc.pull(cal, now).fixedCreated, "re-pull is a no-op")
        assertEquals(events, db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size)
        assertEquals(1, replans)

        // Review moved → old one deleted (tombstone), new one created.
        cal.signals = listOf(standup, DeviceSignals.calendarEvent("evt-2|${ist(26, 17)}", "Design review", ist(26, 17), ist(26, 18), 3, now))
        val r3 = svc.pull(cal, now)
        assertEquals(1, r3.fixedCreated)
        assertEquals(1, r3.fixedRemoved)
        assertEquals(listOf(ist(25, 10), ist(26, 17)), db.vaultFlowQueries.selectActiveFixedEventsBetween(from, to).executeAsList().map { it.start_at })

        // No permission → not pulled at all.
        cal.state = ConnectorState.NEEDS_PERMISSION
        val pullsBefore = cal.pulls
        svc.pull(cal, now)
        assertEquals(pullsBefore, cal.pulls)
    }

    @Test
    fun pulledDeviceSignalsAreRecordedOnceWithTtlAndSensorCaps() = runBlockingTest {
        val now = ist(25, 9)
        val db = createTestDatabase()
        val store = EventStore(db, "phone01", { now })
        val dev = FakeConnector(ConnectorIds.DEVICE, listOf(DeviceSignals.battery(80, false, now), DeviceSignals.storage(10_000, 128_000, now)))
        val svc = ConnectorService(db, store, { now }, listOf(dev))
        val rep = svc.pullAll(now)
        assertEquals(2, rep.getValue(ConnectorIds.DEVICE).recorded.size)
        svc.pullAll(now + 1_000)
        val sigs = db.workQueries.selectAllSignals().executeAsList()
        assertEquals(2, sigs.size, "same 15-min / 6-h bucket is deduped")
        assertTrue(sigs.all { it.ttl_until == now + dev.retentionMs })
        val ev = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList()
        assertTrue(ev.all { it.caps == "[\"SENSOR:android.device\"]" && it.actor == "system" })
        assertEquals(now + 1_000, svc.counters(ConnectorIds.DEVICE).lastPullAt)
    }

    @Test
    fun exprIsTotalAndFailsClosed() {
        val ctx = RuleContext(mapOf("a" to RuleValue.Num(5.0), "s" to RuleValue.Text("debit"), "b" to RuleValue.Bool(true)))
        assertTrue(Expr.eval(Expr.Cmp("a", CmpOp.GE, RuleValue.Num(5.0)), ctx))
        assertFalse(Expr.eval(Expr.Cmp("missing", CmpOp.EQ, RuleValue.Num(1.0)), ctx), "missing key → false")
        assertFalse(Expr.eval(Expr.Cmp("a", CmpOp.EQ, RuleValue.Text("5")), ctx), "type mismatch → false")
        assertFalse(Expr.eval(Expr.Cmp("b", CmpOp.LT, RuleValue.Bool(false)), ctx), "booleans only EQ/NE")
        assertTrue(Expr.eval(Expr.Not(Expr.AnyOf(listOf(Expr.Cmp("s", CmpOp.EQ, RuleValue.Text("credit"))))), ctx))
        var deep: Expr = Expr.Always
        repeat(20) { deep = Expr.Not(Expr.Not(deep)) }
        assertFalse(Expr.eval(deep, ctx), "depth bound fails closed")
        assertEquals("₹2,500.50 x", RulesEngine.render("₹{amount} {who}", RuleContext(mapOf("amount" to RuleValue.Text(RulesEngine.rupees(250_050)), "who" to RuleValue.Text("x")))))
    }
}
