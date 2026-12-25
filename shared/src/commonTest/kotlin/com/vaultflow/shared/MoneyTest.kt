package com.vaultflow.shared

import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlannerContextBuilder
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.UpiParseResult
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.money.IndianRupee
import com.vaultflow.shared.money.MoneyService
import com.vaultflow.shared.money.PayeeCategorizer
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.MoneyCommand
import com.vaultflow.shared.store.RecordLedgerEntryCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDateTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndianRupeeFormatTest {
    @Test
    fun lakhCroreGrouping() {
        assertEquals("₹12,34,567.89", IndianRupee.format(123456789))
        assertEquals("₹0.05", IndianRupee.format(5))
        assertEquals("₹999.00", IndianRupee.format(99_900))
        assertEquals("₹1,000.00", IndianRupee.format(100_000))
        assertEquals("₹1,00,000.00", IndianRupee.format(10_000_000))
        assertEquals("₹1,00,00,000.00", IndianRupee.format(1_000_000_000))
        assertEquals("-₹2,500.50", IndianRupee.format(-250_050))
        assertEquals("₹12,34,568", IndianRupee.formatWhole(123456789))
        assertEquals("₹12.3 L", IndianRupee.formatShort(123456789))
        assertEquals("₹4.5 Cr", IndianRupee.formatShort(4_50_00_000L * 100))
        assertEquals("₹950", IndianRupee.formatShort(95_000))
        assertEquals("1,23,45,67,890", IndianRupee.group(1234567890))
    }

    @Test
    fun parsesUserAmounts() {
        assertEquals(500_000L, IndianRupee.parseToPaise("5000"))
        assertEquals(500_000L, IndianRupee.parseToPaise("5,000"))
        assertEquals(500_050L, IndianRupee.parseToPaise("₹ 5,000.50"))
        assertEquals(150L, IndianRupee.parseToPaise("Rs 1.5"))
        assertNull(IndianRupee.parseToPaise("five"))
        assertNull(IndianRupee.parseToPaise("1.234"))
        assertNull(IndianRupee.parseToPaise("-5"))
        assertNull(IndianRupee.parseToPaise(""))
    }
}

