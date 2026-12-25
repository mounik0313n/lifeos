package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.HealthProfileUpdatedPayload
import com.vaultflow.shared.events.HealthRecordAddedPayload
import com.vaultflow.shared.events.HealthRecordRemovedPayload
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.events.HealthRecordUpdatedPayload
import com.vaultflow.shared.events.UndoablePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Health profile + companion commands (docs/plans/health-companion.md). A sealed sub-family of [Command]
 * (it must live in this package) so `EventStore.append()` needs one dispatch branch. No direct DB writes.
 */
sealed interface HealthCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): UndoablePayload

    data class UpdateProfile(
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : HealthCommand {
        override val entity: String get() = ENTITY_PROFILE
        override val entityId: Id get() = PROFILE_ID
        override fun payload(): UndoablePayload = HealthProfileUpdatedPayload(changes)
    }

    data class AddRecord(
        val recordId: Id,
        val snapshot: HealthRecordSnapshot,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : HealthCommand {
        override val entity: String get() = ENTITY_RECORD
        override val entityId: Id get() = recordId
        override fun payload(): UndoablePayload = HealthRecordAddedPayload(snapshot)
    }

    data class RemoveRecord(
        val recordId: Id,
        val snapshot: HealthRecordSnapshot,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : HealthCommand {
        override val entity: String get() = ENTITY_RECORD
        override val entityId: Id get() = recordId
        override fun payload(): UndoablePayload = HealthRecordRemovedPayload(snapshot)
    }

    data class UpdateRecord(
        val recordId: Id,
        val changes: Map<String, FieldChange>,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : HealthCommand {
        override val entity: String get() = ENTITY_RECORD
        override val entityId: Id get() = recordId
        override fun payload(): UndoablePayload = HealthRecordUpdatedPayload(changes)
    }

    companion object {
        const val ENTITY_PROFILE = "health_profile"
        const val ENTITY_RECORD = "health_record"
        val PROFILE_ID = Id("health_profile:me")
    }
}
