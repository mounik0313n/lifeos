package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventPayload
import com.vaultflow.shared.events.ExternalRunRecordedPayload
import com.vaultflow.shared.events.PlanDraftProposedPayload
import com.vaultflow.shared.events.PlanDraftSnapshot
import com.vaultflow.shared.events.PlanDraftStatusPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id

/**
 * Slice 8d brain-tool commands. One dispatch branch in `EventStore.append()` (like [ClarifyCommand]);
 * each command names its entity, id, caps and payload. No direct DB writes.
 */
sealed interface BrainToolCommand : Command {
    val entity: String
    val entityId: Id
    val caps: List<CapSource>
    fun payload(): EventPayload

    /** `propose_plan`: a DRAFT day plan. Accepting it is a separate, undoable saga ([PlanDraftService.accept]). */
    data class ProposeDraft(
        val draftId: Id,
        val snapshot: PlanDraftSnapshot,
        override val caps: List<CapSource>,
    ) : BrainToolCommand {
        override val entity: String get() = ENTITY_PLAN_DRAFT
        override val entityId: Id get() = draftId
        override fun payload(): EventPayload = PlanDraftProposedPayload(snapshot)
    }

    data class SetDraftStatus(
        val draftId: Id,
        val before: String,
        val after: String,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : BrainToolCommand {
        override val entity: String get() = ENTITY_PLAN_DRAFT
        override val entityId: Id get() = draftId
        override fun payload(): EventPayload = PlanDraftStatusPayload(before, after)
    }

    /** Audit record of an approved EXTERNAL-local action (exit code only). */
    data class RecordExternalRun(
        val actionId: Id,
        val tool: String,
        val scriptId: String,
        val exitCode: Int?,
        val timedOut: Boolean,
        val durationMs: Long,
        override val caps: List<CapSource> = listOf(CapSource.USER),
    ) : BrainToolCommand {
        override val entity: String get() = ENTITY_EXTERNAL_RUN
        override val entityId: Id get() = actionId
        override fun payload(): EventPayload = ExternalRunRecordedPayload(tool, scriptId, exitCode, timedOut, durationMs)
    }

    companion object {
        const val ENTITY_PLAN_DRAFT = "plan_draft"
        const val ENTITY_EXTERNAL_RUN = "external_run"
    }
}
