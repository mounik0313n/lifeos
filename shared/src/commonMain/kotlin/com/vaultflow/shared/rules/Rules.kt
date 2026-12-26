package com.vaultflow.shared.rules

import com.vaultflow.shared.connectors.SignalKinds

/**
 * ARCHITECTURE §10 rules: `Rule = { trigger: SignalKind | Time | Place, condition: Expr, action: Command, cooldown }`.
 * [Expr] is a tiny closed AST evaluated against a [RuleContext] map: no I/O, no reflection, no loops,
 * bounded depth. Everything a condition can read is put into the context by the engine beforehand.
 */
sealed interface RuleTrigger {
    data class OnSignal(val kind: String) : RuleTrigger

    /** Fires once per IST day, at or after [minuteOfDayIst] (within [graceMin]). */
    data class AtTime(val minuteOfDayIst: Int, val graceMin: Int = 180) : RuleTrigger

    /**
     * Owner rules (2026-12-26): a watched read-model fact ("overdue tasks ≥ 1", "sleep < 6 h") checked on every
     * time tick; the condition says when, the cooldown says how often.
     */
    data object OnTick : RuleTrigger

    /** Reserved: no place connector exists on the phone yet (no location permission in Slice 10). */
    data class AtPlace(val placeId: String) : RuleTrigger
}

sealed interface RuleValue {
    data class Num(val v: Double) : RuleValue
    data class Text(val v: String) : RuleValue
    data class Bool(val v: Boolean) : RuleValue
}

data class RuleContext(val values: Map<String, RuleValue>) {
    operator fun get(key: String): RuleValue? = values[key]
    fun with(extra: Map<String, RuleValue>) = RuleContext(values + extra)

    /** Display form for templates (numbers without trailing `.0`). */
    fun display(key: String): String? = when (val v = values[key]) {
        is RuleValue.Num -> if (v.v == kotlin.math.floor(v.v) && kotlin.math.abs(v.v) < 1e15) v.v.toLong().toString() else v.v.toString()
        is RuleValue.Text -> v.v
        is RuleValue.Bool -> v.v.toString()
        null -> null
    }
}

enum class CmpOp { EQ, NE, LT, LE, GT, GE }

sealed interface Expr {
    data object Always : Expr
    data class Cmp(val key: String, val op: CmpOp, val value: RuleValue) : Expr
    data class AllOf(val of: List<Expr>) : Expr
    data class AnyOf(val of: List<Expr>) : Expr
    data class Not(val e: Expr) : Expr

    companion object {
        const val MAX_DEPTH = 8

        /** Missing keys and type mismatches evaluate to false (fail closed). */
        /** Total: too deep (or any evaluation error) → the WHOLE condition is false (fail closed, even under Not). */
        fun eval(e: Expr, ctx: RuleContext): Boolean = try {
            evalAt(e, ctx, 0)
        } catch (_: TooDeep) {
            false
        }

        private class TooDeep : RuntimeException()

        private fun evalAt(e: Expr, ctx: RuleContext, depth: Int): Boolean {
            if (depth > MAX_DEPTH) throw TooDeep()
            return when (e) {
                Always -> true
                is Cmp -> compare(ctx[e.key] ?: return false, e.op, e.value)
                is AllOf -> e.of.all { evalAt(it, ctx, depth + 1) }
                is AnyOf -> e.of.any { evalAt(it, ctx, depth + 1) }
                is Not -> !evalAt(e.e, ctx, depth + 1)
            }
        }

        private fun compare(a: RuleValue, op: CmpOp, b: RuleValue): Boolean {
            val c: Int = when {
                a is RuleValue.Num && b is RuleValue.Num -> a.v.compareTo(b.v)
                a is RuleValue.Text && b is RuleValue.Text -> a.v.compareTo(b.v)
                a is RuleValue.Bool && b is RuleValue.Bool -> if (op == CmpOp.EQ || op == CmpOp.NE) a.v.compareTo(b.v) else return false
                else -> return false
            }
            return when (op) {
                CmpOp.EQ -> c == 0
                CmpOp.NE -> c != 0
                CmpOp.LT -> c < 0
                CmpOp.LE -> c <= 0
                CmpOp.GT -> c > 0
                CmpOp.GE -> c >= 0
            }
        }
    }
}

/** A tool argument: a constant written by the rule author (USER provenance) or a context value (its source's caps). */
sealed interface RuleArg {
    data class Const(val value: String) : RuleArg
    data class FromContext(val key: String) : RuleArg
}

/** Effect goes through the SAME gates as the brain: ToolCommandBuilder → CapabilityPolicy → commit | queue | reject. */
data class RuleToolCall(
    val tool: String,
    val args: Map<String, RuleArg>,
    /** Owner rules "suggest a habit": always queue for approval, even where the policy would allow it. */
    val askFirst: Boolean = false,
)

/** Proactive notification; `{key}` placeholders are filled from the context (display only, never state). */
data class NudgeSpec(
    val title: String,
    val text: String,
    /** Owner rules: a quiet card on Rules / Activity only (no notification, outside the notification budget). */
    val quiet: Boolean = false,
)

