package com.vaultflow.shared.capture

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore

data class CaptureResult(
    val captureId: Id,
    val itemId: Id,
    val createdEventId: Id,
    val title: String,
    val kind: String,
    val dueAt: Long?,
    val hasExplicitTime: Boolean,
)

/**
 * Deterministic rule-based capture handler (never waits on any AI).
 * Emits `RecordCapture` (irreversible) + `CreateItem` (undoable) in one atomic transaction.
 */
class CaptureHandler(
    private val eventStore: EventStore,
    private val dateParser: DateParser = DateParser(),
    private val clockNowMs: () -> Long,
) {
    suspend fun capture(
        raw: String,
        source: String,
        captureId: Id = Id.uuidv7(clockNowMs()),
        itemId: Id = Id.uuidv7(clockNowMs()),
        caps: List<CapSource> = listOf(CapSource.USER),
        actor: Actor = Actor.USER,
    ): CaptureResult {
        val nowMs = clockNowMs()
        val (cleanTitle, parsed) = dateParser.parseAndStrip(raw, nowMs)
        val kind = classifyKind(raw, parsed != null)
        val snapshot = ItemSnapshot(
            kind = kind,
            title = cleanTitle,
            body = if (cleanTitle != raw.trim()) raw.trim() else "",
            dueAt = parsed?.epochMs,
        )

        val outcomes = eventStore.append(
            commands = listOf(
                Command.RecordCapture(
                    captureId = captureId,
                    raw = raw,
                    source = source,
                    caps = caps,
                ),
                Command.CreateItem(
                    itemId = itemId,
                    snapshot = snapshot,
                    caps = caps,
                ),
            ),
            actor = actor,
        )

        val created = outcomes.last() as AppendOutcome.Applied
        return CaptureResult(
            captureId = captureId,
            itemId = itemId,
            createdEventId = created.event.id,
            title = cleanTitle,
            kind = kind,
            dueAt = parsed?.epochMs,
            hasExplicitTime = parsed?.hasExplicitTime ?: false,
        )
    }

    private fun classifyKind(raw: String, hasDate: Boolean): String {
        val lower = raw.trim().lowercase()
        return when {
            lower.startsWith("note:") || lower.startsWith("idea:") -> "note"
            lower.startsWith("remind ") || lower.startsWith("reminder:") -> "reminder"
            hasDate -> "task"
            else -> "task"
        }
    }
}

/**
 * Security gate for launch intents (widget, QS tile, launcher).
 * Only the explicit boolean flag `EXTRA_OPEN_CAPTURE` opens the capture input;
 * incoming text extras (`EXTRA_TEXT`, `ACTION_SEND`, etc.) are always ignored.
 */
object LaunchIntentSanitizer {
    const val EXTRA_OPEN_CAPTURE = "com.vaultflow.core.EXTRA_OPEN_CAPTURE"
    const val EXTRA_TAP_START_NS = "com.vaultflow.core.EXTRA_TAP_START_NS"
    const val EXTRA_SOURCE = "com.vaultflow.core.EXTRA_SOURCE"

    fun shouldOpenCapture(
        action: String?,
        openCaptureFlag: Boolean,
        @Suppress("UNUSED_PARAMETER") hasTextExtra: Boolean,
    ): Boolean {
        if (action == "android.intent.action.SEND" || action == "android.intent.action.SENDTO") {
            return false
        }
        return openCaptureFlag
    }
}
