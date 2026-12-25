package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.GoalUpdatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.HabitUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.ProjectUpdatedPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Slice 5a commands (goals, projects, habits, habit check-ins, block progress).
 * They are a sealed sub-family of [Command] so `EventStore.append()` needs a single dispatch branch:
 * each command names its entity, entity id, caps and the payload it becomes. No direct DB writes.
 */
sealed interface GoalsCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): UndoablePayload

    data class CreateGoal(
        val goalId: Id,
        val snapshot: GoalSnapshot,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_GOAL
        override val entityId: Id get() = goalId
        override fun payload(): UndoablePayload = GoalCreatedPayload(snapshot)
    }

    data class UpdateGoal(
        val goalId: Id,
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_GOAL
        override val entityId: Id get() = goalId
        override fun payload(): UndoablePayload = GoalUpdatedPayload(changes)
    }

    data class CreateProject(
        val projectId: Id,
        val snapshot: ProjectSnapshot,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_PROJECT
        override val entityId: Id get() = projectId
        override fun payload(): UndoablePayload = ProjectCreatedPayload(snapshot)
    }

    data class UpdateProject(
        val projectId: Id,
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_PROJECT
        override val entityId: Id get() = projectId
        override fun payload(): UndoablePayload = ProjectUpdatedPayload(changes)
    }

    data class CreateHabit(
        val habitId: Id,
        val snapshot: HabitSnapshot,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_HABIT
        override val entityId: Id get() = habitId
        override fun payload(): UndoablePayload = HabitCreatedPayload(snapshot)
    }

    data class UpdateHabit(
        val habitId: Id,
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_HABIT
        override val entityId: Id get() = habitId
        override fun payload(): UndoablePayload = HabitUpdatedPayload(changes)
    }

    data class SetHabitCheckin(
        val habitId: String,
        val day: String,
        val before: Boolean,
        val after: Boolean,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_HABIT_CHECKIN
        override val entityId: Id get() = Id(habitCheckinId(habitId, day))
        override fun payload(): UndoablePayload = HabitCheckinSetPayload(habitId, day, before, after)
    }

    data class UpdateBlockProgress(
        val blockId: String,
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : GoalsCommand {
        override val entity: String get() = ENTITY_BLOCK_PROGRESS
        override val entityId: Id get() = Id(blockId)
        override fun payload(): UndoablePayload = PlanBlockProgressPayload(changes)
    }

    companion object {
        const val ENTITY_GOAL = "goal"
        const val ENTITY_PROJECT = "project"
        const val ENTITY_HABIT = "habit"
        const val ENTITY_HABIT_CHECKIN = "habit_checkin"
        const val ENTITY_BLOCK_PROGRESS = "plan_block_progress"

        fun habitCheckinId(habitId: String, day: String): String = "hc:$habitId:$day"
    }
}
