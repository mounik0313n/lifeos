package com.vaultflow.shared.ui

import com.vaultflow.shared.brain.install.PhoneModelText
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.brain.llm.ServerStatus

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
    /** The owner's own words for this run (device-local `local_agent_requests`, USER only); null = not an Ask typed here. */
    val question: String? = null,
    /** The run's display-only companion reply (plan `reply`), if any. */
    val reply: String? = null,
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
    /** The owner's request as typed (shown as the "You" bubble above the reply). */
    val question: String? = null,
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
    /** Audit #6: approval cards with a decision in flight (action ids, `run:<runId>`): their buttons are disabled. */
    val deciding: Set<String> = emptySet(),
    /** Ask relay (proposed): newest-first asks answered by the laptop over sync (phone: sent; Desk: from the phone). */
    val relay: List<AskRelayUi> = emptyList(),
)

/** One relayed ask (`ask_requests` row). [reply] is display-only text from the laptop's run. */
data class AskRelayUi(
    val askId: String,
    val text: String,
    val at: Long,
    /** pending | answered | expired | refused */
    val status: String,
    val reply: String? = null,
    val outcome: String? = null,
    val answeredAt: Long? = null,
    val fromThisDevice: Boolean = true,
    /** The laptop run that answered it (so the thread never shows that run twice). */
    val runId: String? = null,
) {
    /** The companion line under the ask (status-true, never invented). */
    val answerText: String get() = when (status) {
        "pending" -> if (fromThisDevice) SENT_TO_LAPTOP else FROM_PHONE_PENDING
        "expired" -> EXPIRED
        "refused" -> REFUSED
        else -> reply?.takeIf { it.isNotBlank() } ?: if (outcome == "queued") QUEUED else DONE
    }

    companion object {
        const val SENT_TO_LAPTOP = "Sent to your laptop\u2026 (answers when synced)"
        const val FROM_PHONE_PENDING = "From your phone: waiting for the local model."
        const val EXPIRED = "Your laptop didn't answer within 48 h, so this ask expired. Nothing was changed."
        const val REFUSED = "This ask could not be verified as yours, so it was not run."
        const val QUEUED = "Your laptop queued changes for your approval (see Inbox)."
        const val DONE = "Done on your laptop."
    }
}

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
    /** Assistant card "Restart": stop, then start again. */
    data object BrainRestart : AskIntent
    data object DismissMessage : AskIntent
}

object AskMessages {
    const val MODEL_NOT_RUNNING = "The assistant is off. Start it from the Assistant card and try again."
    const val MODEL_MISSING = "The assistant's file is missing on this laptop. Open Details on the Assistant card to see where it goes, then press Restart."
    const val MODEL_MISMATCH = "The assistant's file didn't pass its safety check, so it wasn't used. Replace it, then press Restart."
    const val MODEL_STARTING = "The assistant is still starting. Try again in a few seconds."
    const val NOTHING_CHANGED = "That didn't work, so nothing was changed. Try again."

    /** One-line status for an unavailable assistant, specific to what the Assistant card knows. */
    fun unavailable(status: BrainStatus?): String = PhoneModelText.askMessage(status?.detail) ?: when { // phone §3.1 state first
        status == null -> MODEL_NOT_RUNNING
        status.model == ModelStatus.MISSING -> MODEL_MISSING
        status.model == ModelStatus.MISMATCH || status.model == ModelStatus.UNPINNED -> MODEL_MISMATCH
        status.server == ServerStatus.STARTING -> MODEL_STARTING
        else -> MODEL_NOT_RUNNING
    }

    fun forFailure(code: String?): String? = when {
        code == null -> null
        code.startsWith("unavailable") -> MODEL_NOT_RUNNING
        code == "timeout" -> "That took too long, so nothing was changed. Try again."
        code.startsWith("invalid_plan") -> "Saathi couldn't work that out, so nothing was changed. Try saying it another way."
        else -> "Something went wrong, so nothing was changed. (Details: $code)"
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
