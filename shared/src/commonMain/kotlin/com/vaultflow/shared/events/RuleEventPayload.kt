package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Owner-made rules (owner decision 2026-12-26, ARCHITECTURE §10; docs/plans/rules-and-activity.md).
 * Every payload is **Undoable** and pure:
 * - `rule.created` ⇄ `rule.deleted` (tombstone, like `skill.created` / `skill.deleted`);
 * - `rule.updated` carries the whole before/after [RuleSpec] (pure swap);
 * - `rule.enabled.set` carries before/after (pure swap), so a toggle never clobbers a concurrent edit.
 * The read model is an in-memory fold of these events ([com.vaultflow.shared.rules.UserRuleFold]); no table.
 */
@Serializable
sealed interface RulePayload : UndoablePayload

/**
 * One rule in plain words: WHEN [whenKind] (a time of day, or a watched signal crossing [threshold])
 * AND (optional) on [days] / between [fromMin]–[toMin] THEN [action] with [text], at most once per [cooldownMin].
 * [runsOn] = the one device that evaluates it ("phone" | "desk"), so a synced rule never fires twice.
 * All times are IST minutes of day (display/scheduling only; firing times are stored as UTC ms).
 */
@Serializable
data class RuleSpec(
    val title: String,
    /** "time" or a [com.vaultflow.shared.rules.RuleSignal] id (task_overdue, habit_missed, focus_long, …). */
    val whenKind: String,
    /** IST minute of day for "time" rules. */
    val atMin: Int = 18 * 60,
    /** Signal threshold (count, minutes or hours, see RuleSignal.unit). */
    val threshold: Int = 0,
    /** ISO weekdays 1 (Mon) … 7 (Sun); empty = every day. */
    val days: List<Int> = emptyList(),
    val fromMin: Int? = null,
    val toMin: Int? = null,
    /** "remind" (notification) | "task" (adds a task) | "habit" (suggests a habit, asks first) | "nudge" (quiet card). */
    val action: String,
    /** Notification text / task title / habit title (the owner's own words). */
    val text: String,
    val cooldownMin: Int = 24 * 60,
    val runsOn: String = "phone",
    val enabled: Boolean = true,
    /** Template id the rule started from (null = built from scratch). */
    val template: String? = null,
)

@Serializable
@SerialName("rule.created")
data class RuleCreatedPayload(val spec: RuleSpec) : RulePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = RuleDeletedPayload(spec)

    companion object {
        const val TYPE_NAME = "rule.created"
    }
}

@Serializable
@SerialName("rule.deleted")
data class RuleDeletedPayload(val spec: RuleSpec) : RulePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = RuleCreatedPayload(spec)

    companion object {
        const val TYPE_NAME = "rule.deleted"
    }
}

@Serializable
@SerialName("rule.updated")
data class RuleUpdatedPayload(val before: RuleSpec, val after: RuleSpec) : RulePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = RuleUpdatedPayload(after, before)

    companion object {
        const val TYPE_NAME = "rule.updated"
    }
}

@Serializable
@SerialName("rule.enabled.set")
data class RuleEnabledSetPayload(val before: Boolean, val after: Boolean) : RulePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = RuleEnabledSetPayload(after, before)

    companion object {
        const val TYPE_NAME = "rule.enabled.set"
    }
}
