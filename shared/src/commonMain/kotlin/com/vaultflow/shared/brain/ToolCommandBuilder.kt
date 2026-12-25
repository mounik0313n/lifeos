package com.vaultflow.shared.brain

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.VaultFlowQueries
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Deterministic time-arg normalizer for Plan DSL values: epoch ms digits, `YYYY-MM-DDTHH:MM`
 * (IST), `YYYY-MM-DD` (IST 23:59, same rule as [DateParser]), or a phrase handled by [DateParser].
 */
object ArgTime {
    private val ISO_MINUTE = Regex("""^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(:\d{2})?$""")
    private val ISO_DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val EPOCH_MS = Regex("""^\d{12,14}$""")

    fun parse(value: String?, nowMs: Long, dateParser: DateParser = DateParser()): Long? {
        val v = value?.trim().orEmpty()
        if (v.isEmpty()) return null
        return runCatching {
            when {
                EPOCH_MS.matches(v) -> v.toLong()
                ISO_MINUTE.matches(v) -> {
                    val norm = v.replace(' ', 'T').let { if (it.length == 16) "$it:00" else it }
                    IstTime.toEpochMs(LocalDateTime.parse(norm))
                }
                ISO_DATE.matches(v) -> IstTime.toEpochMs(LocalDateTime(LocalDate.parse(v), LocalTime(23, 59)))
                else -> dateParser.parse(v, nowMs)?.epochMs
            }
        }.getOrNull()?.takeIf { it > 0L }
    }
}

/** Result of turning one effect tool call into Commands (no state is written here). */
sealed interface EffectBuild {
    data class Ready(
        val commands: List<Command>,
        /** Id of the created entity (item/reminder), if any — exposed as `$sN.id`. */
        val createdId: String? = null,
        /** Human-readable before/after diff lines for approval cards. */
        val before: List<String> = emptyList(),
        val after: List<String> = emptyList(),
        val scheduledReminder: Pair<String, Long>? = null,
    ) : EffectBuild

    data class Invalid(val code: String) : EffectBuild
}

/**
 * Single place that maps an effect tool + resolved args to [Command]s (ARCHITECTURE §5 tool
 * registry). Used by the Interpreter for auto-commits, by [ApprovalService] for previews and for
 * approved sagas. Reads the read model only to fill `before` values (pure undo) and to validate
 * targets; it never appends anything.
 */
