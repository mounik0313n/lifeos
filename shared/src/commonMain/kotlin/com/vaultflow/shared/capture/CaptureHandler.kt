package com.vaultflow.shared.capture

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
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
    val scheduledReminderId: Id? = null,
    val scheduledFireAt: Long? = null,
)

/**
 * Deterministic rule-based capture handler (never waits on any AI).
 * Emits `RecordCapture` (irreversible) + `CreateItem` (undoable) — and when `hasExplicitTime`
 * is true with a future `dueAt` (or date-only if configured), also `ScheduleReminder` in the
 * SAME atomic `EventStore.append()` batch (ARCHITECTURE §4 step 6). The batch's saga id is the
 * capture id, so `VaultFlowRuntime.undoCapture` also undoes the batch's reminder.
 */
class CaptureHandler(
    private val eventStore: EventStore,
    private val dateParser: DateParser = DateParser(),
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String = "phone",
    private val autoCreateReminderForExplicitTime: Boolean = true,
    private val autoCreateReminderForDateOnly: Boolean = false,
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
        val dueAt = parsed?.epochMs
        val hasExplicitTime = parsed?.hasExplicitTime ?: false
        val shouldScheduleReminder = dueAt != null && dueAt > nowMs && (
            (hasExplicitTime && autoCreateReminderForExplicitTime) ||
                (!hasExplicitTime && autoCreateReminderForDateOnly)
            )
        val reminderId = if (shouldScheduleReminder) Id.uuidv7(nowMs) else null
        val kind = classifyKind(raw, shouldScheduleReminder)

        val snapshot = ItemSnapshot(
            kind = kind,
            title = cleanTitle,
            body = if (cleanTitle != raw.trim()) raw.trim() else "",
            dueAt = dueAt,
        )

        val commands = mutableListOf<Command>(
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
        )
        if (reminderId != null && dueAt != null) {
            commands.add(
                Command.ScheduleReminder(
                    reminderId = reminderId,
                    snapshot = ReminderSnapshot(
                        itemId = itemId.value,
                        fireAt = dueAt,
                        deviceAffinity = deviceAffinity,
                    ),
                    caps = caps,
                ),
            )
        }

        // One saga per capture batch, so undoing the capture can find (and undo) its reminder.
        val outcomes = eventStore.append(commands = commands, actor = actor, sagaId = captureId)
        val created = outcomes[1] as AppendOutcome.Applied
        return CaptureResult(
            captureId = captureId,
            itemId = itemId,
            createdEventId = created.event.id,
            title = cleanTitle,
            kind = kind,
            dueAt = dueAt,
            hasExplicitTime = hasExplicitTime,
            scheduledReminderId = reminderId,
            scheduledFireAt = if (reminderId != null) dueAt else null,
        )
    }

    private fun classifyKind(raw: String, hasReminder: Boolean): String {
        val lower = raw.trim().lowercase()
        return when {
            lower.startsWith("note:") || lower.startsWith("idea:") -> "note"
            lower.startsWith("remind ") || lower.startsWith("reminder:") -> "reminder"
            hasReminder -> "task"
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
    ): Boolean {
        if (action == "android.intent.action.SEND" || action == "android.intent.action.SENDTO") {
            return false
        }
        return openCaptureFlag
    }

    /** Builds minimal launch extras for widget/tile taps — never includes capture text. */
    fun buildOpenCaptureExtras(source: String, nowNs: () -> Long): Map<String, Any> = mapOf(
        EXTRA_OPEN_CAPTURE to true,
        EXTRA_SOURCE to source,
        EXTRA_TAP_START_NS to nowNs(),
    )
}
