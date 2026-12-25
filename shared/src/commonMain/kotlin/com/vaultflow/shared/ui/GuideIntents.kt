package com.vaultflow.shared.ui

import com.vaultflow.shared.guide.GuideAction
import com.vaultflow.shared.guide.GuideButton
import com.vaultflow.shared.guide.GuideKind
import com.vaultflow.shared.guide.GuideResult
import com.vaultflow.shared.guide.GuideRoutine
import com.vaultflow.shared.guide.GuideService
import com.vaultflow.shared.guide.GuideUiState
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * GUIDE intents (docs/plans/guide-agentic.md). Declared in `ui` because [VaultFlowIntent] is sealed to this package;
 * the logic lives in `com.vaultflow.shared.guide`. Every tap maps to an EXISTING runtime call / command.
 */
sealed interface GuideIntent : VaultFlowIntent {
    data class Act(val action: GuideAction, val button: GuideButton) : GuideIntent
    data object ToggleStuck : GuideIntent
    data class SplitTask(val itemId: String) : GuideIntent
    data object ProposeFix : GuideIntent
    data class AcceptFix(val runId: String) : GuideIntent
    data class Leftover(val itemId: String, val choice: LeftoverChoice, val day: String? = null) : GuideIntent
    data class PinTomorrow(val itemIds: List<String>) : GuideIntent
    data object OpenCloseDay : GuideIntent
    data class DismissCard(val cardId: String) : GuideIntent
    data class SetRoutine(val routine: GuideRoutine, val enabled: Boolean) : GuideIntent
    data class SetProtectEvening(val enabled: Boolean) : GuideIntent
    data object Undo : GuideIntent
    data object DismissMessage : GuideIntent
}

enum class LeftoverChoice { TOMORROW, PICK_DAY, SOMEDAY, DONE, DROP }

internal fun handleGuideIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: GuideIntent): Job? {
    fun guideUi(f: (GuideUiState) -> GuideUiState) = runtime.updateUi { it.copy(guide = f(it.guide)) }
    fun show(r: GuideResult?) = guideUi {
        when (r) {
            is GuideResult.Done -> it.copy(message = r.message, undoSagaId = r.sagaId ?: it.undoSagaId)
            is GuideResult.Queued -> it.copy(message = r.message)
            is GuideResult.Refused -> it.copy(message = GuideMessages.refused(r.reason))
            null -> it
        }
    }
    fun guideCall(block: suspend (GuideService) -> GuideResult?): Job = scope.launch {
        val r = block(runtime.guideService())
        show(r)
        runtime.refreshStateAwait()
    }
    return when (intent) {
        is GuideIntent.Act -> act(runtime, scope, intent.action, intent.button, ::guideCall)
        GuideIntent.ToggleStuck -> {
            guideUi { it.copy(stuckOpen = !it.stuckOpen) }
            scope.launch { runtime.refreshStateAwait() }
        }
        is GuideIntent.SplitTask -> guideCall { it.splitTask(intent.itemId) }
        GuideIntent.ProposeFix -> guideCall { it.proposeFix() }
        is GuideIntent.AcceptFix -> scope.launch { runtime.approveRun(intent.runId); runtime.refreshStateAwait() }
        is GuideIntent.Leftover -> when (intent.choice) {
            LeftoverChoice.TOMORROW -> guideCall { it.moveToTomorrow(intent.itemId) }
            LeftoverChoice.PICK_DAY -> guideCall { g ->
                val day = intent.day?.let { d -> runCatching { LocalDate.parse(d) }.getOrNull() } ?: return@guideCall GuideResult.Refused("bad_day")
                g.moveToDay(intent.itemId, day)
            }
            LeftoverChoice.SOMEDAY -> guideCall { it.someday(intent.itemId) }
            LeftoverChoice.DONE -> scope.launch { runtime.setTaskDone(intent.itemId, true); runtime.refreshStateAwait() }
            LeftoverChoice.DROP -> guideCall { it.drop(intent.itemId) }
        }
        is GuideIntent.PinTomorrow -> guideCall { g ->
            val day = runCatching { LocalDate.parse(runtime.uiState.value.guide.tomorrowDay) }.getOrNull() ?: return@guideCall GuideResult.Refused("bad_day")
            g.pinTop(day, intent.itemIds)
        }
        GuideIntent.OpenCloseDay -> {
            guideUi { it.copy(closeDayOpen = true) }
            scope.launch { runtime.refreshStateAwait() }
        }
        is GuideIntent.DismissCard -> guideCall { it.dismissCard(intent.cardId); null }
        is GuideIntent.SetRoutine -> guideCall { it.setRoutineEnabled(intent.routine, intent.enabled); null }
        is GuideIntent.SetProtectEvening -> guideCall { it.setProtectEvening(intent.enabled); null }
        GuideIntent.Undo -> {
            val saga = runtime.uiState.value.guide.undoSagaId ?: return null
            guideUi { it.copy(undoSagaId = null, message = null) }
            scope.launch { runtime.undoSaga(saga); runtime.refreshStateAwait() }
        }
        GuideIntent.DismissMessage -> {
            guideUi { it.copy(message = null) }
            null
        }
    }
}

