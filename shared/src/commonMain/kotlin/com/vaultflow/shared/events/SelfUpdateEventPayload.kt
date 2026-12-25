package com.vaultflow.shared.events

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Slice 9c (ARCHITECTURE §15) self-update events. All three are **Irreversible** decision records
 * (like `action.rejected`): a version was proposed, a stage changed, the owner approved or rejected.
 * Going back is itself a new decision (rollback = stage changes `active → rolled_back` + parent
 * `retired → active`), so history is never rewritten. Reverting a rollback means proposing the
 * version again (it then passes the gates again).
 *
 * [BrainVersionProposedPayload.artifact] is the canonical artifact JSON (see `BrainArtifacts`); for
 * Reflex heads it holds metadata + the weights' sha256 only (weights stay in device-local
 * `local_brain_blobs`). [BrainVersionProposedPayload.scope] is `*` (prompt / few-shot, shared by all
 * devices) or the proposing node id (Reflex heads, model files: device-specific).
 */
@Serializable
@SerialName("brain.version_proposed")
data class BrainVersionProposedPayload(
    val component: String,
    val key: String,
    val scope: String,
    val parent: String? = null,
    val artifactHash: String,
    val artifact: String,
    val reason: String,
    /** `pending` (prompt / few-shot need the owner) or `not_required`. */
    val approval: String,
    /** Initial stage: `candidate`, or `active` when registering the current version as a rollback baseline. */
    val stage: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "brain.version_proposed"
    }
}

@Serializable
@SerialName("brain.stage_changed")
data class BrainStageChangedPayload(
    val versionId: String,
    val from: String,
    val to: String,
    /** Short machine reason, e.g. `gates_pass`, `canary_degraded:rejection_rate`, `manual_rollback`. */
    val reason: String,
    /** Eval report JSON when this change is the result of a gate run; null otherwise. */
    val evalReport: String? = null,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "brain.stage_changed"
    }
}

@Serializable
@SerialName("brain.approval_decided")
data class BrainApprovalDecidedPayload(
    val versionId: String,
    /** `approved` | `rejected`. */
    val decision: String,
) : IrreversiblePayload {
    override val typeName: String get() = TYPE_NAME

    companion object {
        const val TYPE_NAME = "brain.approval_decided"
    }
}