class MoneyServiceTest {
    private fun ist(d: Int, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, d, h, m))
    private val gpay = "com.google.android.apps.nbu.paisa.user"

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val money: MoneyService, val clock: LongArray)

    private fun env(now: Long): Env {
        val clock = longArrayOf(now)
        val db = createTestDatabase()
        val store = EventStore(db, node = "phone01", clockNowMs = { clock[0] })
        return Env(db, store, MoneyService(db, store), clock)
    }

    private suspend fun Env.record(id: String, at: Long, paise: Long, to: String, dir: String = "debit", category: String = "") {
        store.append(
            listOf(RecordLedgerEntryCommand(Id(id), LedgerEntryRecordedPayload(at, paise, dir, to, category, "upi.gpay", "sig-$id"), listOf(CapSource.notif(gpay)))),
            Actor.SYSTEM,
        )
    }

    @Test
    fun windowsUseIstDaysAndKeepCreditsSeparate() = runBlockingTest {
        val now = ist(26, 12)
        val e = env(now)
        // 40 synthetic entries over 35 days (one every ~21 h), alternating debit / credit every 5th.
        var expected30 = 0L
        var expected7 = 0L
        var credits30 = 0L
        val start30 = MoneyService.istDayStart(now, 29)
        val start7 = MoneyService.istDayStart(now, 6)
        for (i in 0 until 40) {
            val at = now - i * 21L * 3_600_000L
            val paise = 10_000L + i * 137L
            val dir = if (i % 5 == 4) "credit" else "debit"
            e.record("l$i", at, paise, "Demo Payee ${i % 7}", dir)
            if (dir == "debit" && at >= start30) expected30 += paise
            if (dir == "debit" && at >= start7) expected7 += paise
            if (dir == "credit" && at >= start30) credits30 += paise
        }
        // IST boundary: 23:59 IST yesterday is NOT today; 00:01 IST today is.
        e.record("b1", ist(25, 23, 59), 7_700, "Boundary A")
        e.record("b2", ist(26, 0, 1), 3_300, "Boundary B")
        expected30 += 11_000
        expected7 += 11_000
        val s = e.money.summary(now)
        val todayExpected = (0 until 40).map { now - it * 21L * 3_600_000L to (10_000L + it * 137L) }
            .filterIndexed { i, (at, _) -> i % 5 != 4 && at >= MoneyService.istDayStart(now, 0) }.sumOf { it.second } + 3_300
        assertEquals(todayExpected, s.today.spentPaise)
        assertEquals(expected7, s.last7Days.spentPaise)
        assertEquals(expected30, s.last30Days.spentPaise)
        assertEquals(credits30, s.last30Days.receivedPaise)
        assertTrue(s.categories.sumOf { it.spentPaise } == expected30, "categories cover 30-day debits only")
        assertTrue(s.topPayees.size <= 5 && s.topPayees.zipWithNext().all { (a, b) -> a.spentPaise >= b.spentPaise })
        assertEquals(30, s.recent.size)
    }

    @Test
    fun guessCorrectUndoAndFuturePaymentsFromThatPayee() = runBlockingTest {
        val e = env(ist(26, 12))
        e.record("a", ist(26, 9), 25_000, "Demo Cafe")
        assertEquals(PayeeCategorizer.FOOD, e.money.entry("a")!!.category)
        assertEquals(MoneyService.SOURCE_AUTO, e.money.entry("a")!!.categorySource)
        assertEquals(PayeeCategorizer.OTHER, PayeeCategorizer.guess("Coca Cola Ltd", "debit"), "keywords must start a word ('ola')")

        val ids = e.money.categorize("a", PayeeCategorizer.ENTERTAINMENT, applyToPayee = true)
        assertEquals(2, ids.size, "override + payee rule")
        assertEquals(PayeeCategorizer.ENTERTAINMENT, e.money.entry("a")!!.category)
        assertEquals(MoneyService.SOURCE_USER, e.money.entry("a")!!.categorySource)
        // A later payment from the same payee (different spacing / case) uses the rule.
        e.record("b", ist(26, 11), 30_000, "demo  CAFE")
        assertEquals(PayeeCategorizer.ENTERTAINMENT, e.money.entry("b")!!.category)
        assertEquals(MoneyService.SOURCE_PAYEE_RULE, e.money.entry("b")!!.categorySource)
        // Events are Undoable USER events.
        val types = e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().filter { it.actor == "user" }.map { it.type }
        assertEquals(listOf("ledger.categorized", "money.setting.set"), types)

        assertTrue(e.money.undo(ids))
        assertEquals(PayeeCategorizer.FOOD, e.money.entry("a")!!.category)
        assertEquals(PayeeCategorizer.FOOD, e.money.entry("b")!!.category)
        // Unknown category is refused (no event).
        assertTrue(e.money.categorize("a", "Bitcoin").isEmpty())
    }

    @Test
    fun undoRefusedWhenTheCategoryChangedSince() = runBlockingTest {
        val e = env(ist(26, 12))
        e.record("a", ist(26, 9), 25_000, "Demo Store")
        val first = e.money.categorize("a", PayeeCategorizer.BILLS, applyToPayee = false)
        e.clock[0] += 1_000
        e.money.categorize("a", PayeeCategorizer.RENT, applyToPayee = false)
        val out = e.store.append(listOf(Command.Undo(first.single())), Actor.USER)
        assertTrue(out.single() is AppendOutcome.Conflict, "undo of a stale correction must be a conflict, got $out")
        assertEquals(PayeeCategorizer.RENT, e.money.entry("a")!!.category)
    }

    @Test
    fun liveEqualsInOrderAndShuffledReplay() = runBlockingTest {
        repeat(60) { iter ->
            val rng = Random(20261226L + iter)
            val e = env(ist(26, 12))
            for (i in 0 until 6) e.record("x$i", ist(20 + rng.nextInt(6), 9), rng.nextLong(100, 500_000), "Demo ${rng.nextInt(3)}")
            val applied = mutableListOf<Id>()
            repeat(rng.nextInt(3, 15)) {
                if (rng.nextInt(3) != 0) e.clock[0] += rng.nextLong(1, 5_000)
                when (rng.nextInt(4)) {
                    0 -> applied += e.money.categorize("x${rng.nextInt(6)}", PayeeCategorizer.ALL.random(rng), rng.nextBoolean())
                    1 -> applied += e.money.setBudget(PayeeCategorizer.ALL.random(rng), rng.nextLong(0, 900_000))
                    2 -> applied += e.money.setPlannerConsent(rng.nextBoolean())
                    else -> if (applied.isNotEmpty()) e.store.append(listOf(Command.Undo(applied.random(rng))), Actor.USER)
                }
            }
            fun snap() = listOf(
                e.db.moneyQueries.selectAllCategoryOverrides().executeAsList(),
                e.db.moneyQueries.selectAllMoneySettings().executeAsList(),
                e.money.summary(e.clock[0]),
            )
            val live = snap()
            val records = e.store.readAllRawEvents()
            e.store.replayInOrder(records)
            assertEquals(live, snap(), "in-order replay differs (iter=$iter)")
            e.store.replayInOrder(records.shuffled(Random(iter * 31L)))
            assertEquals(live, snap(), "shuffled replay differs (iter=$iter)")
            e.store.rebuildProjections()
            assertEquals(live, snap(), "rebuild differs (iter=$iter)")
        }
    }

    @Test
    fun overBudgetCardIsMonthToDate() = runBlockingTest {
        val e = env(ist(26, 12))
        e.record("old", IstTime.toEpochMs(LocalDateTime(2026, 11, 30, 10, 0)), 900_000, "Demo Cafe") // last month
        e.record("a", ist(3, 10), 300_000, "Swiggy Demo")
        e.record("b", ist(20, 10), 250_000, "Zomato Demo")
        e.record("c", ist(21, 10), 400_000, "Demo Electronics")
        assertTrue(e.money.setBudget(PayeeCategorizer.FOOD, IndianRupee.parseToPaise("5,000")).isNotEmpty())
        e.money.setBudget(PayeeCategorizer.SHOPPING, 1_000_000)
        val s = e.money.summary(e.clock[0])
        val food = s.budgets.single { it.category == PayeeCategorizer.FOOD }
        assertEquals(550_000L, food.spentPaise, "November spend never counts toward December's budget")
        assertTrue(food.over)
        assertEquals(50_000L, food.overByPaise)
        assertEquals(listOf(PayeeCategorizer.FOOD), s.overBudget.map { it.category })
        // Removing the budget removes the card.
        e.money.setBudget(PayeeCategorizer.FOOD, null)
        assertTrue(e.money.summary(e.clock[0]).overBudget.isEmpty())
    }

    @Test
    fun moneyNeverReachesPlannerWithoutConsent() = runBlockingTest {
        val e = env(ist(26, 12))
        e.store.append(listOf(Command.CreateItem(Id("t1"), ItemSnapshot(kind = "task", title = "Synthetic task"))), Actor.USER)
        e.record("a", ist(26, 9), 123_400, "Demo Secret Payee")
        val interp = PlanInterpreter(e.db, e.store, { e.clock[0] })
        fun plannerText() = interp.plannerContext().joinToString("\n") { it.text + " " + it.detail }
        assertFalse(plannerText().contains("Demo Secret Payee"))
        assertFalse(plannerText().contains("1,234"))
        assertTrue(e.money.plannerRows(e.clock[0]).isEmpty(), "no consent → no money rows")

        e.money.setPlannerConsent(true)
        val rows = e.money.plannerRows(e.clock[0])
        assertEquals(1, rows.size)
        val text = rows.single().text + " " + rows.single().detail
        assertTrue(text.contains("₹1,234"), text)
        assertFalse(text.contains("Demo Secret Payee"), "payee text (NOTIF provenance) never reaches the planner")
        assertEquals(rows, PlannerContextBuilder.build(rows), "aggregate rows are code-built USER rows")
        // The real planner context is still money-free (money is opt-in, never added implicitly).
        assertFalse(plannerText().contains("Demo Secret Payee"))

        e.money.setPlannerConsent(false)
        assertTrue(e.money.plannerRows(e.clock[0]).isEmpty())
        val consentEvents = e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().filter { it.type == "money.setting.set" }
        assertTrue(consentEvents.all { it.caps == "[\"USER\"]" && it.actor == "user" })
    }

    @Test
    fun syntheticUpiNotificationToMoneySummaryEndToEnd() = runBlockingTest {
        val e = env(ist(26, 10))
        val svc = ConnectorService(e.db, e.store, { e.clock[0] }, connectors = emptyList())
        val res = svc.onNotification(RawNotification(gpay, "₹2,500 paid to Demo Swiggy", "Paid via UPI", e.clock[0], "k1"))
        assertEquals(UpiParseResult.Transaction(250_000, "debit", "Demo Swiggy", "gpay"), res)
        e.clock[0] += 60_000
        svc.onNotification(RawNotification(gpay, "₹1,000 received from Demo Friend", "Received via UPI", e.clock[0], "k2"))
        val s = e.money.summary(e.clock[0])
        assertEquals(250_000L, s.today.spentPaise)
        assertEquals(1, s.today.debits)
        assertEquals(PayeeCategorizer.FOOD, s.recent.first { it.direction == "debit" }.category)
        assertEquals(listOf(PayeeCategorizer.FOOD), s.categories.map { it.category })
        assertEquals("Demo Swiggy", s.topPayees.single().counterparty)
        assertNotNull(s.largestDebit)
        assertEquals("₹2,500", IndianRupee.formatWhole(s.last30Days.spentPaise))
        // Correct it from the Money screen path; the next payment from that payee follows.
        val id = s.recent.first { it.direction == "debit" }.id
        e.money.categorize(id, PayeeCategorizer.GROCERIES)
        e.clock[0] += 60_000
        svc.onNotification(RawNotification(gpay, "₹300 paid to Demo Swiggy", "Paid via UPI", e.clock[0], "k3"))
        assertEquals(listOf(PayeeCategorizer.GROCERIES), e.money.summary(e.clock[0]).categories.map { it.category })
    }

    @Test
    fun moneyCommandsAreUserProvenance() {
        assertEquals(listOf(CapSource.USER), MoneyCommand.CategorizeLedgerEntry(Id("a"), null, "Food").caps)
        assertEquals(Id("money-setting:budget:Food"), MoneyCommand.SetMoneySetting("budget:Food", null, "1").entityId)
    }
}
