package com.vaultflow.shared.ui

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.number

enum class VaultFlowTab {
    NOW,
    PLAN,
    INBOX,
    ASK,
    GOALS, // Slice 5a
    VAULT, // Slice 9a
    NIGHT, // Slice 9b
    HEALTH, // H2 Guardian / Repair (shown only where Guardian runs)
    TODAY, // Calm Now (2026-12-26): "More for today" (everything that left Now)
}

data class ItemUiModel(
    val id: String,
    val kind: String,
    val title: String,
    val body: String,
    val dueAt: Long?,
    val updatedAt: Long,
    val caps: List<CapSource>,
    val isPending: Boolean = false,
    val hasReminder: Boolean = false,
    // Slice 5a task essentials.
    val status: String = "open",
    val priority: Int = 0,
    val energy: Int? = null,
    val estimateMin: Int? = null,
    val projectId: String? = null,
    val area: String? = null, // Slice 9a
    val sensitivity: String = "normal", // H1: health / money need a fresh credential to open the editor
)

data class CardUiModel(
    val id: String,
    val kind: String,
    val ref: String?,
    val severity: String,
    val createdAt: Long,
)

data class WarningUiModel(
    val id: String,
    val kind: String,
    val scope: String,
    val severity: String,
    val messageCode: String,
    val createdAt: Long,
)

data class UndoPrompt(
    val itemId: Id,
    val label: String,
    val createdEventId: Id? = null,
    val isQueued: Boolean = false,
    /** Life areas: the capture was a life log ("gym 45 min"); undo reverts these events (empty = nothing to undo, e.g. a dose). */
    val lifeLog: Boolean = false,
    val lifeEventIds: List<String> = emptyList(),
)

data class PlanBlockUiModel(
    val id: String,
    val itemId: String?,
    val title: String,
    val startAt: Long,
    val endAt: Long,
    val locked: Boolean,
    // Slice 5a: task | habit, planned | started | done | skipped, skip count, overdue task.
    val kind: String = "task",
    val status: String = "planned",
    val skips: Int = 0,
    val overdue: Boolean = false,
)

data class FixedEventUiModel(
    val id: String,
    val title: String,
    val startAt: Long,
    val endAt: Long,
)

data class NotTodayUiModel(
    val itemId: String,
    val title: String,
    val reason: String,
)

/** Undo offer for the last plan edit (lock / move / fixed event). */
data class PlanUndoPrompt(
    val eventId: Id,
    val label: String,
    /** Slice 5a: other events of the same action (e.g. block Done + task done), undone together. */
    val alsoUndo: List<Id> = emptyList(),
)

data class PlanUiState(
    val day: String = "",
    val dayStartMs: Long = 0L,
    val dayEndMs: Long = 0L,
    val blocks: List<PlanBlockUiModel> = emptyList(),
    val fixedEvents: List<FixedEventUiModel> = emptyList(),
    val notToday: List<NotTodayUiModel> = emptyList(),
    val latestEnergy: Int? = null,
    val hasPlan: Boolean = false,
    val message: String? = null,
    val undo: PlanUndoPrompt? = null,
    /** Slice 8d: open `propose_plan` drafts (today or later) awaiting Accept / Reject. */
    val drafts: List<PlanDraftUi> = emptyList(),
    /** Slice 8d: the last accepted draft, offered for undo. */
    val acceptedDraftId: String? = null,
)

