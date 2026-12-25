package com.vaultflow.shared.money

import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.MoneyCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus

/** One window of money movements (debits = spend, credits = received; never netted). */
data class MoneyWindow(val spentPaise: Long, val receivedPaise: Long, val debits: Int, val credits: Int)

/** One ledger row as the Money screen shows it. [counterparty] is NOTIF provenance: display only. */
data class MoneyEntry(
    val id: String,
    val at: Long,
    val amountPaise: Long,
    val direction: String,
    val counterparty: String,
    val source: String,
    /** Effective category: user override → payee rule → stored → deterministic guess. */
    val category: String,
    /** How [category] was decided: `user` | `payee_rule` | `auto`. */
    val categorySource: String,
)

data class PayeeTotal(val counterparty: String, val spentPaise: Long, val count: Int)
data class CategoryTotal(val category: String, val spentPaise: Long, val count: Int)

/** Month-to-date spend against an optional monthly budget for one category. */
data class BudgetStatus(val category: String, val budgetPaise: Long, val spentPaise: Long) {
    val over: Boolean get() = spentPaise > budgetPaise
    val overByPaise: Long get() = (spentPaise - budgetPaise).coerceAtLeast(0)
}

/**
 * Read model for the Money screen, the dashboard and the coach (sensitivity = money, §12). Built only from
 * `ledger` + the user's corrections/settings; all windows are IST calendar days ending today.
 */
data class MoneySummary(
    val nowMs: Long,
    val today: MoneyWindow,
    val last7Days: MoneyWindow,
    val last30Days: MoneyWindow,
    /** Top 5 payees by 30-day spend. */
    val topPayees: List<PayeeTotal>,
    /** 30-day spend per category, largest first. */
    val categories: List<CategoryTotal>,
    /** Latest 30 entries, newest first. */
    val recent: List<MoneyEntry>,
    /** Largest single debit in the last 30 days. */
    val largestDebit: MoneyEntry?,
    val budgets: List<BudgetStatus>,
    /** Planner may see money totals (owner opt-in; OFF by default). */
    val plannerConsent: Boolean,
) {
    val overBudget: List<BudgetStatus> get() = budgets.filter { it.over }
    val isEmpty: Boolean get() = recent.isEmpty()
}

/** Small read interface for other screens (dashboard, coach). */
interface MoneyReader {
    fun summary(nowMs: Long): MoneySummary

    /**
     * §12 governance: money reaches the planner ONLY with the owner's consent, and then only as code-built
     * aggregates (totals and fixed-vocabulary category names; never payee text, never a single entry).
     * Empty without consent.
     */
    fun plannerRows(nowMs: Long): List<ContextRow>
}

/**
 * Money view over the synced ledger (product review pick #4). Reads `ledger`, `ledger_category_override`
 * and `money_settings`; writes ONLY through [EventStore.append] (`ledger.categorized`, `money.setting.set`).
 */
