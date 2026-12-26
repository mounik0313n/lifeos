package com.vaultflow.shared.capture

import com.vaultflow.shared.brain.reflex.ReflexClassifier
import com.vaultflow.shared.brain.reflex.ReflexDecision
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexPrediction
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.AttributedCommand
import com.vaultflow.shared.store.ClarifyCommand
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
    /** Slice 9a: `reflex:<heads>@<ver>` when Reflex auto-filed any field, else null (rule-based). */
    val reflexActor: String? = null,
    val area: String? = null,
    val priority: Int = 0,
    /** Slice 9a: ClarifyCard asked in the same batch (τ_ask ≤ p < τ_auto). */
    val clarifyCardId: Id? = null,
    /** QA-03: the explicit time had already passed today, so the due/reminder moved to the next occurrence. */
    val dueRolledForward: Boolean = false,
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
    /** Slice 9a Reflex (Flow A step 3/5). Null = rule-based only. Hashed features: never waits on a model. */
    private val reflex: ReflexClassifier? = null,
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
        // P0-3: untrusted text (share sheet) is filed verbatim as a plain task: no Reflex, no ClarifyCard,
        // no date parsing and so no reminder (§5 policy: untrusted data may at most create a task).
        val trusted = CapSource.isTrustedOnly(caps)
        val ruleKind = if (trusted) classifyKind(raw) else "task"
        val explicitKind = hasExplicitKindPrefix(raw)

        // Slice 9a Reflex: p >= tau_auto -> auto-file (actor reflex); tau_ask <= p < tau_auto -> ONE ClarifyCard.
        val prediction: ReflexPrediction? = if (trusted) reflex?.classify(raw, source, nowMs) else null
        val auto = linkedMapOf<String, String>()
        var ask: Pair<String, List<String>>? = null
        val decisions = mutableMapOf<String, ReflexDecision>()
        if (prediction != null) {
            for ((head, h) in prediction.heads) {
                val d = if (head == ReflexHeads.KIND && explicitKind) ReflexDecision.RULE_OVERRIDE else h.decision
                decisions[head] = d
                when (d) {
                    ReflexDecision.AUTO -> auto[head] = h.label
                    ReflexDecision.ASK -> if (ask == null && head in ReflexHeads.QUESTIONS) {
                        ask = head to h.ranked.take(3).filter { it.second >= MIN_OPTION_P }.map { it.first }.let { opts ->
                            if (opts.size >= 2) opts else h.ranked.take(2).map { it.first }
                        }
                    }
                    else -> Unit
                }
            }
            reflex?.log(prediction, decisions)
        }
        val kind = auto[ReflexHeads.KIND] ?: ruleKind
        // QA-04: a note keeps its text verbatim (dates inside a note are content) and never gets a due date.
        val (cleanTitle, parsed) = when {
            !trusted -> untrustedTitle(raw) to null
            kind == KIND_NOTE -> raw.trim() to null
            else -> dateParser.parseAndStrip(raw, nowMs)
        }
        val dueAt = parsed?.epochMs
        val hasExplicitTime = parsed?.hasExplicitTime ?: false
        val shouldScheduleReminder = dueAt != null && dueAt > nowMs && (
            (hasExplicitTime && autoCreateReminderForExplicitTime) ||
                (!hasExplicitTime && autoCreateReminderForDateOnly)
            )
        val reminderId = if (shouldScheduleReminder) Id.uuidv7(nowMs) else null
        val area = auto[ReflexHeads.AREA]
        val priority = if (auto[ReflexHeads.URGENT] == "yes") URGENT_PRIORITY else 0
        // Only heads that actually changed the item name the actor (urgent=no changes nothing).
        val appliedHeads = auto.keys.filter { it != ReflexHeads.URGENT || auto[it] == "yes" }
        val reflexActor = if (appliedHeads.isNotEmpty() && prediction != null) {
            ReflexClassifier.actorFor(appliedHeads, appliedHeads.maxOf { prediction.heads.getValue(it).version })
        } else {
            null
        }

        val snapshot = ItemSnapshot(
            kind = kind,
            title = cleanTitle,
            body = if (cleanTitle != raw.trim()) raw.trim() else "",
            area = area,
            priority = priority,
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
            ).let { if (reflexActor != null) AttributedCommand(reflexActor, it) else it },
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

        val askNow = ask
        val clarifyId = askNow?.let { Id.uuidv7(nowMs) }
        if (askNow != null && clarifyId != null) {
            commands.add(
                ClarifyCommand.Request(
                    cardId = clarifyId,
                    itemId = itemId.value,
                    head = askNow.first,
                    question = ReflexHeads.QUESTIONS.getValue(askNow.first),
                    options = askNow.second,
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
            reflexActor = reflexActor?.value,
            area = area,
            priority = priority,
            clarifyCardId = clarifyId,
            dueRolledForward = parsed?.rolledForward ?: false,
        )
    }

    private fun hasExplicitKindPrefix(raw: String): Boolean {
        val lower = raw.trim().lowercase()
        return lower.startsWith("note:") || lower.startsWith("idea:") || lower.startsWith("remind ") || lower.startsWith("reminder:")
    }

    private fun classifyKind(raw: String): String {
        val lower = raw.trim().lowercase()
        return when {
            lower.startsWith("note:") || lower.startsWith("idea:") -> KIND_NOTE
            lower.startsWith("remind ") || lower.startsWith("reminder:") -> "reminder"
            else -> "task"
        }
    }

    companion object {
        const val KIND_NOTE = "note"
        const val UNTRUSTED_TITLE_MAX = 120

        /** First non-blank line, whitespace collapsed, at most [UNTRUSTED_TITLE_MAX] chars (the full text stays in the body). */
        fun untrustedTitle(raw: String): String {
            val line = raw.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                .split(' ', '\t').filter { it.isNotEmpty() }.joinToString(" ")
            return if (line.length <= UNTRUSTED_TITLE_MAX) line else ShareIntake.cap(line, UNTRUSTED_TITLE_MAX - 1) + "…"
        }
        const val URGENT_PRIORITY = 3
        const val MIN_OPTION_P = 0.05
    }
}

/**
 * Security gate for launch intents (widget, QS tile, launcher, reminder notification).
 * Only the explicit boolean flag `EXTRA_OPEN_CAPTURE` opens the capture input, and only a well-formed
 * item id in `EXTRA_OPEN_TASK_ID` opens a task; incoming text extras (`EXTRA_TEXT`, `ACTION_SEND`, etc.)
 * are always ignored here. Shared text is handled only by `ShareReceiverActivity` through [ShareIntake].
 */
object LaunchIntentSanitizer {
    const val EXTRA_OPEN_CAPTURE = "com.vaultflow.core.EXTRA_OPEN_CAPTURE"
    const val EXTRA_TAP_START_NS = "com.vaultflow.core.EXTRA_TAP_START_NS"
    const val EXTRA_SOURCE = "com.vaultflow.core.EXTRA_SOURCE"
    /** P0-2: a reminder notification tap opens this task's editor (the item id only, never content). */
    const val EXTRA_OPEN_TASK_ID = "com.vaultflow.core.EXTRA_OPEN_TASK_ID"
    private val SAFE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9:_.-]{0,79}$")

    /** The task id to open, or null: never for a share action, never for anything but a short id token. */
    fun openTaskId(action: String?, rawId: String?): String? {
        if (action == "android.intent.action.SEND" || action == "android.intent.action.SENDTO") return null
        val id = rawId?.trim() ?: return null
        return id.takeIf { SAFE_ID.matches(it) }
    }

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
