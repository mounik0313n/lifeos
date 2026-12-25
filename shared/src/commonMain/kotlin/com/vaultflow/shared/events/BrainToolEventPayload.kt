package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 8d brain-tool events (ARCHITECTURE §5 tool registry: `propose_plan` = "plan blocks in draft state",
 * `run_script` / `open_workspace` = EXTERNAL-local on Desk).
 *
 * Plan drafts (read model `plan_drafts`, synced, LWW by HLC):
 * - `plan.draft.proposed` / `plan.draft.withdrawn` are a pure create/tombstone pair (like item.created /
 *   item.deleted): withdrawn affects ONLY `status`; an undo-generated proposed affects ONLY `status = draft`.
 * - `plan.draft.status_set` carries before/after (`draft` → `accepted` | `rejected`), so its inverse is a pure swap.
 * - Drafts carry block ids, times and item ids only, never titles (same provenance rule as `plan.proposed`).
 *
 * `external.ran` is Irreversible: a script that ran cannot be un-run. It records the allowlisted id and the
 * exit code only (never the command line or any output).
 */
@Serializable
data class PlanDraftSnapshot(
    val day: String,
    /** `day` | `morning` | `afternoon` | `evening`. */
    val scope: String,
    val blocks: List<PlanBlockSnapshot>,
    val supersededBlockIds: List<String> = emptyList(),
    val notToday: List<NotTodaySnapshot> = emptyList(),
)

@Serializable
@SerialName("plan.draft.proposed")
data class PlanDraftProposedPayload(
    val snapshot: PlanDraftSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PlanDraftWithdrawnPayload(snapshot)

    companion object {
        const val TYPE_NAME = "plan.draft.proposed"
    }
}

@Serializable
@SerialName("plan.draft.withdrawn")
data class PlanDraftWithdrawnPayload(
    val snapshot: PlanDraftSnapshot,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PlanDraftProposedPayload(snapshot)

    companion object {
        const val TYPE_NAME = "plan.draft.withdrawn"
    }
}

@Serializable
@SerialName("plan.draft.status_set")
data class PlanDraftStatusPayload(
    val before: String,
    val after: String,
) : UndoablePayload {
    override val typeName: String get() = TYPE_NAME

    override fun inverse(): UndoablePayload = PlanDraftStatusPayload(before = after, after = before)

    companion object {
        const val TYPE_NAME = "plan.draft.status_set"
    }
}

@Serializable
@SerialName("external.ran")
data class ExternalRunRecordedPayload(
    /** `run_script` | `open_workspace`. */
    val tool: String,
    /** Allowlisted id from the Desk settings (never the command line). */
    val scriptId: String,
    /** Null when the process could not start or was killed on timeout. */
    val exitCode: Int?,
    val timedOut: Boolean,
    val durationMs: Long,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "external.ran"
    }
}