data class VaultFlowUiState(
    val appLabel: String = "CORE",
    val selectedTab: VaultFlowTab = VaultFlowTab.NOW,
    val dbReady: Boolean = false,
    val dbError: String? = null,
    /** laptop-bugfixes: the vault is still opening (runtime start); the app shows "Opening your data…", never an empty vault. */
    val vaultOpening: Boolean = false,
    /** laptop-bugfixes: the vault could not be opened after the automatic re-try (exception class only) → full-screen Retry. */
    val vaultError: String? = null,
    val captureInput: String = "",
    val focusCaptureNonce: Int = 0,
    /** Ranked, capped Now list (NowRanking: overdue → due today → current/next block → high priority → recent). */
    val nowItems: List<ItemUiModel> = emptyList(),
    /** Actionable items beyond the Now cap ("+N more in Inbox"). Inbox ([inboxItems]) stays the full list. */
    val nowMoreCount: Int = 0,
    val inboxItems: List<ItemUiModel> = emptyList(),
    val cards: List<CardUiModel> = emptyList(),
    val warnings: List<WarningUiModel> = emptyList(),
    val undoPrompt: UndoPrompt? = null,
    val plan: PlanUiState = PlanUiState(),
    // Slice 8c: Ask / Agent Console + approvals.
    val ask: AskUiState = AskUiState(),
    val goals: GoalsUiState = GoalsUiState(), // Slice 5a
    val vault: VaultUiState = VaultUiState(), // Slice 9a
    val night: NightUiState = NightUiState(), // Slice 9b
    /** Slice 9b: today's Morning Pack, null when none or dismissed for the day. */
    val morningPack: MorningPackUiModel? = null,
    val brainUpdates: BrainUpdatesUiState = BrainUpdatesUiState(), // Slice 9c
    // H2: failed captures (Retry), clock-skew quarantines (Accept / Discard), Guardian / Repair screen.
    val deadLetters: List<DeadLetterUi> = emptyList(),
    val quarantine: List<QuarantineUi> = emptyList(),
    val guardian: GuardianUiState = GuardianUiState(),
    val connectors: ConnectorsUiState = ConnectorsUiState(), // Connectors (calendar, health, usage; Android)
    val guide: com.vaultflow.shared.guide.GuideUiState = com.vaultflow.shared.guide.GuideUiState(), // GUIDE (docs/plans/guide-agentic.md)
    /** UI language code (`en` / `te` / `hi`) from the owner's profile (docs/plans/ui-language.md). */
    val language: String = "en",
    val dataTools: DataToolsUiState = DataToolsUiState(), // Settings → Data (2026-12-26)
    /** Optional first name from the onboarding profile (Now greeting); empty = no name. */
    val displayName: String = "",
    /** Task to open in the editor (reminder tap, `OpenTask`); [openTaskNonce] bumps so the same id can reopen. */
    val openTaskId: String? = null,
    val openTaskNonce: Long = 0,
)

sealed interface VaultFlowIntent {
    data class SelectTab(val tab: VaultFlowTab) : VaultFlowIntent
    data class CaptureInputChanged(val text: String) : VaultFlowIntent
    /**
     * Flow A capture of the capture bar's text; [text] != null captures that text instead (home Quick note card) and
     * leaves the capture bar untouched.
     */
    data class SubmitCapture(val source: String = "app", val submitStartNs: Long? = null, val text: String? = null) : VaultFlowIntent
    /** Focus the capture bar (home "No open tasks · Add one"); UI-only, no event. */
    data object FocusCapture : VaultFlowIntent
    data class UndoLast(val prompt: UndoPrompt) : VaultFlowIntent
    data object DismissUndo : VaultFlowIntent
    data class DismissCard(val cardId: String) : VaultFlowIntent
    /** P0-2: open a task's editor (from a reminder notification tap; the id only). */
    data class OpenTask(val itemId: String) : VaultFlowIntent
    /** Settings → Language: one Undoable `profile.set` of the `language` field (USER). */
    data class SetLanguage(val code: String) : VaultFlowIntent

    // Plan tab (Slice 5b)
    data object RequestReplan : VaultFlowIntent
    /** "Couldn't open your data · Retry" (laptop-bugfixes). */
    data object RetryVaultOpen : VaultFlowIntent
    data class SetBlockLocked(val blockId: String, val locked: Boolean) : VaultFlowIntent
    data class MoveBlock(val blockId: String, val newStartMs: Long) : VaultFlowIntent
    data class NudgeBlock(val blockId: String, val deltaMin: Int) : VaultFlowIntent
    data class AddFixedEvent(val title: String, val startHhMm: String, val endHhMm: String) : VaultFlowIntent
    data class DeleteFixedEvent(val fixedEventId: String) : VaultFlowIntent
    data class LogEnergy(val value: Int) : VaultFlowIntent
    data class UndoPlanChange(val prompt: PlanUndoPrompt) : VaultFlowIntent
    data object DismissPlanUndo : VaultFlowIntent
    data object DismissPlanMessage : VaultFlowIntent
}

object IstFormatter {
    fun formatShort(epochMs: Long): String {
        val dt = IstTime.toLocalDateTime(epochMs)
        val day = dt.day.toString().padStart(2, '0')
        val month = dt.month.number.toString().padStart(2, '0')
        val hour = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        return "$day/$month $hour:$min IST"
    }

    /** "HH:mm" in IST. */
    fun formatTime(epochMs: Long): String {
        val dt = IstTime.toLocalDateTime(epochMs)
        return "${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
    }

    /** Parses "H:mm" / "HH:mm" (24 h) to minute-of-day, or null if invalid. */
    fun parseHhMm(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (parts[1].length != 2 || h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    fun isSameLocalDay(aMs: Long, bMs: Long): Boolean {
        val a = IstTime.toLocalDateTime(aMs).date
        val b = IstTime.toLocalDateTime(bMs).date
        return a == b
    }
}
