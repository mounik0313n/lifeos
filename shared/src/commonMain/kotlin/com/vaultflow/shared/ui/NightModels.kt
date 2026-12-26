package com.vaultflow.shared.ui

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.night.NightRunView
import com.vaultflow.shared.night.PackEntry

/** Slice 9b: Night Mind / Memory / Backup section + Morning Pack. */
data class NightUiState(
    val available: Boolean = false,
    val running: Boolean = false,
    val lastRun: NightRunView? = null,
    val backups: List<BackupUiModel> = emptyList(),
    val backupAvailable: Boolean = false,
    val recoveryRecipient: String? = null,
    val identityPath: String? = null,
    /** Only filled after an explicit "Reveal recovery key" action; cleared on Hide. */
    val revealedIdentity: String? = null,
    val episodes: List<EpisodeUiModel> = emptyList(),
    val facts: List<FactUiModel> = emptyList(),
    val message: String? = null,
    val undo: PlanUndoPrompt? = null,
    /** Day review (night-day-review): the latest reviewed day, its 7-day bars and the next-day draft. */
    val review: DayReviewUiModel? = null,
    val reviewWeek: List<ReviewDayBar> = emptyList(),
    val tomorrow: TomorrowDraftUiModel? = null,
)

/** One reviewed day as the Night screen shows it (numbers from `day_reviews`, titles joined from `items`). */
data class DayReviewUiModel(
    val day: String,
    val completionPct: Int?,
    val tasksPlanned: Int,
    val tasksDone: Int,
    val unplannedDone: Int,
    val focusMin: Int,
    val workMin: Int?,
    val habitsDue: Int,
    val habitsDone: Int,
    val sleepMin: Int?,
    val alignmentPct: Int?,
    val energyAvg10: Int?,
    val blocksSkipped: Int,
    val blocksMoved: Int,
    val carried: Int,
    val capacityNext: Int?,
    val slipped: List<SlippedUiModel>,
)

/** "What slipped": [reason] = skipped | not_started | started | overdue. */
data class SlippedUiModel(val itemId: String, val title: String, val reason: String, val caps: List<String>)

/** One bar of the 7-day completion chart ([pct] null = no plan / no review that day). */
data class ReviewDayBar(val day: String, val pct: Int?)

/** The next-day night draft. [status] = draft | accepted | rejected. */
data class TomorrowDraftUiModel(
    val draftId: String,
    val day: String,
    val status: String,
    val blocks: List<TomorrowBlockUiModel>,
    val tasks: Int,
    val carriedIn: Int,
    val leftForLater: Int,
)

data class TomorrowBlockUiModel(val title: String, val startAtMs: Long, val endAtMs: Long, val kind: String, val carried: Boolean)

data class BackupUiModel(
    val id: String,
    val file: String,
    val day: String,
    val createdAt: Long,
    val size: Long,
    val drillStatus: String?,
    val drillAt: Long?,
    val drillDetail: String?,
)

data class EpisodeUiModel(
    val id: String,
    val day: String,
    val summary: String,
    val summarizer: String,
    val importance: Double,
    val sensitivity: String,
    val caps: List<String>,
    val archived: Boolean,
    val archiveReason: String?,
)

data class FactUiModel(
    val id: String,
    val subject: String,
    val predicate: String,
    val obj: String,
    val confidence: Double,
    val status: String,
    val superseded: Boolean,
    val caps: List<String>,
    val archived: Boolean,
)

data class MorningPackUiModel(
    val day: String,
    val kind: String,
    val builtAt: Long,
    val entries: List<PackEntry>,
)

/** Provenance badge text for a caps list: "you" when entirely USER, else the untrusted sources. */
fun provenanceBadge(caps: List<String>): String {
    if (caps.isNotEmpty() && caps.all { it == "USER" }) return "you"
    val other = caps.filter { it != "USER" }.map { it.substringBefore(':') }.distinct()
    // Screens audit 2026-12-26: plain source words instead of tags ("notif", "ocr").
    if (other.size != 1) return "from outside"
    return when (other.single().uppercase()) {
        "NOTIF" -> "from a notification"
        "OCR" -> "from a photo"
        "NOTE" -> "from a note"
        "READER" -> "summarised"
        "CALLLOG" -> "from calls"
        "SYSTEM" -> "automatic"
        else -> "from outside"
    }
}

fun decodeCapsTags(raw: String?): List<String> = EventCodec.decodeCaps(raw).map { it.tag }

sealed interface NightIntent : VaultFlowIntent {
    /** Same as the `/goodnight` command. [force] = "Run again" for a day that already ran. */
    data class Goodnight(val force: Boolean = false) : NightIntent
    data object BackupNow : NightIntent
    data class RunRestoreDrill(val backupId: String?) : NightIntent
    data object RevealRecoveryKey : NightIntent
    data object HideRecoveryKey : NightIntent
    data class SetFactArchived(val factId: String, val archived: Boolean) : NightIntent
    data class SetEpisodeArchived(val episodeId: String, val archived: Boolean) : NightIntent
    data class Undo(val prompt: PlanUndoPrompt) : NightIntent
    data object DismissMorningPack : NightIntent
    data object DismissMessage : NightIntent
}

/** Command-bar / Ask text that triggers the night run (Desk hotkey bar). */
const val GOODNIGHT_COMMAND = "/goodnight"