data class RuleAction(val nudge: NudgeSpec? = null, val tool: RuleToolCall? = null)

data class Rule(
    val id: String,
    val title: String,
    val trigger: RuleTrigger,
    val condition: Expr,
    val action: RuleAction,
    val cooldownMs: Long,
)

/** §10 nudge budget: global max per IST day (shared with the Desk drift nudge) + quiet hours (IST, may wrap midnight). */
data class NudgePolicy(
    val maxPerDay: Int = 3,
    val quietStartMin: Int = 22 * 60 + 30,
    val quietEndMin: Int = 6 * 60 + 30,
)

data class RuleNudge(val nudgeId: String, val ruleId: String, val title: String, val text: String)

/** Platform boundary: Android posts a notification (with "Stop suggesting this"); tests use a fake. */
fun interface NudgeSink {
    fun post(nudge: RuleNudge)
}

/** Shipped defaults (Slice 10). Thresholds are rupees×100 (paise). */
object DefaultRules {
    const val UPI_LARGE_DEBIT = "upi_large_debit"
    const val LOW_BATTERY_DEEP_WORK = "low_battery_deep_work"
    const val STORAGE_LOW = "storage_low"
    const val EVENING_SPEND_REVIEW = "evening_spend_review"
    const val DESK_DRIFT = "desk_drift"
    const val DEFAULT_DRIFT_THRESHOLD_MIN = 10

    const val LARGE_DEBIT_PAISE = 200_000.0 // ₹2,000
    private const val MIN = 60_000L
    private const val HOUR = 3_600_000L

    val ALL: List<Rule> = all()

    /** The default rule set; Desk passes the owner's drift threshold from desk-settings.json. */
    fun all(driftThresholdMin: Int = DEFAULT_DRIFT_THRESHOLD_MIN): List<Rule> = listOf(
        Rule(
            id = DESK_DRIFT,
            title = "Desk: off-plan distraction during a plan block",
            trigger = RuleTrigger.OnSignal(SignalKinds.WORK_DRIFT),
            condition = Expr.Cmp("distraction_min", CmpOp.GE, RuleValue.Num(driftThresholdMin.toDouble())),
            action = RuleAction(nudge = NudgeSpec("Back to: {block_title}", "{distraction_min} min on {app}. Stop suggesting {app} from the tray or Settings.")),
            cooldownMs = 20 * MIN,
        ),
        Rule(
            id = UPI_LARGE_DEBIT,
            title = "Large UPI payment → log prompt",
            trigger = RuleTrigger.OnSignal("money.upi"),
            condition = Expr.AllOf(
                listOf(
                    Expr.Cmp("direction", CmpOp.EQ, RuleValue.Text("debit")),
                    Expr.Cmp("amount_paise", CmpOp.GE, RuleValue.Num(LARGE_DEBIT_PAISE)),
                ),
            ),
            action = RuleAction(nudge = NudgeSpec("₹{amount_rupees} paid to {counterparty}", "Tap to note what it was for.")),
            cooldownMs = 30 * MIN,
        ),
        Rule(
            id = LOW_BATTERY_DEEP_WORK,
            title = "Low battery before a planned block → charge",
            trigger = RuleTrigger.OnSignal("device.battery"),
            condition = Expr.AllOf(
                listOf(
                    Expr.Cmp("level", CmpOp.LE, RuleValue.Num(30.0)),
                    Expr.Cmp("charging", CmpOp.EQ, RuleValue.Bool(false)),
                    Expr.Cmp("plan.next_block_in_min", CmpOp.GE, RuleValue.Num(0.0)),
                    Expr.Cmp("plan.next_block_in_min", CmpOp.LE, RuleValue.Num(60.0)),
                ),
            ),
            action = RuleAction(nudge = NudgeSpec("Battery {level}%", "Charge before your {plan.next_block_start} block.")),
            cooldownMs = 3 * HOUR,
        ),
        Rule(
            id = STORAGE_LOW,
            title = "Storage almost full",
            trigger = RuleTrigger.OnSignal("device.storage"),
            condition = Expr.Cmp("free_mb", CmpOp.LT, RuleValue.Num(2048.0)),
            action = RuleAction(nudge = NudgeSpec("Storage almost full", "{free_mb} MB free.")),
            cooldownMs = 24 * HOUR,
        ),
        Rule(
            id = EVENING_SPEND_REVIEW,
            title = "Evening: review today's payments (adds a task)",
            trigger = RuleTrigger.AtTime(21 * 60),
            condition = Expr.Cmp("ledger.today_debit_count", CmpOp.GE, RuleValue.Num(3.0)),
            action = RuleAction(
                nudge = NudgeSpec("{ledger.today_debit_count} payments today", "Added a task to review them."),
                tool = RuleToolCall("create_item", mapOf("kind" to RuleArg.Const("task"), "title" to RuleArg.Const("Review today's payments"))),
            ),
            cooldownMs = 20 * HOUR,
        ),
    )
}
