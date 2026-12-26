package com.vaultflow.shared.rules

import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.RuleCreatedPayload
import com.vaultflow.shared.events.RuleDeletedPayload
import com.vaultflow.shared.events.RuleEnabledSetPayload
import com.vaultflow.shared.events.RulePayload
import com.vaultflow.shared.events.RuleSpec
import com.vaultflow.shared.events.RuleUpdatedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Owner-made rules (owner decision 2026-12-26, docs/plans/rules-and-activity.md): the "WHEN … AND … THEN …" builder
 * on Rules. A [RuleSpec] lives in `rule.*` events; [UserRuleFold] folds them; [UserRuleCompiler] turns a spec into an
 * ordinary [Rule] that the existing [RulesEngine] evaluates through the same gates, cooldown and nudge budget.
 */

/** What a rule can watch. [key] = the [RuleContext] key the engine fills from read models (never from Expr). */
enum class RuleSignal(
    val id: String,
    val key: String,
    val op: CmpOp,
    val unit: Measure,
    val defaultThreshold: Int,
    val min: Int,
    val max: Int,
    /** "any" = every device has the data (synced read models); "desk" = laptop-only signal. */
    val device: String,
) {
    TASK_OVERDUE("task_overdue", "tasks.overdue_count", CmpOp.GE, Measure.COUNT, 1, 1, 50, ANY),
    HABIT_MISSED("habit_missed", "habits.missed_yesterday", CmpOp.GE, Measure.COUNT, 1, 1, 20, ANY),
    FOCUS_LONG("focus_long", "focus.minutes", CmpOp.GE, Measure.MINUTES, 50, 10, 240, ANY),
    SLEEP_SHORT("sleep_short", "sleep.last_night_h", CmpOp.LT, Measure.HOURS, 6, 3, 10, ANY),
    LOW_ENERGY("low_energy", "energy.last", CmpOp.LE, Measure.LEVEL, 2, 1, 4, ANY),
    LAPTOP_DRIFT("laptop_drift", "distraction_min", CmpOp.GE, Measure.MINUTES, 10, 5, 120, DESK),
    SCREEN_TIME("screen_time", "screen.today_min", CmpOp.GE, Measure.MINUTES, 180, 15, 900, ANY),
    ;

    enum class Measure { COUNT, MINUTES, HOURS, LEVEL }

    companion object {
        fun of(id: String): RuleSignal? = entries.firstOrNull { it.id == id }
    }
}

private const val ANY = "any"
private const val DESK = "desk"

object RuleActions {
    const val REMIND = "remind"
    const val TASK = "task"
    const val HABIT = "habit"
    const val NUDGE = "nudge"
    val ALL = listOf(REMIND, TASK, HABIT, NUDGE)
}

object RuleDevices {
    const val PHONE = "phone"
    const val DESK = "desk"
}

/** One owner rule as folded from the log. [userOnly] = every event so far is USER provenance. */
data class UserRule(
    val id: String,
    val spec: RuleSpec,
    val enabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val userOnly: Boolean,
)

data class UserRuleEventRecord(
    val eventId: String,
    val ruleId: String,
    val wallMs: Long,
    val caps: List<CapSource>,
    val payload: RulePayload,
)

/**
 * Pure fold of `rule.*` events (HLC order) into the owner's rules. Later HLC wins (spec and enabled separately),
 * deletes are tombstones and an undo-generated create only revives the row.
 */
object UserRuleFold {
    private class Mut(val id: String, var spec: RuleSpec, var enabled: Boolean, val createdAt: Long, var updatedAt: Long, var userOnly: Boolean) {
        var deleted = false
    }

    fun fold(events: List<UserRuleEventRecord>): List<UserRule> = foldAll(events).filter { !it.deleted }.map { it.toRule() }

    private fun Mut.toRule() = UserRule(id, spec, enabled, createdAt, updatedAt, userOnly)

    private fun foldAll(events: List<UserRuleEventRecord>): List<Mut> {
        val rules = LinkedHashMap<String, Mut>()
        for (e in events) {
            val trusted = CapSource.isTrustedOnly(e.caps)
            when (val p = e.payload) {
                is RuleCreatedPayload -> {
                    val existing = rules[e.ruleId]
                    if (existing != null) {
                        existing.deleted = false
                        existing.updatedAt = e.wallMs
                    } else {
                        rules[e.ruleId] = Mut(e.ruleId, p.spec, p.spec.enabled, e.wallMs, e.wallMs, trusted)
                    }
                }
                is RuleDeletedPayload -> rules[e.ruleId]?.let { it.deleted = true; it.updatedAt = e.wallMs }
                is RuleUpdatedPayload -> rules[e.ruleId]?.let { it.spec = p.after.copy(enabled = it.enabled); it.updatedAt = e.wallMs }
                is RuleEnabledSetPayload -> rules[e.ruleId]?.let { it.enabled = p.after; it.spec = it.spec.copy(enabled = p.after); it.updatedAt = e.wallMs }
            }
            rules[e.ruleId]?.let { if (!trusted) it.userOnly = false }
        }
        return rules.values.toList()
    }