class ToolCommandBuilder(
    private val queries: VaultFlowQueries,
    private val deviceAffinity: String = "phone",
    private val dateParser: DateParser = DateParser(),
) {
    fun build(
        tool: String,
        args: Map<String, String>,
        caps: List<CapSource>,
        nowMs: Long,
    ): EffectBuild = when (tool) {
        "create_item" -> createItem(args, caps, nowMs)
        "create_reminder" -> createReminder(args, caps, nowMs)
        "log_checkin" -> logCheckin(args, caps, nowMs)
        "update_item" -> updateItem(args, caps)
        "reschedule" -> reschedule(args, caps, nowMs)
        "archive_item" -> archiveItem(args, caps)
        else -> EffectBuild.Invalid("no_executor:$tool")
    }

    private fun createItem(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val title = args["title"]?.trim().orEmpty()
        if (title.isEmpty()) return EffectBuild.Invalid("missing title")
        val kind = args["kind"]?.trim()?.lowercase().orEmpty().ifEmpty { "task" }
        if (kind.length > 16 || !kind.all { it in 'a'..'z' || it == '_' }) return EffectBuild.Invalid("bad kind")
        val dueRaw = args["due"]?.trim().orEmpty()
        val dueAt = if (dueRaw.isEmpty()) null else ArgTime.parse(dueRaw, nowMs, dateParser)
        // An unresolvable due (e.g. empty Reader field) is dropped, not fatal: the item is still useful.
        val itemId = Id.uuidv7(nowMs)
        val snapshot = ItemSnapshot(
            kind = kind,
            title = title.take(MAX_TITLE),
            body = args["body"].orEmpty().take(MAX_BODY),
            dueAt = dueAt,
        )
        return EffectBuild.Ready(
            commands = listOf(Command.CreateItem(itemId, snapshot, caps)),
            createdId = itemId.value,
            before = listOf("(new $kind)"),
            after = listOfNotNull("title: ${snapshot.title}", dueAt?.let { "due: ${fmt(it)}" }),
        )
    }

    private fun createReminder(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val at = ArgTime.parse(args["at"], nowMs, dateParser) ?: return EffectBuild.Invalid("invalid reminder timestamp")
        if (at <= nowMs) return EffectBuild.Invalid("reminder in the past")
        val itemId = args["item"]?.trim()?.ifEmpty { null }
        if (itemId != null && activeItem(itemId) == null) return EffectBuild.Invalid("unknown item")
        val remId = Id.uuidv7(nowMs)
        return EffectBuild.Ready(
            commands = listOf(
                Command.ScheduleReminder(
                    reminderId = remId,
                    snapshot = ReminderSnapshot(itemId = itemId, fireAt = at, deviceAffinity = deviceAffinity),
                    caps = caps,
                ),
            ),
            createdId = remId.value,
            before = listOf("(no reminder)"),
            after = listOf("reminder at ${fmt(at)}"),
            scheduledReminder = remId.value to at,
        )
    }

    private fun logCheckin(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val kind = args["kind"]?.trim().orEmpty().ifEmpty { "energy" }
        if (kind != "energy") return EffectBuild.Invalid("unsupported checkin kind")
        val value = args["value"]?.trim()?.toIntOrNull()
        if (value == null || value !in 1..5) return EffectBuild.Invalid("energy must be 1-5")
        return EffectBuild.Ready(
            commands = listOf(Command.RecordCheckin(Id.uuidv7(nowMs), kind, value, nowMs, caps)),
            before = listOf("(no check-in)"),
            after = listOf("energy: $value"),
        )
    }

    private fun updateItem(args: Map<String, String>, caps: List<CapSource>): EffectBuild {
        val row = target(args) ?: return EffectBuild.Invalid("missing or unknown target id")
        val changes = linkedMapOf<String, FieldChange>()
        args["title"]?.trim()?.takeIf { it.isNotEmpty() && it != row.title }?.let {
            changes["title"] = FieldChange(JsonPrimitive(row.title), JsonPrimitive(it.take(MAX_TITLE)))
        }
        args["body"]?.takeIf { it != row.body }?.let {
            changes["body"] = FieldChange(JsonPrimitive(row.body), JsonPrimitive(it.take(MAX_BODY)))
        }
        args["status"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it !in ToolSignatures.ITEM_STATUSES) return EffectBuild.Invalid("bad status")
            if (it != row.status) changes["status"] = FieldChange(JsonPrimitive(row.status), JsonPrimitive(it))
        }
        args["priority"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val p = it.toLongOrNull()
            if (p == null || p !in 0L..3L) return EffectBuild.Invalid("bad priority")
            if (p != row.priority) changes["priority"] = FieldChange(JsonPrimitive(row.priority), JsonPrimitive(p))
        }
        if (changes.isEmpty()) return EffectBuild.Invalid("no changes")
        return EffectBuild.Ready(
            commands = listOf(Command.UpdateItem(Id(row.id), changes, caps)),
            before = changes.map { (k, c) -> "$k: ${show(c.before)}" },
            after = changes.map { (k, c) -> "$k: ${show(c.after)}" },
        )
    }

    private fun reschedule(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val row = target(args) ?: return EffectBuild.Invalid("missing or unknown target id")
        val due = ArgTime.parse(args["due"] ?: args["at"], nowMs, dateParser) ?: return EffectBuild.Invalid("invalid due time")
        if (due == row.due_at) return EffectBuild.Invalid("no changes")
        val before: JsonElement? = row.due_at?.let(::JsonPrimitive)
        return EffectBuild.Ready(
            commands = listOf(Command.UpdateItem(Id(row.id), mapOf("dueAt" to FieldChange(before, JsonPrimitive(due))), caps)),
            before = listOf("${row.title} due: ${row.due_at?.let(::fmt) ?: "none"}"),
            after = listOf("${row.title} due: ${fmt(due)}"),
        )
    }

    private fun archiveItem(args: Map<String, String>, caps: List<CapSource>): EffectBuild {
        val row = target(args) ?: return EffectBuild.Invalid("missing or unknown target id")
        val snapshot = ItemSnapshot(
            kind = row.kind,
            title = row.title,
            body = row.body,
            area = row.area,
            projectId = row.project_id,
            status = row.status,
            priority = row.priority.toInt(),
            energy = row.energy?.toInt(),
            estimateMin = row.estimate_min?.toInt(),
            dueAt = row.due_at,
            scheduledAt = row.scheduled_at,
            sensitivity = row.sensitivity,
        )
        return EffectBuild.Ready(
            commands = listOf(Command.DeleteItem(Id(row.id), snapshot, caps)),
            before = listOf("${row.kind}: ${row.title}"),
            after = listOf("(archived, undoable)"),
        )
    }

    private fun target(args: Map<String, String>): Items? {
        val id = (args["id"] ?: args["item"] ?: args["itemId"] ?: args["target"])?.trim().orEmpty()
        if (id.isEmpty()) return null
        return activeItem(id)
    }

    private fun activeItem(id: String): Items? =
        queries.selectItemById(id).executeAsOneOrNull()?.takeIf { it.deleted == 0L }

    private fun show(e: JsonElement?): String = (e as? JsonPrimitive)?.content ?: "none"

    private fun fmt(ms: Long): String {
        val dt = IstTime.toLocalDateTime(ms)
        return PlannerPromptBuilder.isoMinute(dt) + " IST"
    }

    companion object {
        const val MAX_TITLE = 200
        const val MAX_BODY = 2000
    }
}
