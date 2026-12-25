package com.vaultflow.shared.ui

import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.number

enum class VaultFlowTab {
    NOW,
    INBOX,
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
)

data class VaultFlowUiState(
    val appLabel: String = "CORE",
    val selectedTab: VaultFlowTab = VaultFlowTab.NOW,
    val dbReady: Boolean = false,
    val dbError: String? = null,
    val captureInput: String = "",
    val focusCaptureNonce: Int = 0,
    val nowItems: List<ItemUiModel> = emptyList(),
    val inboxItems: List<ItemUiModel> = emptyList(),
    val cards: List<CardUiModel> = emptyList(),
    val warnings: List<WarningUiModel> = emptyList(),
    val undoPrompt: UndoPrompt? = null,
)

sealed interface VaultFlowIntent {
    data class SelectTab(val tab: VaultFlowTab) : VaultFlowIntent
    data class CaptureInputChanged(val text: String) : VaultFlowIntent
    data class SubmitCapture(val source: String = "app", val submitStartNs: Long? = null) : VaultFlowIntent
    data class UndoLast(val prompt: UndoPrompt) : VaultFlowIntent
    data object DismissUndo : VaultFlowIntent
    data class DismissCard(val cardId: String) : VaultFlowIntent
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

    fun isSameLocalDay(aMs: Long, bMs: Long): Boolean {
        val a = IstTime.toLocalDateTime(aMs).date
        val b = IstTime.toLocalDateTime(bMs).date
        return a == b
    }
}
