package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 8c: maps [AskIntent]s to runtime calls. Invoked only from [VaultFlowIntentHandler]. */
class AskIntentHandler(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
) {
    fun handle(intent: AskIntent): Job? {
        val ask = runtime.uiState.value.ask
        return when (intent) {
            is AskIntent.InputChanged -> ui { it.copy(input = intent.text) }
            AskIntent.Submit -> {
                val request = ask.input.trim()
                if (request.isEmpty() || ask.running) return null
                ui { it.copy(input = "") }
                scope.launch { runtime.runAgentRequest(request) }
            }
            is AskIntent.Approve -> scope.launch { runtime.approveAction(intent.actionId) }
            is AskIntent.ApproveRun -> scope.launch { runtime.approveRun(intent.runId) }
            is AskIntent.Reject -> scope.launch { runtime.rejectAction(intent.actionId) }
            is AskIntent.StartEdit -> {
                val card = ask.approvals.firstOrNull { it.actionId == intent.actionId } ?: return null
                ui { it.copy(editingActionId = card.actionId, editDraft = card.args) }
            }
            is AskIntent.EditArg -> ui { it.copy(editDraft = it.editDraft + (intent.key to intent.value)) }
            AskIntent.SaveEdit -> {
                val id = ask.editingActionId ?: return null
                val original = ask.approvals.firstOrNull { it.actionId == id }?.args.orEmpty()
                val edits = ask.editDraft.filter { (k, v) -> original[k] != v }
                scope.launch { runtime.editAndApproveAction(id, edits) }
            }
            AskIntent.CancelEdit -> ui { it.copy(editingActionId = null, editDraft = emptyMap()) }
            is AskIntent.UndoSaga -> scope.launch { runtime.undoSaga(intent.sagaId) }
            is AskIntent.ToggleRun -> ui { it.copy(expandedRunId = if (it.expandedRunId == intent.runId) null else intent.runId) }
            AskIntent.BrainStart -> scope.launch { runtime.brainStart() }
            AskIntent.BrainStop -> scope.launch { runtime.brainStop() }
            AskIntent.BrainRefresh -> scope.launch { runtime.brainRefresh() }
            AskIntent.DismissMessage -> ui { it.copy(message = null) }
        }
    }

    private fun ui(transform: (AskUiState) -> AskUiState): Job? {
        runtime.updateUi { it.copy(ask = transform(it.ask)) }
        return null
    }
}
