package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 8d: a READ tool result shown under the Ask reply (deterministic; never sent back to the planner). */
data class AskFactUi(val tool: String, val summary: String, val lines: List<AskFactLineUi>)

/** [trusted] = from the owner's own rows; false = derived from a note / notification / OCR (shown marked). */
data class AskFactLineUi(val text: String, val trusted: Boolean)

/** Slice 8d `ask_user`: the question that ended a run. Answering starts a NEW request (USER provenance). */
data class AskQuestionUi(val runId: String, val request: String, val question: String, val options: List<String>)

/** Slice 8d `propose_plan` draft as shown in the Plan tab (Accept / Reject). */
data class PlanDraftUi(
    val id: String,
    val day: String,
    val scope: String,
    val blocks: List<PlanDraftBlockUi>,
    val supersededCount: Int,
    val notTodayCount: Int,
)

data class PlanDraftBlockUi(val title: String, val kind: String, val startAt: Long, val endAt: Long)

/** Slice 8d intents (Ask question card + Plan drafts). */
sealed interface BrainToolsIntent : VaultFlowIntent {
    data class QuestionAnswerChanged(val text: String) : BrainToolsIntent
    /** [answer] null = use the typed answer. */
    data class AnswerQuestion(val answer: String? = null) : BrainToolsIntent
    data object DismissQuestion : BrainToolsIntent
    data class AcceptDraft(val draftId: String) : BrainToolsIntent
    data class RejectDraft(val draftId: String) : BrainToolsIntent
    data class UndoAcceptDraft(val draftId: String) : BrainToolsIntent
}

internal fun handleBrainToolsIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: BrainToolsIntent): Job? =
    when (intent) {
        is BrainToolsIntent.QuestionAnswerChanged -> {
            runtime.updateUi { it.copy(ask = it.ask.copy(questionAnswer = intent.text)) }
            null
        }
        is BrainToolsIntent.AnswerQuestion -> {
            val answer = (intent.answer ?: runtime.uiState.value.ask.questionAnswer).trim()
            if (answer.isEmpty() || runtime.uiState.value.ask.question == null) null else scope.launch { runtime.answerQuestion(answer) }
        }
        BrainToolsIntent.DismissQuestion -> {
            runtime.updateUi { it.copy(ask = it.ask.copy(question = null, questionAnswer = "")) }
            null
        }
        is BrainToolsIntent.AcceptDraft -> scope.launch { runtime.acceptPlanDraft(intent.draftId) }
        is BrainToolsIntent.RejectDraft -> scope.launch { runtime.rejectPlanDraft(intent.draftId) }
        is BrainToolsIntent.UndoAcceptDraft -> scope.launch { runtime.undoAcceptPlanDraft(intent.draftId) }
    }
