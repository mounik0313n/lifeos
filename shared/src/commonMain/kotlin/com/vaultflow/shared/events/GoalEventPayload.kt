package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 5a planning-input events (ARCHITECTURE §2.2, §8): goals, projects, habits, habit check-ins,
 * and plan-block progress (Start / Done / Skip).
 *
 * Every payload here is **Undoable**:
 * - `*.created` ⇄ `*.deleted` (tombstone) exactly like `item.created` / `item.deleted`: a delete affects
 *   ONLY `deleted`, and an undo-generated create affects ONLY `deleted = 0`.
 * - `*.updated`, `habit.checkin.set` and `plan.block.progress` carry per-field before/after, so
 *   `inverse()` is a pure swap. Archive / unarchive is an update of `status` (`active` ⇄ `archived`).
 * - Block Start / Done / Skip are Undoable (not Irreversible): they are user statements about a plan
 *   block that a mis-tap must be able to take back, same as lock / move. Irreversible stays reserved
 *   for facts the user cannot retract (capture received, reminder fired, energy check-in, acks).
 */
@Serializable
data class GoalSnapshot(
    val title: String,
    val area: String = "",
    val metric: String = "",
    val target: String = "",
    val period: String = "",
    val status: String = STATUS_ACTIVE,
)

@Serializable
data class ProjectSnapshot(
    val title: String,
    val goalId: String? = null,
    val area: String = "",
    val status: String = STATUS_ACTIVE,
    val deadline: Long? = null,
)

@Serializable
data class HabitSnapshot(
    val title: String,
    val schedule: String = "daily",
    val target: String = "",
    val durationMin: Int = 15,
    val status: String = STATUS_ACTIVE,
)

const val STATUS_ACTIVE = "active"
const val STATUS_ARCHIVED = "archived"

@Serializable
@SerialName("goal.created")
data class GoalCreatedPayload(val snapshot: GoalSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = GoalDeletedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "goal.created"
    }
}

@Serializable
@SerialName("goal.deleted")
data class GoalDeletedPayload(val snapshot: GoalSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = GoalCreatedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "goal.deleted"
    }
}

@Serializable
@SerialName("goal.updated")
data class GoalUpdatedPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = GoalUpdatedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "goal.updated"
    }
}

@Serializable
@SerialName("project.created")
data class ProjectCreatedPayload(val snapshot: ProjectSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = ProjectDeletedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "project.created"
    }
}

@Serializable
@SerialName("project.deleted")
data class ProjectDeletedPayload(val snapshot: ProjectSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = ProjectCreatedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "project.deleted"
    }
}

@Serializable
@SerialName("project.updated")
data class ProjectUpdatedPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = ProjectUpdatedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "project.updated"
    }
}

@Serializable
@SerialName("habit.created")
data class HabitCreatedPayload(val snapshot: HabitSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HabitDeletedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "habit.created"
    }
}

@Serializable
@SerialName("habit.deleted")
data class HabitDeletedPayload(val snapshot: HabitSnapshot) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HabitCreatedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "habit.deleted"
    }
}

@Serializable
@SerialName("habit.updated")
data class HabitUpdatedPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HabitUpdatedPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "habit.updated"
    }
}

/** "Done today" for one habit on one IST day. Entity id is `hc:<habitId>:<day>` (deterministic). */
@Serializable
@SerialName("habit.checkin.set")
data class HabitCheckinSetPayload(
    val habitId: String,
    val day: String,
    val before: Boolean,
    val after: Boolean,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = copy(before = after, after = before)

    companion object {
        const val TYPE_NAME = "habit.checkin.set"
    }
}

/**
 * Start / Done / Skip of a plan block. Fields: `status` (planned|started|done|skipped),
 * `startedAt`, `finishedAt`, `skips`. Entity id = the plan block id.
 */
@Serializable
@SerialName("plan.block.progress")
data class PlanBlockProgressPayload(override val changes: Map<String, FieldChange>) : UndoablePayload, FieldUpdatePayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = PlanBlockProgressPayload(changes.swapped())

    companion object {
        const val TYPE_NAME = "plan.block.progress"
    }
}

/**
 * Marker for Slice 5a per-field update payloads so `EventStore`'s undo conflict check
 * ("current value must equal `after`") covers them without listing each class.
 * Plain (non-sealed, non-serialized) interface: it does not take part in the payload hierarchy.
 */
interface FieldUpdatePayload {
    val changes: Map<String, FieldChange>
}

internal fun Map<String, FieldChange>.swapped(): Map<String, FieldChange> =
    mapValues { (_, c) -> FieldChange(before = c.after, after = c.before) }
