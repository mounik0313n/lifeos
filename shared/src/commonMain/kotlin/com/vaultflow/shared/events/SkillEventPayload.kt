package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Skill map events (owner decision 2026-12-26, ARCHITECTURE §5). Every payload is **Undoable**:
 * - `skill.created` ⇄ `skill.deleted` (tombstone, like `goal.created` / `goal.deleted`).
 * - `skill.updated` carries per-field before/after (level, area, keywords), so `inverse()` is a pure swap.
 * - `skill.practice.logged` ⇄ `skill.practice.removed` (a mis-logged session can be taken back).
 * - `skill.target.set` carries the whole before/after target profile (pure swap).
 * - `skill.plan.proposed` ⇄ `skill.plan.withdrawn`; `skill.plan.status` (draft → accepted / rejected) is a swap.
 *
 * The skill read model is an in-memory fold of these events ([com.vaultflow.shared.skills.SkillFold]): no table,
 * so the Projector has nothing to write (and nothing can be written directly).
 */
@Serializable
sealed interface SkillPayload : UndoablePayload

@Serializable
data class SkillSnapshot(
    val name: String,
    val area: String = "",
    /** Self-rated level 0..5 (0 = none, 5 = expert). */
    val level: Int = 0,
    /** Lower-case words / repo names that count as evidence for this skill (WorkSensor repos, habits, goals). */
    val keywords: List<String> = emptyList(),
)

@Serializable
data class SkillTargetEntry(val skill: String, val level: Int)

@Serializable
data class SkillTargetProfile(
    val name: String,
    val targets: List<SkillTargetEntry>,
    /** Weekly practice budget in minutes for the learning plan. */
    val weeklyMinutes: Int = 300,
)

@Serializable
data class SkillPlanBlock(
    val skill: String,
    /** IST day `YYYY-MM-DD`. */
    val day: String,
    /** IST minute of day the block starts. */
    val startMin: Int,
    val minutes: Int,
    val action: String,
)

@Serializable
@SerialName("skill.created")
data class SkillCreatedPayload(val snapshot: SkillSnapshot) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillDeletedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "skill.created"
    }
}

@Serializable
@SerialName("skill.deleted")
data class SkillDeletedPayload(val snapshot: SkillSnapshot) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillCreatedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "skill.deleted"
    }
}

@Serializable
@SerialName("skill.updated")
data class SkillUpdatedPayload(val changes: Map<String, FieldChange>) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillUpdatedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "skill.updated"
    }
}

@Serializable
@SerialName("skill.practice.logged")
data class SkillPracticeLoggedPayload(val skillId: String, val minutes: Int, val at: Long) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillPracticeRemovedPayload(skillId, minutes, at)

    companion object {
        const val TYPE_NAME = "skill.practice.logged"
    }
}

@Serializable
@SerialName("skill.practice.removed")
data class SkillPracticeRemovedPayload(val skillId: String, val minutes: Int, val at: Long) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillPracticeLoggedPayload(skillId, minutes, at)

    companion object {
        const val TYPE_NAME = "skill.practice.removed"
    }
}

@Serializable
@SerialName("skill.target.set")
data class SkillTargetSetPayload(val before: SkillTargetProfile?, val after: SkillTargetProfile?) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillTargetSetPayload(after, before)

    companion object {
        const val TYPE_NAME = "skill.target.set"
    }
}

@Serializable
@SerialName("skill.plan.proposed")
data class SkillPlanProposedPayload(val weekStart: String, val blocks: List<SkillPlanBlock>) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillPlanWithdrawnPayload(weekStart, blocks)

    companion object {
        const val TYPE_NAME = "skill.plan.proposed"
    }
}

@Serializable
@SerialName("skill.plan.withdrawn")
data class SkillPlanWithdrawnPayload(val weekStart: String, val blocks: List<SkillPlanBlock>) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillPlanProposedPayload(weekStart, blocks)

    companion object {
        const val TYPE_NAME = "skill.plan.withdrawn"
    }
}

@Serializable
@SerialName("skill.plan.status")
data class SkillPlanStatusPayload(val before: String, val after: String) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillPlanStatusPayload(after, before)

    companion object {
        const val TYPE_NAME = "skill.plan.status"
        const val DRAFT = "draft"
        const val ACCEPTED = "accepted"
        const val REJECTED = "rejected"
    }
}

/**
 * Dynamic skill map (skill-map-dynamic, 2026-12-26): the owner tapped "Hide" on a skill suggested from their own
 * work. [key] = the lower-case skill key; [name] is kept for display / undo. `inverse()` restores the suggestion.
 */
@Serializable
@SerialName("skill.suggestion.hidden")
data class SkillSuggestionHiddenPayload(val key: String, val name: String) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillSuggestionRestoredPayload(key, name)

    companion object {
        const val TYPE_NAME = "skill.suggestion.hidden"
    }
}

@Serializable
@SerialName("skill.suggestion.restored")
data class SkillSuggestionRestoredPayload(val key: String, val name: String) : SkillPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = SkillSuggestionHiddenPayload(key, name)

    companion object {
        const val TYPE_NAME = "skill.suggestion.restored"
    }
}