class MoneyService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
) : MoneyReader {
    private val ledgerQ = database.connectorsQueries
    private val moneyQ = database.moneyQueries

    override fun summary(nowMs: Long): MoneySummary {
        val todayStart = istDayStart(nowMs, 0)
        val start7 = istDayStart(nowMs, 6)
        val start30 = istDayStart(nowMs, 29)
        val monthStart = istMonthStart(nowMs)
        val from = minOf(start30, monthStart)
        val end = istDayStart(nowMs, -1) // start of tomorrow (IST): today's later entries still count
        val entries = entriesBetween(from, end)

        fun window(startMs: Long): MoneyWindow {
            val w = entries.filter { it.at >= startMs }
            val d = w.filter { it.direction == DEBIT }
            val c = w.filter { it.direction == CREDIT }
            return MoneyWindow(d.sumOf { it.amountPaise }, c.sumOf { it.amountPaise }, d.size, c.size)
        }
        val debits30 = entries.filter { it.at >= start30 && it.direction == DEBIT }
        val payees = debits30.groupBy { PayeeCategorizer.normalize(it.counterparty) }
            .map { (_, rows) -> PayeeTotal(rows.maxBy { it.at }.counterparty, rows.sumOf { it.amountPaise }, rows.size) }
            .sortedWith(compareByDescending<PayeeTotal> { it.spentPaise }.thenBy { it.counterparty })
            .take(5)
        val categories = debits30.groupBy { it.category }
            .map { (cat, rows) -> CategoryTotal(cat, rows.sumOf { it.amountPaise }, rows.size) }
            .sortedWith(compareByDescending<CategoryTotal> { it.spentPaise }.thenBy { it.category })
        val settings = settings()
        val monthDebits = entries.filter { it.at >= monthStart && it.direction == DEBIT }
        val budgets = settings.filterKeys { it.startsWith(BUDGET_PREFIX) }.mapNotNull { (k, v) ->
            val cat = PayeeCategorizer.known(k.removePrefix(BUDGET_PREFIX)) ?: return@mapNotNull null
            val budget = v.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            BudgetStatus(cat, budget, monthDebits.filter { it.category == cat }.sumOf { it.amountPaise })
        }.sortedBy { PayeeCategorizer.ALL.indexOf(it.category) }
        val recent = ledgerQ.selectAllLedger().executeAsList()
            .sortedWith(compareByDescending<com.vaultflow.shared.store.Ledger> { it.at }.thenByDescending { it.id })
            .take(RECENT_LIMIT)
            .let { rows -> decorate(rows, settings) }
        return MoneySummary(
            nowMs = nowMs,
            today = window(todayStart),
            last7Days = window(start7),
            last30Days = window(start30),
            topPayees = payees,
            categories = categories,
            recent = recent,
            largestDebit = debits30.maxWithOrNull(compareBy<MoneyEntry> { it.amountPaise }.thenBy { it.at }),
            budgets = budgets,
            plannerConsent = settings[KEY_PLANNER_CONSENT] == CONSENT_YES,
        )
    }

    override fun plannerRows(nowMs: Long): List<ContextRow> {
        if (moneyQ.selectMoneySetting(KEY_PLANNER_CONSENT).executeAsOneOrNull()?.value_ != CONSENT_YES) return emptyList()
        val s = summary(nowMs)
        if (s.isEmpty) return emptyList()
        // Code-built from parsed numbers + the fixed category vocabulary only (no payee / notification text
        // survives), and only after the owner's explicit USER-provenance consent event: USER caps.
        val top = s.categories.take(3).joinToString(", ") { "${it.category} ${IndianRupee.formatWhole(it.spentPaise)}" }
        val over = s.overBudget.joinToString(", ") { "${it.category} over by ${IndianRupee.formatWhole(it.overByPaise)}" }
        val detail = listOfNotNull(
            "today ${IndianRupee.formatWhole(s.today.spentPaise)}",
            "7 days ${IndianRupee.formatWhole(s.last7Days.spentPaise)}",
            "30 days ${IndianRupee.formatWhole(s.last30Days.spentPaise)}",
            top.takeIf { it.isNotBlank() }?.let { "top: $it" },
            over.takeIf { it.isNotBlank() }?.let { "budget: $it" },
        ).joinToString("; ")
        return listOf(ContextRow(id = PLANNER_ROW_ID, text = "Money spent (totals only)", caps = setOf(CapSource.USER), kind = "money", detail = detail))
    }

    /** Every entry in [fromMs, toMs) with its effective category. */
    fun entriesBetween(fromMs: Long, toMs: Long): List<MoneyEntry> =
        decorate(ledgerQ.selectLedgerBetween(fromMs, toMs).executeAsList(), settings())

    fun entry(entryId: String): MoneyEntry? =
        ledgerQ.selectLedgerById(entryId).executeAsOneOrNull()?.let { decorate(listOf(it), settings()).single() }

    /**
     * The owner picks [category] for one entry. Appends `ledger.categorized` and, when [applyToPayee], a
     * `payee:<norm>` rule so future payments from that payee use it too (one transaction, one saga).
     * Returns the applied event ids (undo them in reverse order), or empty when nothing changed.
     */
    suspend fun categorize(entryId: String, category: String, applyToPayee: Boolean = true): List<Id> {
        val cat = PayeeCategorizer.known(category) ?: return emptyList()
        val row = ledgerQ.selectLedgerById(entryId).executeAsOneOrNull() ?: return emptyList()
        val cmds = mutableListOf<Command>()
        val currentOverride = moneyQ.selectCategoryOverride(entryId).executeAsOneOrNull()?.category
        if (currentOverride != cat) cmds += MoneyCommand.CategorizeLedgerEntry(Id(entryId), before = currentOverride, after = cat)
        val payeeKey = payeeKey(row.counterparty)
        if (applyToPayee && payeeKey != null) {
            val currentRule = moneyQ.selectMoneySetting(payeeKey).executeAsOneOrNull()?.value_
            if (currentRule != cat) cmds += MoneyCommand.SetMoneySetting(payeeKey, before = currentRule, after = cat)
        }
        if (cmds.isEmpty()) return emptyList()
        return applied(eventStore.append(cmds, Actor.USER))
    }

    /** Monthly budget for [category] in paise; null removes it. */
    suspend fun setBudget(category: String, paise: Long?): List<Id> {
        val cat = PayeeCategorizer.known(category) ?: return emptyList()
        return setSetting(BUDGET_PREFIX + cat, paise?.takeIf { it > 0 }?.toString())
    }

    suspend fun setPlannerConsent(granted: Boolean): List<Id> = setSetting(KEY_PLANNER_CONSENT, if (granted) CONSENT_YES else null)

    /** Undo the given events newest first (pure inverse; refused on conflict). True if every undo applied. */
    suspend fun undo(eventIds: List<Id>): Boolean {
        if (eventIds.isEmpty()) return false
        val out = eventStore.append(eventIds.reversed().map { Command.Undo(it) }, Actor.USER)
        return out.all { it is AppendOutcome.Applied }
    }

    private suspend fun setSetting(key: String, value: String?): List<Id> {
        val current = moneyQ.selectMoneySetting(key).executeAsOneOrNull()?.value_
        if (current == value) return emptyList()
        return applied(eventStore.append(listOf(MoneyCommand.SetMoneySetting(key, before = current, after = value)), Actor.USER))
    }

    private fun applied(out: List<AppendOutcome>): List<Id> = out.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }

    private fun settings(): Map<String, String> =
        moneyQ.selectAllMoneySettings().executeAsList().associate { r -> r.key to r.value_ }

    private fun decorate(rows: List<com.vaultflow.shared.store.Ledger>, settings: Map<String, String>): List<MoneyEntry> {
        val overrides = moneyQ.selectAllCategoryOverrides().executeAsList().associate { it.ledger_id to it.category }
        return rows.map { r ->
            val override = PayeeCategorizer.known(overrides[r.id])
            val rule = payeeKey(r.counterparty)?.let { PayeeCategorizer.known(settings[it]) }
            val (cat, src) = when {
                override != null -> override to SOURCE_USER
                rule != null && r.direction == DEBIT -> rule to SOURCE_PAYEE_RULE
                PayeeCategorizer.known(r.category) != null -> r.category to SOURCE_AUTO
                else -> PayeeCategorizer.guess(r.counterparty, r.direction) to SOURCE_AUTO
            }
            MoneyEntry(r.id, r.at, r.amount_paise, r.direction, r.counterparty, r.source, cat, src)
        }
    }

    companion object {
        const val DEBIT = "debit"
        const val CREDIT = "credit"
        const val SOURCE_USER = "user"
        const val SOURCE_PAYEE_RULE = "payee_rule"
        const val SOURCE_AUTO = "auto"
        const val BUDGET_PREFIX = "budget:"
        const val PAYEE_PREFIX = "payee:"
        const val KEY_PLANNER_CONSENT = "planner_consent"
        const val CONSENT_YES = "yes"
        const val PLANNER_ROW_ID = "money-summary"
        private const val RECENT_LIMIT = 30

        fun payeeKey(counterparty: String): String? =
            PayeeCategorizer.normalize(counterparty).takeIf { it.isNotEmpty() }?.let { PAYEE_PREFIX + it }

        /** Start (UTC ms) of the IST calendar day [daysBack] days before the day of [nowMs] (-1 = tomorrow). */
        fun istDayStart(nowMs: Long, daysBack: Int): Long {
            val today = IstTime.toLocalDateTime(nowMs).date
            val day: LocalDate = today.minus(DatePeriod(days = daysBack))
            return IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))
        }

        fun istMonthStart(nowMs: Long): Long {
            val today = IstTime.toLocalDateTime(nowMs).date
            return IstTime.toEpochMs(LocalDateTime(LocalDate(today.year, today.month, 1), LocalTime(0, 0)))
        }
    }
}
