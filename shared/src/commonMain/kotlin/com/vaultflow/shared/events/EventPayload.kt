package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
sealed interface EventPayload {
    /** Stable event type identifier matching the `@SerialName`. */
    val typeName: String
}

@Serializable
sealed interface UndoablePayload : EventPayload {
    /** Pure inverse with no DB lookup and no envelope parameters. */
    fun inverse(): UndoablePayload
}

@Serializable
sealed interface IrreversiblePayload : EventPayload

@Serializable
data class FieldChange(
    val before: JsonElement?,
    val after: JsonElement?,
)

@Serializable
data class ItemSnapshot(
    val kind: String,
    val title: String,
    val body: String = "",
    val area: String? = null,
    val projectId: String? = null,
    val status: String = "open",
    val priority: Int = 0,
    val energy: Int? = null,
    val estimateMin: Int? = null,
    val dueAt: Long? = null,
    val scheduledAt: Long? = null,
    val sensitivity: String = "normal",
)

@Serializable
@SerialName("item.created")
data class ItemCreatedPayload(
    val snapshot: ItemSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = ItemDeletedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "item.created"
    }
}

@Serializable
@SerialName("item.deleted")
data class ItemDeletedPayload(
    val snapshot: ItemSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = ItemCreatedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "item.deleted"
    }
}

@Serializable
@SerialName("item.updated")
data class ItemUpdatedPayload(
    val changes: Map<String, FieldChange>,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = ItemUpdatedPayload(
        changes = changes.mapValues { (_, c) -> FieldChange(before = c.after, after = c.before) },
    )

    companion object {
        const val TYPE_NAME = "item.updated"
    }
}

@Serializable
data class ReminderSnapshot(
    val itemId: String? = null,
    val fireAt: Long,
    val rrule: String? = null,
    val channel: String = "notification",
    val deviceAffinity: String = "phone",
    val lastFired: Long? = null,
)

@Serializable
@SerialName("reminder.scheduled")
data class ReminderScheduledPayload(
    val snapshot: ReminderSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = ReminderCancelledPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "reminder.scheduled"
    }
}

@Serializable
@SerialName("reminder.cancelled")
data class ReminderCancelledPayload(
    val snapshot: ReminderSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = ReminderScheduledPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "reminder.cancelled"
    }
}

@Serializable
@SerialName("capture.received")
data class CaptureReceivedPayload(
    val raw: String,
    val source: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "capture.received"
    }
}

@Serializable
@SerialName("reminder.fired")
data class ReminderFiredPayload(
    val reminderId: String,
    val firedAt: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "reminder.fired"
    }
}

@Serializable
@SerialName("action.rejected")
data class ActionRejectedPayload(
    val actionId: String,
    val reason: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "action.rejected"
    }
}

@Serializable
@SerialName("sync.acked")
data class SyncAckedPayload(
    val peerNode: String,
    val maxHlc: String,
    val maxSeq: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "sync.acked"
    }
}

@Serializable
@SerialName("action.queued")
data class ActionQueuedPayload(
    val runId: String,
    val planStep: String,
    val tool: String,
    val argsJson: String,
    val diff: String,
    val risk: String,
    val expiresAt: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "action.queued"
    }
}

@Serializable
@SerialName("action.decided")
data class ActionDecidedPayload(
    val actionId: String,
    val status: String, // "approved" | "rejected" | "expired"
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "action.decided"
    }
}

@Serializable
@SerialName("agent.run_recorded")
data class AgentRunRecordedPayload(
    val skill: String,
    val skillVer: String,
    val model: String,
    val inputHash: String,
    val planJson: String,
    val traceJson: String,
    val outcome: String,
    val latencyMs: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "agent.run_recorded"
    }
}