    fun records(database: VaultFlowDatabase, ruleId: String? = null): List<UserRuleEventRecord> {
        val q = database.activityQueries
        val rows = if (ruleId == null) {
            q.selectRuleEvents().executeAsList().map { Raw(it.id, it.hlc, it.entity_id, it.payload, it.caps) }
        } else {
            q.selectRuleEventsFor(ruleId).executeAsList().map { Raw(it.id, it.hlc, it.entity_id, it.payload, it.caps) }
        }
        return rows.mapNotNull { r ->
            val payload = runCatching { EventCodec.decodePayload(r.payload) }.getOrNull() as? RulePayload ?: return@mapNotNull null
            UserRuleEventRecord(r.id, r.entityId, r.hlc.substringBefore('-').toLongOrNull() ?: 0L, EventCodec.decodeCaps(r.caps), payload)
        }
    }

    private class Raw(val id: String, val hlc: String, val entityId: String, val payload: ByteArray, val caps: String?)

    fun read(database: VaultFlowDatabase): List<UserRule> = fold(records(database))

    /** Undo guard (EventStore): an update / toggle is undone only while the rule still holds this event's value. */
    fun undoGuard(payload: RulePayload): Map<String, FieldChange>? = when (payload) {
        is RuleUpdatedPayload -> mapOf(FIELD_SPEC to FieldChange(specJson(payload.before), specJson(payload.after)))
        is RuleEnabledSetPayload -> mapOf(FIELD_ENABLED to FieldChange(JsonPrimitive(payload.before), JsonPrimitive(payload.after)))
        is RuleCreatedPayload, is RuleDeletedPayload -> null
    }

    /** Current value of [field] for [ruleId] (null = no such rule). */
    fun fieldValue(database: VaultFlowDatabase, ruleId: String, field: String): JsonElement? {
        val r = foldAll(records(database, ruleId)).firstOrNull() ?: return null
        return when (field) {
            FIELD_SPEC -> specJson(r.spec)
            FIELD_ENABLED -> JsonPrimitive(r.enabled)
            else -> null
        }
    }

    /** The spec without its enabled flag (toggles are their own event). */
    private fun specJson(s: RuleSpec): JsonElement = JsonPrimitive(EventCodec.json.encodeToString(RuleSpec.serializer(), s.copy(enabled = true)))

    const val FIELD_SPEC = "spec"
    const val FIELD_ENABLED = "enabled"
}

/** Spec → engine [Rule]. Deterministic and total (an invalid spec compiles to null and never runs). */
object UserRuleCompiler {
    private const val MIN = 60_000L
    const val KEY_WEEKDAY = "now.weekday"
    const val KEY_MINUTE = "now.minute_of_day"

    fun compile(rule: UserRule): Rule? {
        val s = rule.spec
        if (RuleValidator.check(s) != null) return null
        val conds = mutableListOf<Expr>()
        val signal = RuleSignal.of(s.whenKind)
        val trigger: RuleTrigger = when {
            s.whenKind == WHEN_TIME -> RuleTrigger.AtTime(s.atMin, graceMin = 180)
            signal == RuleSignal.LAPTOP_DRIFT -> RuleTrigger.OnSignal(SignalKinds.WORK_DRIFT)
            signal != null -> RuleTrigger.OnTick
            else -> return null
        }
        if (signal != null) conds += Expr.Cmp(signal.key, signal.op, RuleValue.Num(s.threshold.toDouble()))
        if (s.days.isNotEmpty() && s.days.size < 7) conds += Expr.AnyOf(s.days.sorted().map { Expr.Cmp(KEY_WEEKDAY, CmpOp.EQ, RuleValue.Num(it.toDouble())) })
        s.fromMin?.let { conds += Expr.Cmp(KEY_MINUTE, CmpOp.GE, RuleValue.Num(it.toDouble())) }
        s.toMin?.let { conds += Expr.Cmp(KEY_MINUTE, CmpOp.LT, RuleValue.Num(it.toDouble())) }
        val text = s.text.trim()
        val action = when (s.action) {
            RuleActions.REMIND -> RuleAction(nudge = NudgeSpec(s.title.trim(), text))
            RuleActions.NUDGE -> RuleAction(nudge = NudgeSpec(s.title.trim(), text, quiet = true))
            RuleActions.TASK -> RuleAction(
                nudge = NudgeSpec(s.title.trim(), text, quiet = true),
                tool = RuleToolCall("create_item", mapOf("kind" to RuleArg.Const("task"), "title" to RuleArg.Const(text))),
            )
            RuleActions.HABIT -> RuleAction(
                nudge = NudgeSpec(s.title.trim(), text, quiet = true),
                tool = RuleToolCall("create_habit", mapOf("title" to RuleArg.Const(text), "schedule" to RuleArg.Const("daily")), askFirst = true),
            )
            else -> return null
        }
        return Rule(
            id = rule.id,
            title = s.title.trim(),
            trigger = trigger,
            condition = when (conds.size) {
                0 -> Expr.Always
                1 -> conds.single()
                else -> Expr.AllOf(conds)
            },
            action = action,
            cooldownMs = s.cooldownMin.coerceAtLeast(RuleValidator.MIN_COOLDOWN_MIN) * MIN,
        )
    }

