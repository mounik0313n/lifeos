package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

sealed interface Command {
    data class CreateItem(
        val itemId: Id,
        val snapshot: ItemSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class UpdateItem(
        val itemId: Id,
        val changes: Map<String, FieldChange>,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class DeleteItem(
        val itemId: Id,
        val snapshot: ItemSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class ScheduleReminder(
        val reminderId: Id,
        val snapshot: ReminderSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class CancelReminder(
        val reminderId: Id,
        val snapshot: ReminderSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordCapture(
        val captureId: Id,
        val raw: String,
        val source: String,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordReminderFired(
        val reminderId: Id,
        val firedAt: Long,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordActionRejected(
        val actionId: Id,
        val reason: String,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordSyncAcked(
        val peerNode: String,
        val maxHlc: String,
        val maxSeq: Long,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class QueueAction(
        val actionId: Id,
        val runId: String,
        val planStep: String,
        val tool: String,
        val argsJson: String,
        val diff: String,
        val risk: String,
        val expiresAt: Long,
        val caps: List<CapSource>,
    ) : Command

    data class DecideAction(
        val actionId: Id,
        val status: String,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordAgentRun(
        val runId: Id,
        val skill: String,
        val skillVer: String,
        val model: String,
        val inputHash: String,
        val planJson: String,
        val traceJson: String,
        val outcome: String,
        val latencyMs: Long,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    /** A new day plan (task blocks only; fixed events live in `fixed_events`). */
    data class ProposePlan(
        val day: String,
        val trigger: String,
        val blocks: List<PlanBlockSnapshot>,
        val supersededBlockIds: List<String>,
        val notToday: List<NotTodaySnapshot>,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    /** Per-field before/after edit of one plan block (`locked`, `startAt`, `endAt`). */
    data class UpdatePlanBlock(
        val blockId: String,
        val changes: Map<String, FieldChange>,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class CreateFixedEvent(
        val fixedEventId: Id,
        val snapshot: FixedEventSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class DeleteFixedEvent(
        val fixedEventId: Id,
        val snapshot: FixedEventSnapshot,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    data class RecordCheckin(
        val checkinId: Id,
        val kind: String,
        val value: Int,
        val at: Long,
        val caps: List<CapSource> = listOf(CapSource.USER),
    ) : Command

    /** Submits the pure payload inverse() of a prior Undoable event via EventStore.append(). */
    data class Undo(
        val targetEventId: Id,
    ) : Command
}
