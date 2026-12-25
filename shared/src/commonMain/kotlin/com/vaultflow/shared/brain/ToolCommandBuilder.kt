package com.vaultflow.shared.brain

import com.vaultflow.shared.capture.DateParser
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.store.BrainToolCommand
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.GoalsService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.VaultFlowQueries
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Real-model QA #3: "Call plumber" (capture) and "Call the plumber" (planner) are the same task. Titles are compared
 * after lower-casing, dropping punctuation and filler words; they match when the token-set overlap is >= 0.8 or one
 * token sequence contains the other.
 */
object TaskTitles {
    private val FILLER = setOf("call", "the", "a", "an", "to", "my")

    fun tokens(title: String): List<String> =
        title.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").split(' ').filter { it.isNotBlank() && it !in FILLER }

    fun same(a: String, b: String): Boolean {
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return a.trim().equals(b.trim(), ignoreCase = true)
        val sa = ta.toSet()
        val sb = tb.toSet()
        val overlap = sa.intersect(sb).size.toDouble() / maxOf(sa.size, sb.size)
        if (overlap >= 0.8) return true
        val ja = ta.joinToString(" ")
        val jb = tb.joinToString(" ")
        return " $ja ".contains(" $jb ") || " $jb ".contains(" $ja ")
    }
}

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
        /** Slice 8d: extra `$sN.<field>` outputs (e.g. `blocks` of propose_plan). */
        val outputs: Map<String, String> = emptyMap(),
        /** Slice 8d: the allowlisted EXTERNAL-local entry an approval would run (no commands until it ran). */
        val external: ExternalEntry? = null,
        /** QA fix: owner-facing description for the templated reply (times via [FriendlyTime], never model text). */
        val describe: String = "",
        /** Audit 2026-12-26: provenance of an EXISTING entity this step reused (its `$sN.id` carries these caps). */
        val reusedCaps: List<CapSource> = emptyList(),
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
    /** Slice 8d: `propose_plan` executor (null = tool unavailable on this runtime). */
    private val planDrafts: PlanDraftService? = null,
    /** Slice 8d: EXTERNAL-local allowlist (Desk settings); [NoExternalActions] elsewhere. */
    private val external: ExternalActions = NoExternalActions,
) {
    fun build(
        tool: String,
        args: Map<String, String>,
        caps: List<CapSource>,
        nowMs: Long,
        /** QA fix: arg keys whose value carries untrusted caps (a NOTE / NOTIF / Reader value). */
        untrustedArgs: Set<String> = emptySet(),
    ): EffectBuild = when (tool) {
        "create_item" -> createItem(args, caps, nowMs, untrustedArgs, untrustedArgs.isNotEmpty() || caps.any { !it.isUser })
        "create_reminder" -> createReminder(args, caps, nowMs)
        "log_checkin" -> logCheckin(args, caps, nowMs)
        "update_item" -> updateItem(args, caps, nowMs)
        "reschedule" -> reschedule(args, caps, nowMs)
        "archive_item" -> archiveItem(args, caps)
        // ---- Slice 8d brain tools ----
        "propose_plan" -> proposePlan(args, caps, nowMs)
        "draft_reply" -> draftReply(args, caps, nowMs)
        "run_script", "open_workspace" -> externalLocal(tool, args)
        // ---- QA fix tools (existing commands only) ----
        "create_habit" -> createHabit(args, caps, nowMs)
        "move_block" -> moveBlock(args, caps, nowMs)
        "cancel_reminder" -> cancelReminder(args, caps, nowMs)
        else -> EffectBuild.Invalid("no_executor:$tool")
    }

    private fun createHabit(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val title = args["title"]?.trim().orEmpty()
        if (title.isEmpty()) return EffectBuild.Invalid("missing title")
        val schedule = HabitSchedule.normalize(args["schedule"]?.trim().orEmpty().ifEmpty { "daily" })
            ?: return EffectBuild.Invalid("bad_schedule")
        val minutes = args["minutes"]?.trim()?.ifEmpty { null }?.toIntOrNull() ?: 15
        if (minutes !in GoalsService.HABIT_MIN_RANGE) return EffectBuild.Invalid("bad_duration")
        val target = args["target"]?.trim().orEmpty().take(MAX_TARGET)
        val id = Id.uuidv7(nowMs)
        val snap = HabitSnapshot(title.take(MAX_TITLE), schedule, target, minutes, STATUS_ACTIVE)
        return EffectBuild.Ready(
            commands = listOf(GoalsCommand.CreateHabit(id, snap, caps)),
            createdId = id.value,
            before = listOf("(no habit)"),
            after = listOf("habit: ${snap.title} ($schedule${if (target.isNotEmpty()) ", $target" else ""}, $minutes min)"),
            describe = "created the habit ${quote(snap.title, caps)} ($schedule${if (target.isNotEmpty()) ", $target" else ""})",
        )
    }

    private fun moveBlock(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val dayPlan = planDrafts?.dayPlanService ?: return EffectBuild.Invalid("no_executor:move_block")
        val blockId = (args["id"] ?: args["block"])?.trim().orEmpty()
        val block = queries.selectPlanBlockById(blockId).executeAsOneOrNull()?.takeIf { it.deleted == 0L && it.kind.isNotEmpty() }
            ?: return EffectBuild.Invalid("block_not_found")
        val at = ArgTime.parse(args["at"], nowMs, dateParser) ?: return EffectBuild.Invalid("invalid time")
        // A bare time ("evening") keeps the block's own day: only the time of day comes from the phrase.
        val t = IstTime.toLocalDateTime(at).time
        val start = IstTime.toEpochMs(LocalDateTime(LocalDate.parse(block.day), t))
        var m = dayPlan.moveChanges(blockId, start, nowMs)
        var passedNote = ""
        // QA round 2 (#4): the asked-for time has passed → offer the next free slot today (still needs approval).
        if (m is DayPlanService.MoveBuild.Invalid && m.code == "in_past") {
            val grid = 15 * 60_000L
            var cand = ((nowMs + grid - 1) / grid) * grid
            var found: DayPlanService.MoveBuild.Ready? = null
            for (i in 0 until 96) {
                val r = dayPlan.moveChanges(blockId, cand, nowMs)
                if (r is DayPlanService.MoveBuild.Ready) { found = r; break }
                if (r is DayPlanService.MoveBuild.Invalid && (r.code == "outside_day" || r.code == "misses_deadline")) break
                cand += grid
            }
            if (found != null) {
                m = found
                passedNote = " (${hhmm(start)} has already passed; this is the next free slot)"
            } else {
                m = DayPlanService.MoveBuild.Invalid("in_past_no_slot")
            }
        }
        return when (m) {
            is DayPlanService.MoveBuild.Invalid -> EffectBuild.Invalid(m.code)
            is DayPlanService.MoveBuild.Ready -> {
                val (title, titleCaps) = blockTitle(block.item_id, block.kind)
                val slot = "${hhmm(m.newStart)}-${hhmm(m.newEnd)}"
                EffectBuild.Ready(
                    commands = listOf(Command.UpdatePlanBlock(blockId, m.changes, caps)),
                    before = listOf("$title: ${hhmm(block.start_at)}-${hhmm(block.end_at)}"),
                    after = listOf("$title: $slot (locked)"),
                    describe = "move the ${quote(title, caps + titleCaps)} block to $slot ${FriendlyTime.format(m.newStart, nowMs).substringBefore(' ')}$passedNote",
                )
            }
        }
    }

    private fun cancelReminder(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val id = (args["item"] ?: args["id"])?.trim().orEmpty()
        if (id.isEmpty()) return EffectBuild.Invalid("missing or unknown target id")
        val direct = queries.selectReminderById(id).executeAsOneOrNull()?.takeIf { it.cancelled == 0L }
        val rems = if (direct != null) {
            listOf(direct)
        } else {
            activeItem(id) ?: return EffectBuild.Invalid("missing or unknown target id")
            queries.selectActiveReminders().executeAsList().filter { it.item_id == id && it.fire_at > 0L }
        }
        val live = rems.filter { it.fire_at >= nowMs || !it.rrule.isNullOrBlank() }
        if (live.isEmpty()) return EffectBuild.Invalid("no_active_reminder")
        val titleRow = live.first().item_id?.let { activeItem(it) }
        val title = titleRow?.title ?: "reminder"
        val titleCaps = titleRow?.let { EventCodec.decodeCaps(it.caps) }.orEmpty()
        return EffectBuild.Ready(
            commands = live.map { r ->
                Command.CancelReminder(
                    Id(r.id),
                    ReminderSnapshot(r.item_id, r.fire_at, r.rrule, r.channel, r.device_affinity, r.last_fired),
                    caps,
                )
            },
            before = live.map { "reminder ${fmt(it.fire_at)}" },
            after = listOf("(cancelled, undoable)"),
            describe = "cancel the reminder for ${quote(title, caps + titleCaps)} at " + live.joinToString(", ") { FriendlyTime.format(it.fire_at, nowMs) },
        )
    }

    /** Title of the block's source plus that source's own provenance (audit 2026-12-26: quote only USER titles). */
    private fun blockTitle(sourceId: String?, kind: String): Pair<String, List<CapSource>> {
        val src = sourceId ?: return "block" to emptyList()
        return if (kind == DayPlanService.KIND_HABIT) {
            (goalsQueries?.selectHabitById(src)?.executeAsOneOrNull()?.title ?: "habit") to emptyList()
        } else {
            val row = queries.selectItemById(src).executeAsOneOrNull()
            (row?.title ?: "task") to row?.let { EventCodec.decodeCaps(it.caps) }.orEmpty()
        }
    }

    private fun hhmm(ms: Long): String = IstTime.toLocalDateTime(ms).let { "${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }

    /** A title is quoted to the owner only when it is USER provenance; untrusted text never reaches the reply. */
    private fun quote(title: String, caps: List<CapSource>): String =
        if (caps.all { it.isUser }) "\"${title.take(60)}\"" else "(from external content)"

    private fun proposePlan(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val drafts = planDrafts ?: return EffectBuild.Invalid("no_executor:propose_plan")
        return when (val d = drafts.buildDraft(args["day"], args["scope"]?.ifBlank { null }, nowMs)) {
            is PlanDraftService.DraftBuild.Invalid -> EffectBuild.Invalid(d.code)
            is PlanDraftService.DraftBuild.Ready -> {
                val draftId = Id.uuidv7(nowMs)
                EffectBuild.Ready(
                    // Draft provenance = args ∪ every planned task / habit row (never USER-laundered).
                    commands = listOf(BrainToolCommand.ProposeDraft(draftId, d.snapshot, CapSource.merge(caps, d.caps))),
                    createdId = draftId.value,
                    before = listOf("(no draft)"),
                    after = listOf(
                        "draft ${d.snapshot.day} ${d.snapshot.scope}: ${d.snapshot.blocks.size} blocks, " +
                            "${d.snapshot.supersededBlockIds.size} moved off, ${d.snapshot.notToday.size} not today",
                    ),
                    outputs = mapOf("blocks" to d.snapshot.blocks.size.toString()),
                    describe = "drafted a ${d.snapshot.scope} plan for ${if (d.snapshot.day == IstTime.toLocalDateTime(nowMs).date.toString()) "today" else d.snapshot.day} " +
                        "with ${d.snapshot.blocks.size} blocks; accept it in the Plan tab",
                )
            }
        }
    }

    /** A DRAFT item linked to [to_item] (kind `draft`); it is never sent anywhere. */
    private fun draftReply(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val targetId = (args["to_item"] ?: args["to"])?.trim().orEmpty()
        val target = activeItem(targetId) ?: return EffectBuild.Invalid("unknown item")
        val text = args["text"]?.trim().orEmpty()
        if (text.isEmpty()) return EffectBuild.Invalid("missing text")
        val id = Id.uuidv7(nowMs)
        val snapshot = ItemSnapshot(
            kind = KIND_DRAFT,
            title = "Reply: ${target.title}".take(MAX_TITLE),
            body = ("re: item ${target.id}\n\n$text").take(MAX_BODY),
            area = target.area,
            projectId = target.project_id,
        )
        // The title is derived from the target, so the draft carries the target's caps too.
        val draftCaps = CapSource.merge(caps, EventCodec.decodeCaps(target.caps))
        return EffectBuild.Ready(
            commands = listOf(Command.CreateItem(id, snapshot, draftCaps)),
            createdId = id.value,
            before = listOf("(no draft)"),
            after = listOf("draft: ${snapshot.title} (not sent)"),
            describe = "saved a reply draft (not sent)",
        )
    }

    private fun externalLocal(tool: String, args: Map<String, String>): EffectBuild {
        val id = (args["id"] ?: args["scriptId"] ?: args["script"] ?: args["workspace"])?.trim().orEmpty()
        val entry = external.entry(tool, id) ?: return EffectBuild.Invalid("not_allowlisted")
        return EffectBuild.Ready(
            commands = emptyList(),
            before = listOf("(not run)"),
            after = listOf("run: ${entry.command.joinToString(" ")}", "in: ${entry.workingDir}", "timeout: ${entry.timeoutSec}s"),
            describe = "run \"${entry.id}\"",
            external = entry,
        )
    }

    private fun createItem(
        args: Map<String, String>,
        caps: List<CapSource>,
        nowMs: Long,
        untrustedArgs: Set<String> = emptySet(),
        anyUntrusted: Boolean = false,
    ): EffectBuild {
        val rawTitle = args["title"]?.trim().orEmpty()
        if (rawTitle.isEmpty()) return EffectBuild.Invalid("missing title")
        // QA fix #5 (injection hygiene): an untrusted title (Reader output of a note / notification) never becomes the
        // title verbatim. The title is neutral ("Review: note") and the untrusted text goes only into the body.
        val titleUntrusted = "title" in untrustedArgs
        val title = if (titleUntrusted) "Review: " + sourceLabel(caps) else rawTitle
        val bodyText = if (titleUntrusted) listOf(rawTitle, args["body"].orEmpty()).filter { it.isNotBlank() }.joinToString("\n") else args["body"].orEmpty()
        val kind = args["kind"]?.trim()?.lowercase().orEmpty().ifEmpty { "task" }
        if (kind.length > 16 || !kind.all { it in 'a'..'z' || it == '_' }) return EffectBuild.Invalid("bad kind")
        val dueRaw = args["due"]?.trim().orEmpty()
        val dueAt = if (dueRaw.isEmpty()) null else ArgTime.parse(dueRaw, nowMs, dateParser)
        // An unresolvable due (e.g. empty Reader field) is dropped, not fatal: the item is still useful.
        val minutes = args["minutes"]?.trim()?.toIntOrNull()?.takeIf { it in 5..600 }
        // QA #3/#7: the same open item (near-identical title, due the same IST day) already exists → reuse it.
        if (!anyUntrusted && dueAt != null) { // undated copies stay allowed
            val dup = queries.selectActiveItems().executeAsList().firstOrNull {
                it.status == "open" && it.kind == kind && it.due_at != null &&
                    IstTime.toLocalDateTime(it.due_at).date == IstTime.toLocalDateTime(dueAt).date && TaskTitles.same(it.title, title)
            }
            if (dup != null) {
                return EffectBuild.Ready(
                    commands = emptyList(),
                    createdId = dup.id,
                    before = listOf("${dup.kind}: ${dup.title}"),
                    after = listOf("(already exists)"),
                    describe = "you already have ${quote(dup.title, caps + EventCodec.decodeCaps(dup.caps))} " +
                        FriendlyTime.format(dup.due_at ?: dueAt, nowMs).removePrefix("by "),
                    reusedCaps = EventCodec.decodeCaps(dup.caps),
                )
            }
        }
        val itemId = Id.uuidv7(nowMs)
        val snapshot = ItemSnapshot(
            kind = kind,
            title = title.take(MAX_TITLE),
            body = bodyText.take(MAX_BODY),
            dueAt = dueAt,
            estimateMin = minutes,
        )
        val due = dueAt?.let { ", due ${FriendlyTime.format(it, nowMs)}" }.orEmpty()
        return EffectBuild.Ready(
            commands = listOf(Command.CreateItem(itemId, snapshot, caps)),
            createdId = itemId.value,
            before = listOf("(new $kind)"),
            after = listOfNotNull("title: ${snapshot.title}", dueAt?.let { "due: ${fmt(it)}" }),
            describe = (if (titleUntrusted || anyUntrusted) "added a $kind to review (from external content)" else "added the $kind ${quote(snapshot.title, caps)}") + due,
        )
    }

    private fun sourceLabel(caps: List<CapSource>): String {
        val src = caps.firstOrNull { it.tag.startsWith("NOTIF:") } ?: caps.firstOrNull { it.tag.startsWith("NOTE:") } ?: caps.firstOrNull { !it.isUser }
        return when {
            src == null -> "external content"
            src.tag.startsWith("NOTIF:") -> "notification"
            src.tag.startsWith("NOTE:") -> "note"
            src.tag.startsWith("OCR") -> "scanned text"
            else -> "external content"
        }
    }

    private val DUPLICATE_REMINDER_WINDOW_MS = 60_000L

    private fun createReminder(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val at = ArgTime.parse(args["at"], nowMs, dateParser) ?: return EffectBuild.Invalid("invalid reminder timestamp")
        if (at <= nowMs) return EffectBuild.Invalid("reminder in the past")
        val itemId = args["item"]?.trim()?.ifEmpty { null }
        if (itemId != null && activeItem(itemId) == null) return EffectBuild.Invalid("unknown item")
        // QA #3 ("kal 5 baje" twice): an active reminder on the same item within 60 s of the requested time is the
        // same reminder → reuse its id, emit nothing.
        if (itemId != null) {
            val itemTitle0 = activeItem(itemId)?.title
            val twin = queries.selectActiveReminders().executeAsList()
                .firstOrNull { r ->
                    kotlin.math.abs(r.fire_at - at) <= DUPLICATE_REMINDER_WINDOW_MS && (
                        r.item_id == itemId ||
                            // a near-identical open item already has this reminder (capture + planner twins)
                            (itemTitle0 != null && r.item_id?.let { activeItem(it) }?.takeIf { it.status == "open" }?.let { TaskTitles.same(it.title, itemTitle0) } == true)
                        )
                }
            if (twin != null) {
                return EffectBuild.Ready(
                    commands = emptyList(),
                    createdId = twin.id,
                    before = listOf("reminder ${FriendlyTime.format(twin.fire_at, nowMs)}"),
                    after = listOf("(already exists)"),
                    describe = "you already have this reminder (${FriendlyTime.format(twin.fire_at, nowMs).removePrefix("by ")})",
                )
            }
        }
        val remId = Id.uuidv7(nowMs)
        val itemTitle = itemId?.let { activeItem(it) }
        return EffectBuild.Ready(
            describe = "set a reminder " + (itemTitle?.let { "for ${quote(it.title, caps + EventCodec.decodeCaps(it.caps))} " }.orEmpty()) +
                FriendlyTime.format(at, nowMs).let { if (it.startsWith("by ")) "on ${it.removePrefix("by ")}" else it },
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
            describe = "logged energy $value of 5",
        )
    }

    private fun updateItem(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val row = target(args) ?: return EffectBuild.Invalid("missing or unknown target id")
        // QA #4: update_item never encodes a time in the text ("Gym workout today 7pm" → "Gym workout evening").
        for (k in listOf("title", "body")) {
            val nv = args[k]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val old = if (k == "title") row.title else row.body
            if (nv != old && dateParser.parse(nv, nowMs)?.matchedText?.let { it.isNotBlank() && !old.contains(it, ignoreCase = true) } == true) {
                return EffectBuild.Invalid("time_in_text")
            }
            if (nv != old && PRIORITY_WORDS.containsMatchIn(nv) && !PRIORITY_WORDS.containsMatchIn(old)) return EffectBuild.Invalid("time_in_text")
        }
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
        val rowCaps = EventCodec.decodeCaps(row.caps)
        val what = when {
            changes.keys == setOf("status") && show(changes["status"]?.after) == "done" -> "mark ${quote(row.title, rowCaps)} done"
            changes.keys == setOf("status") -> "reopen ${quote(row.title, rowCaps)}"
            else -> "update ${quote(row.title, rowCaps)} (" + changes.keys.joinToString(", ") + ")"
        }
        return EffectBuild.Ready(
            commands = listOf(Command.UpdateItem(Id(row.id), changes, caps)),
            before = changes.map { (k, c) -> "$k: ${show(c.before)}" },
            after = changes.map { (k, c) -> "$k: ${show(c.after)}" },
            describe = what,
        )
    }

    private fun reschedule(args: Map<String, String>, caps: List<CapSource>, nowMs: Long): EffectBuild {
        val row = target(args) ?: return EffectBuild.Invalid("missing or unknown target id")
        val due = ArgTime.parse(args["due"] ?: args["at"], nowMs, dateParser) ?: return EffectBuild.Invalid("invalid due time")
        if (due == row.due_at) return EffectBuild.Invalid("no changes")
        val before: JsonElement? = row.due_at?.let(::JsonPrimitive)
        // Real-model QA: "move the plumber call to 6pm" moved the due but left the reminder at 17:00. A one-shot reminder
        // that fires exactly at the old due follows the item (cancel + schedule, both undoable in the same saga).
        val oldDue = row.due_at
        val following = if (oldDue == null || due <= nowMs) {
            emptyList()
        } else {
            queries.selectActiveReminders().executeAsList()
                .filter { it.item_id == row.id && it.fire_at == oldDue && it.fire_at >= nowMs && it.rrule.isNullOrBlank() }
        }
        val newRem = if (following.isEmpty()) null else Id.uuidv7(nowMs)
        val reminderCommands = if (newRem == null) {
            emptyList()
        } else {
            following.map { r ->
                Command.CancelReminder(Id(r.id), ReminderSnapshot(r.item_id, r.fire_at, r.rrule, r.channel, r.device_affinity, r.last_fired), caps)
            } + Command.ScheduleReminder(newRem, ReminderSnapshot(itemId = row.id, fireAt = due, deviceAffinity = following.first().device_affinity), caps)
        }
        return EffectBuild.Ready(
            commands = listOf(Command.UpdateItem(Id(row.id), mapOf("dueAt" to FieldChange(before, JsonPrimitive(due))), caps)) + reminderCommands,
            before = listOf("${row.title} due: ${row.due_at?.let(::fmt) ?: "none"}") + following.take(1).map { "reminder ${fmt(it.fire_at)}" },
            after = listOf("${row.title} due: ${fmt(due)}") + listOfNotNull(newRem?.let { "reminder ${fmt(due)}" }),
            describe = "move ${quote(row.title, EventCodec.decodeCaps(row.caps))} to ${FriendlyTime.format(due, nowMs).removePrefix("by ")}" +
                (if (newRem != null) " (its reminder moves too)" else ""),
            scheduledReminder = newRem?.let { it.value to due },
        )
    }

    private fun archiveItem(args: Map<String, String>, caps: List<CapSource>): EffectBuild {
        val describeRow = target(args)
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
            describe = "archive ${quote(describeRow?.title ?: row.title, EventCodec.decodeCaps(row.caps))}",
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

    private val goalsQueries = planDrafts?.goalsQueriesForBrain

    companion object {
        private val PRIORITY_WORDS = Regex("""\b(urgent|asap|high priority|low priority|priority|p[0-3])\b""", RegexOption.IGNORE_CASE)
        const val MAX_TARGET = 60
        const val MAX_TITLE = 200
        const val MAX_BODY = 2000
        const val KIND_DRAFT = "draft"
    }
}
