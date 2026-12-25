package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 9a part of [VaultFlowIntentHandler]: every [VaultIntent] → one runtime call. */
internal fun handleVaultIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: VaultIntent): Job? = when (intent) {
    is VaultIntent.QueryChanged -> {
        runtime.setVaultQuery(intent.text)
        null
    }
    is VaultIntent.AnswerClarify -> scope.launch { runtime.answerClarify(intent.cardId, intent.choice) }
    is VaultIntent.DismissClarify -> scope.launch { runtime.answerClarify(intent.cardId, null) }
    is VaultIntent.CorrectLabels -> scope.launch { runtime.correctItemLabels(intent.itemId, intent.kind, intent.area) }
    VaultIntent.RetrainReflex -> scope.launch { runtime.trainReflex() }
    VaultIntent.DismissVaultMessage -> {
        runtime.showVaultMessage(null)
        null
    }
}
