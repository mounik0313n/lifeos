package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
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

    /** Submits the pure payload inverse() of a prior Undoable event via EventStore.append(). */
    data class Undo(
        val targetEventId: Id,
    ) : Command
}
