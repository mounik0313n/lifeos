package com.vaultflow.shared.ui

import com.vaultflow.shared.life.LifeCaptureRoute
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.CaptureHandle
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one place UI intents become runtime calls (MVI, ARCHITECTURE §18). `androidCore` and `desk`
 * forward every [VaultFlowIntent] here instead of each keeping its own copy of this `when`.
 * Platform-only concerns (latency logging) come in through [onCaptureLatency].
 */
class VaultFlowIntentHandler(
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    private val nanoTime: () -> Long,
    private val onCaptureLatency: (source: String, itemId: String, ms: Double) -> Unit = { _, _, _ -> },
    /** Connectors: permissions / OS settings / pulls are platform-only (Android hub); a no-op elsewhere. */
    private val onConnectorsIntent: (ConnectorsIntent) -> Unit = {},
    /** Life areas: unambiguous life logs from the capture box ("gym 45 min") go here first; null = Flow A only. */
    private val lifeRoute: () -> LifeCaptureRoute? = { null },
    /** Health: "bp 130/85"-style captures become a vital log (null = not a quick log, capture as usual). */
    private val healthQuickLog: (suspend (String) -> com.vaultflow.shared.health.HealthOutcome?)? = null,
) {
    private val askHandler = AskIntentHandler(runtime, scope)

    /** An unusual health reading ("bp 310/85") we refused once; submitting the same text again saves it as a task. */
    private var unusualReading: String? = null

    /** Returns the launched job (if any) so tests can await it. */
    fun handle(intent: VaultFlowIntent): Job? {
        val state = runtime.uiState.value
        return when (intent) {
            is AskIntent -> askHandler.handle(intent)
            is DataToolsIntent -> DataToolsIntents.handle(runtime, scope, intent) // Settings → Data (2026-12-26)
            is VaultFlowIntent.SelectTab -> {
                runtime.updateUi { it.copy(selectedTab = intent.tab) }
                if (intent.tab == VaultFlowTab.PLAN) scope.launch { runtime.ensureTodayPlanned() } else null
            }
            is VaultFlowIntent.CaptureInputChanged -> {
                runtime.updateUi { it.copy(captureInput = intent.text) }
                null
            }
            is VaultFlowIntent.SubmitCapture -> submitCapture(intent, intent.text ?: state.captureInput)
            VaultFlowIntent.FocusCapture -> {
                runtime.updateUi { it.copy(focusCaptureNonce = it.focusCaptureNonce + 1) }
                null
            }
            is VaultFlowIntent.OpenTask -> {
                runtime.updateUi { it.copy(selectedTab = VaultFlowTab.INBOX, openTaskId = intent.itemId, openTaskNonce = it.openTaskNonce + 1) }
                null
            }
            is VaultFlowIntent.SetLanguage -> {
                val code = com.vaultflow.shared.ui.i18n.UiLang.fromCode(intent.code).code
                runtime.updateUi { it.copy(language = code) } // instant switch; the event confirms it
                scope.launch { runtime.setLanguage(code) }
            }
            is VaultFlowIntent.UndoLast -> scope.launch {
                if (intent.prompt.lifeLog) {
                    lifeRoute()?.undo(intent.prompt.lifeEventIds)
                    runtime.updateUi { it.copy(undoPrompt = null) }
                    runtime.refreshState()
                    return@launch
                }
                runtime.undoCapture(
                    CaptureHandle(
                        captureId = intent.prompt.itemId,
                        itemId = intent.prompt.itemId,
                        createdEventId = intent.prompt.createdEventId,
                        isQueued = intent.prompt.isQueued,
                    ),
                )
                runtime.updateUi { it.copy(undoPrompt = null) }
            }
            VaultFlowIntent.DismissUndo -> {
                runtime.updateUi { it.copy(undoPrompt = null) }
                null
            }
            is VaultFlowIntent.DismissCard -> {
                runtime.dismissCard(intent.cardId)
                null
            }

            VaultFlowIntent.RequestReplan -> scope.launch { runtime.replanToday() }
            VaultFlowIntent.RetryVaultOpen -> { runtime.retryVaultOpen(); null }
            is VaultFlowIntent.SetBlockLocked -> scope.launch { runtime.setPlanBlockLocked(intent.blockId, intent.locked) }
            is VaultFlowIntent.MoveBlock -> scope.launch { runtime.movePlanBlock(intent.blockId, intent.newStartMs) }
            is VaultFlowIntent.NudgeBlock -> {
                val block = state.plan.blocks.firstOrNull { it.id == intent.blockId } ?: return null
                scope.launch { runtime.movePlanBlock(block.id, block.startAt + intent.deltaMin * 60_000L) }
            }
            is VaultFlowIntent.AddFixedEvent -> {
                val start = IstFormatter.parseHhMm(intent.startHhMm)
                val end = IstFormatter.parseHhMm(intent.endHhMm)
                if (start == null || end == null) {
                    runtime.showPlanMessage("bad_time")
                    null
                } else {
                    scope.launch { runtime.addFixedEvent(intent.title, start, end) }
                }
            }
            is VaultFlowIntent.DeleteFixedEvent -> scope.launch { runtime.deleteFixedEvent(intent.fixedEventId) }
            is VaultFlowIntent.LogEnergy -> scope.launch { runtime.logEnergy(intent.value) }
            is VaultFlowIntent.UndoPlanChange -> scope.launch { runtime.undoPlanPrompt(intent.prompt) }
            VaultFlowIntent.DismissPlanUndo -> {
                runtime.updateUi { it.copy(plan = it.plan.copy(undo = null)) }
                null
            }
            VaultFlowIntent.DismissPlanMessage -> {
                runtime.showPlanMessage(null)
                null
            }
            is GoalsIntent -> handleGoalsIntent(runtime, scope, intent) // Slice 5a
            is VaultIntent -> handleVaultIntent(runtime, scope, intent) // Slice 9a
            is NightIntent -> handleNightIntent(runtime, scope, intent) // Slice 9b
            is UpdatesIntent -> handleUpdatesIntent(runtime, scope, intent) // Slice 9c
            is BrainToolsIntent -> handleBrainToolsIntent(runtime, scope, intent) // Slice 8d
            is GuardianIntent -> handleGuardianIntent(intent) // H2
            is GuideIntent -> handleGuideIntent(runtime, scope, intent) // GUIDE
            is ConnectorsIntent -> { onConnectorsIntent(intent); null } // Connectors
        }
    }

    private fun handleGuardianIntent(intent: GuardianIntent): Job? = when (intent) {
        GuardianIntent.RunChecks -> guarded { runtime.guardianRunChecks(deep = false) }
        GuardianIntent.RunDeepChecks -> guarded { runtime.guardianRunChecks(deep = true) }
        is GuardianIntent.Repair -> guarded { runtime.guardianRepair(intent.incidentId) }
        GuardianIntent.RetryDeadLetters -> guarded { runtime.retryDeadLetters() }
        is GuardianIntent.AcceptQuarantine -> guarded { runtime.acceptQuarantine(intent.node) }
        is GuardianIntent.DiscardQuarantine -> guarded { runtime.discardQuarantine(intent.node) }
        GuardianIntent.TrustClock -> guarded { runtime.trustLocalClock() }
        GuardianIntent.LeaveSafeModeNextStart -> {
            runtime.leaveSafeModeNextStart()
            null
        }
    }

    /** H2: a failing repair action is reported on the Health screen (class name only), never thrown into the UI scope. */
    private fun guarded(block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            runtime.noteGuardian("action_failed:${t::class.simpleName}")
        }
    }

    private fun submitCapture(intent: VaultFlowIntent.SubmitCapture, currentInput: String): Job? {
        val raw = currentInput.trim()
        if (raw.isEmpty()) return null
        val startNs = intent.submitStartNs ?: nanoTime()
        val direct = intent.text != null // home Quick note: its own field; the capture bar keeps its text
        if (!direct) runtime.updateUi { it.copy(captureInput = "") }
        val confirmedTask = direct || raw == unusualReading
        if (!direct) unusualReading = null
        return scope.launch {
            val health = if (confirmedTask) null else healthQuickLog?.invoke(raw)
            if (health?.error?.startsWith(UNUSUAL_PREFIX) == true) {
                // Never stored as a vital, never silently turned into a task: the text goes back in the box with a choice.
                unusualReading = raw
                runtime.updateUi {
                    it.copy(
                        captureInput = it.captureInput.ifEmpty { raw },
                        undoPrompt = UndoPrompt(Id("unusual-reading"), unusualMessage(health.message), lifeLog = true),
                    )
                }
                return@launch
            }
            val vital = health?.takeIf { it.ok && it.eventIds.isNotEmpty() }
            if (vital != null) {
                runtime.updateUi { it.copy(plan = it.plan.copy(undo = PlanUndoPrompt(vital.eventIds.first(), vital.message ?: "Logged", vital.eventIds.drop(1)))) }
                return@launch
            }
            val logged = if (confirmedTask) null else lifeRoute()?.let { r -> runCatching { r.tryLog(raw) }.getOrNull() }
            if (logged != null) {
                runtime.updateUi { it.copy(undoPrompt = UndoPrompt(Id("life-log"), logged.message, lifeLog = true, lifeEventIds = logged.eventIds)) }
                runtime.refreshState()
                return@launch
            }
            val handle = runtime.submitCapture(raw = raw, source = intent.source, caps = listOf(CapSource.USER))
            // H2: a dead-lettered capture shows the "capture failed — Retry" banner instead of an Undo prompt.
            if (handle.deadLettered) return@launch
            onCaptureLatency(intent.source, handle.itemId.value, (nanoTime() - startNs) / 1_000_000.0)
            runtime.updateUi {
                it.copy(
                    undoPrompt = UndoPrompt(
                        itemId = handle.itemId,
                        label = raw.take(32),
                        createdEventId = handle.createdEventId,
                        isQueued = handle.isQueued,
                    ),
                )
            }
        }
    }

    private companion object {
        const val UNUSUAL_PREFIX = "implausible:"

        fun unusualMessage(healthMessage: String?): String =
            (healthMessage ?: "That reading looks unusual; nothing saved.") + " Fix the numbers, or press Add again to save it as a task."
    }
}
