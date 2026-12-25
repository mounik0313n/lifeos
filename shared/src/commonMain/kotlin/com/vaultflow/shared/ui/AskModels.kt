package com.vaultflow.shared.ui

import com.vaultflow.shared.brain.llm.BrainStatus

/** One plan step of a run as shown in the Ask console (structure only, no arg content). */
data class AskStepUi(
    val stepId: String,
    val tool: String,
    /** "auto-committed" | "queued for approval" | "denied" | "rejected by gate" | "read" | ... */
    val outcome: String,
    val risk: String,
    val sources: List<String>,
    val note: String,
    /** Arg shape, e.g. `title=text(12), item=ref(s1.id)`. */
    val argShape: String = "",
)

data class AskRunUi(
    val runId: String,
    val at: Long,
    val outcome: String,
    val model: String,
    val latencyMs: Long,
    val steps: List<AskStepUi>,
    /** True if the run auto-committed events that are not undone yet. */
    val canUndo: Boolean,
)

/** Result of the most recent request typed in the Ask box (or sent via the hotkey bar). */
data class AskResultUi(
    val runId: String,
    val outcome: String,
    val reply: String?,
    val failure: String?,
    val latencyMs: Long,
    val steps: List<AskStepUi>,
    val canUndo: Boolean,
    /** Slice 8d: deterministic READ results (list_day / get_stats), shown under the reply. */
    val facts: List<AskFactUi> = emptyList(),
    /** Slice 8d: drafts created by propose_plan (accept them in the Plan tab). */
    val draftIds: List<String> = emptyList(),
)

data class ApprovalCardUi(
    val actionId: String,
    val runId: String,
    val planStep: String,
    val tool: String,
    val risk: String,
    val sources: List<String>,
    val why: String,
    val before: List<String>,
    val after: List<String>,
    val args: Map<String, String>,
    val previewError: String?,
    val expiresAt: Long,
)

data class AskUiState(
    val input: String = "",
    val running: Boolean = false,
    val last: AskResultUi? = null,
    val approvals: List<ApprovalCardUi> = emptyList(),
    val history: List<AskRunUi> = emptyList(),
    /** Null on platforms without a local brain controller. */
    val brain: BrainStatus? = null,
    /** Short user-facing status line (e.g. "Local model not running"). */
    val message: String? = null,
    val expandedRunId: String? = null,
    val editingActionId: String? = null,
    val editDraft: Map<String, String> = emptyMap(),
    /** Saga id of the last approval, offered for undo. */
    val lastApprovalSagaId: String? = null,
    /** Slice 8d: open `ask_user` question card (answer continues the conversation as a new request). */
    val question: AskQuestionUi? = null,
    val questionAnswer: String = "",
)

/** Ask tab intents (Slice 8c). Handled by [AskIntentHandler]. */
sealed interface AskIntent : VaultFlowIntent {
    data class InputChanged(val text: String) : AskIntent
    data object Submit : AskIntent
    data class Approve(val actionId: String) : AskIntent
    data class ApproveRun(val runId: String) : AskIntent
    data class Reject(val actionId: String) : AskIntent
    data class StartEdit(val actionId: String) : AskIntent
    data class EditArg(val key: String, val value: String) : AskIntent
    data object SaveEdit : AskIntent
    data object CancelEdit : AskIntent
    data class UndoSaga(val sagaId: String) : AskIntent
    data class ToggleRun(val runId: String) : AskIntent
    data object BrainStart : AskIntent
    data object BrainStop : AskIntent
    data object BrainRefresh : AskIntent
    data object DismissMessage : AskIntent
}

object AskMessages {
    const val MODEL_NOT_RUNNING = "Local model not running. Start it in the Brain section (Desk) and try again."

    fun forFailure(code: String?): String? = when {
        code == null -> null
        code.startsWith("unavailable") -> MODEL_NOT_RUNNING
        code == "timeout" -> "The local model took too long. Nothing was changed."
        code.startsWith("invalid_plan") -> "The model returned an invalid plan twice. Nothing was changed."
        else -> "The brain failed ($code). Nothing was changed."
    }

    fun outcomeLabel(decision: String): String = when (decision) {
        "allow" -> "auto-committed"
        "ask" -> "queued for approval"
        "deny" -> "denied"
        "gate_reject" -> "rejected by gate"
        "read" -> "read"
        "planner_failed" -> "planner failed"
        "asked_user" -> "asked you"
        else -> decision
    }
}
