package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 8c: maps [AskIntent]s to runtime calls. Invoked only from [VaultFlowIntentHandler]. */
internal fun runKey(runId: String) = "run:$runId"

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
            is AskIntent.Approve -> decide(intent.actionId) { runtime.approveAction(intent.actionId) }
            is AskIntent.ApproveRun -> decide(runKey(intent.runId)) { runtime.approveRun(intent.runId) }
            is AskIntent.Reject -> decide(intent.actionId) { runtime.rejectAction(intent.actionId) }
            is AskIntent.StartEdit -> {
                val card = ask.approvals.firstOrNull { it.actionId == intent.actionId } ?: return null
                ui { it.copy(editingActionId = card.actionId, editDraft = card.args) }
            }
            is AskIntent.EditArg -> ui { it.copy(editDraft = it.editDraft + (intent.key to intent.value)) }
            AskIntent.SaveEdit -> {
                val id = ask.editingActionId ?: return null
                val original = ask.approvals.firstOrNull { it.actionId == id }?.args.orEmpty()
                val edits = ask.editDraft.filter { (k, v) -> original[k] != v }
                decide(id) { runtime.editAndApproveAction(id, edits) }
            }
            AskIntent.CancelEdit -> ui { it.copy(editingActionId = null, editDraft = emptyMap()) }
            is AskIntent.UndoSaga -> scope.launch { runtime.undoSaga(intent.sagaId) }
            is AskIntent.ToggleRun -> ui { it.copy(expandedRunId = if (it.expandedRunId == intent.runId) null else intent.runId) }
            AskIntent.BrainStart -> scope.launch { runtime.brainStart() }
            AskIntent.BrainStop -> scope.launch { runtime.brainStop() }
            AskIntent.BrainRefresh -> scope.launch { runtime.brainRefresh() }
            AskIntent.BrainRestart -> scope.launch { runtime.brainStop(); runtime.brainStart() }
            AskIntent.DismissMessage -> ui { it.copy(message = null) }
        }
    }

    /**
     * Audit #6: at most one decision in flight per card; a second click while deciding is ignored (the runtime's
     * ApprovalService is the real compare-and-set, this only keeps the buttons honest).
     */
    private fun decide(key: String, block: suspend () -> Unit): Job? {
        var claimed = false
        runtime.updateUi { s ->
            claimed = key !in s.ask.deciding
            if (claimed) s.copy(ask = s.ask.copy(deciding = s.ask.deciding + key)) else s
        }
        if (!claimed) return null
        return scope.launch {
            try {
                block()
            } finally {
                runtime.updateUi { it.copy(ask = it.ask.copy(deciding = it.ask.deciding - key)) }
            }
        }
    }

    private fun ui(transform: (AskUiState) -> AskUiState): Job? {
        runtime.updateUi { it.copy(ask = transform(it.ask)) }
        return null
    }
}
