package com.vaultflow.shared.voice

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.AskMessages
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.daysUntil

/** Structured result of a voice capture, read back from the items/reminders read models. */
data class VoiceCaptureOutcome(
    val itemId: String,
    val kind: String,
    val title: String,
    val dueAt: Long?,
    val hasExplicitTime: Boolean,
    val reminderAt: Long?,
    /** The DB was not open yet: the capture is queued (it will still be stored). */
    val queued: Boolean = false,
)

/**
 * What Desk says back (TTS) and shows. Capture confirmations are built from STRUCTURED fields
 * (kind, due, reminder) plus the stored title, never by echoing the raw transcript.
 */
object VoiceReplies {
    const val MAX_REPLY_CHARS = 600
    const val MAX_TITLE_CHARS = 60

    fun captureConfirmation(o: VoiceCaptureOutcome, nowMs: Long): String {
        if (o.queued) return "Saved. It will appear in a moment."
        val title = o.title.take(MAX_TITLE_CHARS).trim()
        val sb = StringBuilder("Saved ${o.kind.ifBlank { "item" }}")
        if (title.isNotEmpty()) sb.append(": ").append(title)
        val due = o.dueAt
        if (due != null) sb.append(", due ").append(spokenWhen(due, o.hasExplicitTime, nowMs))
        if (o.reminderAt != null) sb.append(", reminder set")
        sb.append('.')
        return sb.toString()
    }

    /** The companion reply (≤ 600 chars) or a short structural summary of what the brain did. */
    fun agentReply(r: AgentRunResult): String = when {
        r.plannerUnavailable -> AskMessages.MODEL_NOT_RUNNING
        !r.reply.isNullOrBlank() -> r.reply.orEmpty().trim().take(MAX_REPLY_CHARS)
        r.failure != null -> AskMessages.forFailure(r.failure) ?: "I could not do that."
        else -> buildString {
            append("Done. ${r.committedItemIds.size} created")
            if (r.queuedActionIds.isNotEmpty()) append(", ${r.queuedActionIds.size} waiting for your approval")
            if (r.deniedCount > 0) append(", ${r.deniedCount} refused")
            append('.')
        }
    }

    /** "today 5 pm", "tomorrow 9:30 am", "Friday 6 pm", "12 Jan" (IST, display only). */
    fun spokenWhen(epochMs: Long, withTime: Boolean, nowMs: Long): String {
        val at = IstTime.toLocalDateTime(epochMs)
        val now = IstTime.toLocalDateTime(nowMs)
        val days = now.date.daysUntil(at.date)
        val day = when {
            days == 0 -> "today"
            days == 1 -> "tomorrow"
            days in 2..6 -> dayName(at.date.dayOfWeek)
            else -> "${at.date.day} ${MONTHS[at.date.month.ordinal]}"
        }
        if (!withTime) return day
        val h12 = when (val h = at.hour % 12) { 0 -> 12; else -> h }
        val ampm = if (at.hour < 12) "am" else "pm"
        val time = if (at.minute == 0) "$h12 $ampm" else "$h12:${at.minute.toString().padStart(2, '0')} $ampm"
        return "$day $time"
    }

    private fun dayName(d: DayOfWeek): String = d.name.lowercase().replaceFirstChar { it.uppercase() }

    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
}