private fun act(
    runtime: VaultFlowRuntime,
    scope: CoroutineScope,
    a: GuideAction,
    b: GuideButton,
    guideCall: (suspend (GuideService) -> GuideResult?) -> Job,
): Job? = when (b) {
    GuideButton.START -> a.blockId?.let { id -> scope.launch { runtime.startBlock(id); runtime.refreshStateAwait() } }
    GuideButton.DONE -> when {
        a.blockId != null -> scope.launch { runtime.doneBlock(a.blockId); runtime.refreshStateAwait() }
        a.kind == GuideKind.HABIT && a.refId != null -> scope.launch { runtime.setHabitDoneToday(a.refId, true); runtime.refreshStateAwait() }
        a.itemId != null -> scope.launch { runtime.setTaskDone(a.itemId, true); runtime.refreshStateAwait() }
        else -> null
    }
    GuideButton.SNOOZE -> guideCall { it.snooze(a.key); null }
    GuideButton.MOVE_TOMORROW -> a.itemId?.let { id -> guideCall { it.moveToTomorrow(id) } }
    GuideButton.BREAK -> guideCall { it.startBreak() }
    GuideButton.TAKEN -> a.refId?.let { id -> guideCall { g -> if (g.markMedTaken(id)) GuideResult.Done("Marked taken") else GuideResult.Refused("meds_unavailable") } }
    GuideButton.OPEN_APPROVALS -> { runtime.updateUi { it.copy(selectedTab = VaultFlowTab.ASK) }; null }
    GuideButton.OPEN_PLAN -> { runtime.updateUi { it.copy(selectedTab = VaultFlowTab.PLAN) }; scope.launch { runtime.ensureTodayPlanned() } }
    GuideButton.WORK_ANYWAY -> guideCall { it.forceEvening(); GuideResult.Done("Okay: evening protection off for tonight") }
    GuideButton.CLOSE_OUT -> {
        runtime.updateUi { it.copy(guide = it.guide.copy(closeDayOpen = true)) }
        scope.launch { runtime.guideRunRoutine(GuideRoutine.SHUTDOWN) }
    }
}

internal object GuideMessages {
    fun refused(code: String): String = when (code) {
        "not_found" -> "That task is gone."
        "in_past" -> "That day is already over."
        "no_due" -> "That task has no date already."
        "day_fits" -> "Your day fits now."
        "nothing_to_move" -> "Nothing to move."
        "meds_unavailable" -> "Medicines are not connected yet."
        "bad_day" -> "Pick a valid day."
        else -> "Couldn't do that ($code)."
    }
}
