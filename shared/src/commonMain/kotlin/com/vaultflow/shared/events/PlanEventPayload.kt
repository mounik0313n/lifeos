package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Day-planning events (ARCHITECTURE §8, Slice 5b).
 * - `plan.proposed` is Irreversible: a re-plan is a NEW proposal; individual block edits are undoable.
 * - `plan.block.updated` carries per-field before/after so `inverse()` is a pure swap.
 * - Fixed events follow the item create/delete tombstone rules.
 * - `checkin.recorded` is Irreversible (latest check-in wins; owner decision 2026-12-25).
 * - Provenance (audit fix, Slice 5a): plan events carry **ids only**. `PlanBlockSnapshot.title` and
 *   `NotTodaySnapshot.title` are always written as `""`; display joins `items` / `habits` by id. Titles may
 *   come from NOTE / NOTIF / READER-provenance items, so copying them would put untrusted text into a
 *   `plan.proposed` event. The fields stay in the schema (default `""`) so pre-fix events still decode.
 */
@Serializable
data class PlanBlockSnapshot(
    val blockId: String,
    val day: String,
    val startAt: Long,
    val endAt: Long,
    val itemId: String?,
    val kind: String,
    /** Legacy only (pre-audit events). New events write `""`; see the file KDoc. */
    val title: String = "",
    val reason: String = "",
)

@Serializable
data class NotTodaySnapshot(
    val itemId: String,
    /** Legacy only (pre-audit events). New events write `""`; the view resolves the title by id. */
    val title: String = "",
    val reason: String,
)

@Serializable
@SerialName("plan.proposed")
data class PlanProposedPayload(
    val day: String,
    val trigger: String,
    val blocks: List<PlanBlockSnapshot>,
    val supersededBlockIds: List<String>,
    val notToday: List<NotTodaySnapshot>,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "plan.proposed"
    }
}

@Serializable
@SerialName("plan.block.updated")
data class PlanBlockUpdatedPayload(
    val changes: Map<String, FieldChange>,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PlanBlockUpdatedPayload(
        changes = changes.mapValues { (_, c) -> FieldChange(before = c.after, after = c.before) },
    )

    companion object {
        const val TYPE_NAME = "plan.block.updated"
    }
}

@Serializable
data class FixedEventSnapshot(
    val title: String,
    val startAt: Long,
    val endAt: Long,
)

@Serializable
@SerialName("fixed.created")
data class FixedEventCreatedPayload(
    val snapshot: FixedEventSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = FixedEventDeletedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "fixed.created"
    }
}

@Serializable
@SerialName("fixed.deleted")
data class FixedEventDeletedPayload(
    val snapshot: FixedEventSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = FixedEventCreatedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "fixed.deleted"
    }
}

@Serializable
@SerialName("checkin.recorded")
data class CheckinRecordedPayload(
    val kind: String,
    val value: Int,
    val at: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "checkin.recorded"
        const val KIND_ENERGY = "energy"
    }
}
