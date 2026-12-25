package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 9b part of [VaultFlowIntentHandler]: every [NightIntent] → one runtime call. */
internal fun handleNightIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: NightIntent): Job? = when (intent) {
    is NightIntent.Goodnight -> scope.launch { runtime.goodnight(force = intent.force) }
    NightIntent.BackupNow -> scope.launch { runtime.runBackupNow() }
    is NightIntent.RunRestoreDrill -> scope.launch { runtime.runRestoreDrill(intent.backupId) }
    NightIntent.RevealRecoveryKey -> scope.launch { runtime.revealRecoveryKey(true) }
    NightIntent.HideRecoveryKey -> scope.launch { runtime.revealRecoveryKey(false) }
    is NightIntent.SetFactArchived -> scope.launch { runtime.setFactArchived(intent.factId, intent.archived) }
    is NightIntent.SetEpisodeArchived -> scope.launch { runtime.setEpisodeArchived(intent.episodeId, intent.archived) }
    is NightIntent.Undo -> scope.launch { runtime.undoNight(intent.prompt) }
    NightIntent.DismissMorningPack -> scope.launch { runtime.dismissMorningPack() }
    NightIntent.DismissMessage -> {
        runtime.updateUi { it.copy(night = it.night.copy(message = null)) }
        null
    }
}
