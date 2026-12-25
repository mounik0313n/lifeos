package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Health profile + companion events (docs/plans/health-companion.md). They live in this package only because
 * the payload hierarchy is sealed; the domain code is in `com.vaultflow.shared.health` / `.companion`.
 *
 * Every payload is **Undoable** (a mis-typed "bp 310/85" or a wrong condition must be take-back-able):
 * - `health.profile.updated`: per-field before/after on the single profile (height, sex, consent toggles,
 *   accepted targets, ranges, routines). `inverse()` swaps them.
 * - `health.record.added` ⇄ `health.record.removed` (tombstone) for vitals, conditions, allergies, visits
 *   and check-ins: a remove affects ONLY `deleted`, an undo-generated add affects ONLY `deleted = 0`.
 * - `health.record.updated`: per-field before/after on one record.
 */
@Serializable
sealed interface HealthEventPayload : UndoablePayload {
    /** Per-field changes the undo conflict check compares against the read model (null = no check). */
    fun undoGuard(): Map<String, FieldChange>? = null
}

@Serializable
data class HealthRecordSnapshot(
    val kind: String,
    val subkind: String = "",
    val at: Long,
    val v1: Double? = null,
    val v2: Double? = null,
    val v3: Double? = null,
    val label: String = "",
    val note: String = "",
    val followUpAt: Long? = null,
    val sensitivity: String = SENSITIVITY_HEALTH,
) {
    companion object {
        const val SENSITIVITY_HEALTH = "health"
        const val SENSITIVITY_INTIMATE = "intimate"
    }
}

@Serializable
@SerialName("health.profile.updated")
data class HealthProfileUpdatedPayload(val changes: Map<String, FieldChange>) : HealthEventPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HealthProfileUpdatedPayload(changes.swapped())
    override fun undoGuard(): Map<String, FieldChange> = changes

    companion object {
        const val TYPE_NAME = "health.profile.updated"
    }
}

@Serializable
@SerialName("health.record.added")
data class HealthRecordAddedPayload(val snapshot: HealthRecordSnapshot) : HealthEventPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HealthRecordRemovedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "health.record.added"
    }
}

@Serializable
@SerialName("health.record.removed")
data class HealthRecordRemovedPayload(val snapshot: HealthRecordSnapshot) : HealthEventPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HealthRecordAddedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "health.record.removed"
    }
}

@Serializable
@SerialName("health.record.updated")
data class HealthRecordUpdatedPayload(val changes: Map<String, FieldChange>) : HealthEventPayload {
    override val typeName: String get() = TYPE_NAME
    override fun inverse(): UndoablePayload = HealthRecordUpdatedPayload(changes.swapped())
    override fun undoGuard(): Map<String, FieldChange> = changes

    companion object {
        const val TYPE_NAME = "health.record.updated"
    }
}
