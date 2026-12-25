package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ARCHITECTURE §2.2 `people` (Google Takeout bridge: Contacts .vcf). [phone] / [email] are null unless the
 * owner ticked "also store phone numbers and emails" for that import.
 */
@Serializable
data class PersonSnapshot(
    val name: String,
    val relation: String? = null,
    val cadenceDays: Int? = null,
    val phone: String? = null,
    val email: String? = null,
)

/** Undoable; inverse = [PersonDeletedPayload] (tombstone, never a physical delete). */
@Serializable
@SerialName("person.created")
data class PersonCreatedPayload(
    val snapshot: PersonSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PersonDeletedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "person.created"
    }
}

/** Undoable; affects only `deleted` (LWW); the snapshot is informational, like `item.deleted`. */
@Serializable
@SerialName("person.deleted")
data class PersonDeletedPayload(
    val snapshot: PersonSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PersonCreatedPayload(snapshot = snapshot)

    companion object {
        const val TYPE_NAME = "person.deleted"
    }
}
