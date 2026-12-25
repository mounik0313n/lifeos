package com.vaultflow.shared.store

import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * "The reminder follows the due" rule (real-model QA round 3, audit 2026-12-26 #4), shared by every path that moves an
 * item's due outside Ask: an ACTIVE, ONE-SHOT, still-future reminder of [itemId] that fires exactly at the old due is
 * cancelled and a new one-shot reminder is scheduled at the new due. Both commands are undoable and must be appended
 * in the same batch as the due change (one saga), so undo restores the old reminder.
 * Recurring reminders, reminders at other times, a cleared due and a due in the past are left alone.
 */
object ReminderFollow {
    data class Moved(val commands: List<Command>, val newReminderId: Id?)

    fun commands(
        queries: VaultFlowQueries,
        itemId: String,
        oldDue: Long?,
        newDue: Long?,
        nowMs: Long,
        caps: List<CapSource> = listOf(CapSource.USER),
    ): Moved {
        if (oldDue == null || newDue == null || newDue == oldDue || newDue <= nowMs) return Moved(emptyList(), null)
        val following = queries.selectActiveReminders().executeAsList()
            .filter { it.item_id == itemId && it.fire_at == oldDue && it.fire_at >= nowMs && it.rrule.isNullOrBlank() }
        if (following.isEmpty()) return Moved(emptyList(), null)
        val newId = Id.uuidv7(nowMs)
        val cmds = following.map { r ->
            Command.CancelReminder(Id(r.id), ReminderSnapshot(r.item_id, r.fire_at, r.rrule, r.channel, r.device_affinity, r.last_fired), caps)
        } + Command.ScheduleReminder(
            newId,
            ReminderSnapshot(itemId = itemId, fireAt = newDue, channel = following.first().channel, deviceAffinity = following.first().device_affinity),
            caps,
        )
        return Moved(cmds, newId)
    }
}
