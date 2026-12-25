package com.vaultflow.shared.store

import com.vaultflow.shared.events.BrainApprovalDecidedPayload
import com.vaultflow.shared.events.BrainStageChangedPayload
import com.vaultflow.shared.events.BrainVersionProposedPayload
import com.vaultflow.shared.events.IrreversiblePayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/** Slice 9c self-update commands. One dispatch branch in `EventStore.append()`; no direct DB writes. */
sealed interface SelfUpdateCommand : Command {
    val entity: String get() = ENTITY_BRAIN_VERSION
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): IrreversiblePayload

    data class Propose(
        val versionId: Id,
        val payload: BrainVersionProposedPayload,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : SelfUpdateCommand {
        override val entityId: Id get() = versionId
        override fun payload(): IrreversiblePayload = payload
    }

    data class ChangeStage(
        val versionId: Id,
        val from: String,
        val to: String,
        val reason: String,
        val evalReport: String? = null,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : SelfUpdateCommand {
        override val entityId: Id get() = versionId
        override fun payload(): IrreversiblePayload = BrainStageChangedPayload(versionId.value, from, to, reason, evalReport)
    }

    data class DecideApproval(
        val versionId: Id,
        val approved: Boolean,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : SelfUpdateCommand {
        override val entityId: Id get() = versionId
        override fun payload(): IrreversiblePayload =
            BrainApprovalDecidedPayload(versionId.value, if (approved) APPROVED else REJECTED)
    }

    companion object {
        const val ENTITY_BRAIN_VERSION = "brain_version"
        const val APPROVED = "approved"
        const val REJECTED = "rejected"
    }
}