    const val WHEN_TIME = "time"
}

/** Builder validation; returns a short code (shown in plain words by the UI) or null when the spec is fine. */
object RuleValidator {
    const val MIN_COOLDOWN_MIN = 30
    val COOLDOWNS = listOf(30, 60, 180, 24 * 60, 7 * 24 * 60)

    fun check(s: RuleSpec): String? {
        if (s.title.isBlank() || s.title.trim().length > 60) return "title"
        if (s.text.isBlank() || s.text.trim().length > 120) return "text"
        if (s.action !in RuleActions.ALL) return "action"
        if (s.runsOn != RuleDevices.PHONE && s.runsOn != RuleDevices.DESK) return "device"
        if (s.days.any { it !in 1..7 }) return "days"
        if (s.cooldownMin < MIN_COOLDOWN_MIN || s.cooldownMin > 7 * 24 * 60) return "cooldown"
        if (s.fromMin != null && s.fromMin !in 0..1439) return "window"
        if (s.toMin != null && s.toMin !in 1..1440) return "window"
        if (s.fromMin != null && s.toMin != null && s.fromMin >= s.toMin) return "window"
        if (s.whenKind == UserRuleCompiler.WHEN_TIME) {
            if (s.atMin !in 0..1439) return "time"
            return null
        }
        val sig = RuleSignal.of(s.whenKind) ?: return "when"
        if (s.threshold !in sig.min..sig.max) return "threshold"
        if (sig.device == DESK && s.runsOn != RuleDevices.DESK) return "device"
        return null
    }
}

/** Quick starts on Rules (synthetic-free: each is a plain spec the owner can edit before saving). */
object RuleTemplates {
    data class Template(val id: String, val spec: (device: String) -> RuleSpec)

    val ALL: List<Template> = listOf(
        Template("evening_walk") { d -> RuleSpec("Evening walk", UserRuleCompiler.WHEN_TIME, atMin = 18 * 60 + 30, action = RuleActions.REMIND, text = "Time for a 20 minute walk.", runsOn = d, template = "evening_walk") },
        Template("overdue_sweep") { d -> RuleSpec("Overdue sweep", RuleSignal.TASK_OVERDUE.id, threshold = 1, fromMin = 9 * 60, toMin = 18 * 60, action = RuleActions.NUDGE, text = "Some tasks are past due. Pick one, or move them.", runsOn = d, template = "overdue_sweep") },
        Template("focus_break") { _ -> RuleSpec("Focus break", RuleSignal.FOCUS_LONG.id, threshold = 50, action = RuleActions.REMIND, text = "Long focus block. Stand up and stretch.", cooldownMin = 60, runsOn = RuleDevices.DESK, template = "focus_break") },
        Template("short_sleep") { d -> RuleSpec("Short night", RuleSignal.SLEEP_SHORT.id, threshold = 6, fromMin = 7 * 60, toMin = 12 * 60, action = RuleActions.NUDGE, text = "Short night. Keep today light and plan one deep block.", runsOn = d, template = "short_sleep") },
        Template("low_energy_walk") { d -> RuleSpec("Low energy", RuleSignal.LOW_ENERGY.id, threshold = 2, action = RuleActions.HABIT, text = "10 minute walk", cooldownMin = 180, runsOn = d, template = "low_energy_walk") },
        Template("screen_cap") { _ -> RuleSpec("Screen time cap", RuleSignal.SCREEN_TIME.id, threshold = 180, action = RuleActions.REMIND, text = "Phone time today: {screen.today_min} min. Put it down for a bit.", runsOn = RuleDevices.PHONE, template = "screen_cap") },
        Template("missed_habit") { d -> RuleSpec("Missed habit", RuleSignal.HABIT_MISSED.id, threshold = 1, fromMin = 8 * 60, toMin = 11 * 60, action = RuleActions.NUDGE, text = "A habit slipped yesterday. A small version today keeps the streak alive.", runsOn = d, template = "missed_habit") },
        Template("weekly_review") { d -> RuleSpec("Weekly review", UserRuleCompiler.WHEN_TIME, atMin = 18 * 60, days = listOf(7), action = RuleActions.TASK, text = "Weekly review", cooldownMin = 7 * 24 * 60, runsOn = d, template = "weekly_review") },
        Template("back_to_plan") { _ -> RuleSpec("Back to plan", RuleSignal.LAPTOP_DRIFT.id, threshold = 15, action = RuleActions.REMIND, text = "Off plan for a while. Back to your block?", cooldownMin = 60, runsOn = RuleDevices.DESK, template = "back_to_plan") },
    )

    fun of(id: String): Template? = ALL.firstOrNull { it.id == id }
}
