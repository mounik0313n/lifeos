package com.vaultflow.shared.store

import com.vaultflow.shared.events.Event
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FieldUpdatePayload
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.GoalDeletedPayload
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.GoalUpdatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.HabitDeletedPayload
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.HabitUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ProjectDeletedPayload
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.ProjectUpdatedPayload
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Pure projections for the Slice 5a read models (`goals`, `projects`, `habits`, `habit_checkins`,
 * `plan_block_progress`). Same rules as [PlanProjector]:
 * - per-field last-writer-wins by event HLC (`field_hlc`), so any replay order converges;
 * - deletes are tombstones; an undo-generated create only clears the tombstone;
 * - `created_at` = min event wallMs seen (commutative); never `now()`.
 */
internal class GoalsProjector(private val q: GoalsQueries) {

    fun apply(event: Event) {
        val id = event.entityId.value
        val isUndo = event.undoOf != null
        when (val p = event.payload) {
            is GoalCreatedPayload -> applyGoal(id, event.hlc, event.caps, if (isUndo) undelete() else goalFields(p.snapshot))
            is GoalDeletedPayload -> applyGoal(id, event.hlc, event.caps, tombstone())
            is GoalUpdatedPayload -> applyGoal(id, event.hlc, event.caps, p.changes)
            is ProjectCreatedPayload -> applyProject(id, event.hlc, event.caps, if (isUndo) undelete() else projectFields(p.snapshot))
            is ProjectDeletedPayload -> applyProject(id, event.hlc, event.caps, tombstone())
            is ProjectUpdatedPayload -> applyProject(id, event.hlc, event.caps, p.changes)
            is HabitCreatedPayload -> applyHabit(id, event.hlc, event.caps, if (isUndo) undelete() else habitFields(p.snapshot))
            is HabitDeletedPayload -> applyHabit(id, event.hlc, event.caps, tombstone())
            is HabitUpdatedPayload -> applyHabit(id, event.hlc, event.caps, p.changes)
            is HabitCheckinSetPayload -> applyHabitCheckin(id, event.hlc, p)
            is PlanBlockProgressPayload -> applyProgress(id, event.hlc, p.changes)
            else -> error("GoalsProjector cannot project ${p.typeName}")
        }
    }

    fun clear() {
        q.deleteAllGoals()
        q.deleteAllProjects()
        q.deleteAllHabits()
        q.deleteAllHabitCheckins()
        q.deleteAllBlockProgress()
    }

    /** Current read-model value of [field] for the undo conflict check (`current == event.after`). */
    fun currentFieldValue(payload: FieldUpdatePayload, entityId: String, field: String): JsonElement? = when (payload) {
        is GoalUpdatedPayload -> q.selectGoalById(entityId).executeAsOneOrNull()?.let { r ->
            when (field) {
                "title" -> JsonPrimitive(r.title)
                "area" -> JsonPrimitive(r.area)
                "metric" -> JsonPrimitive(r.metric)
                "target" -> JsonPrimitive(r.target)
                "period" -> JsonPrimitive(r.period)
                "status" -> JsonPrimitive(r.status)
                else -> null
            }
        }
        is ProjectUpdatedPayload -> q.selectProjectById(entityId).executeAsOneOrNull()?.let { r ->
            when (field) {
                "title" -> JsonPrimitive(r.title)
                "goalId" -> r.goal_id?.let(::JsonPrimitive)
                "area" -> JsonPrimitive(r.area)
                "status" -> JsonPrimitive(r.status)
                "deadline" -> r.deadline?.let(::JsonPrimitive)
                else -> null
            }
        }
        is HabitUpdatedPayload -> q.selectHabitById(entityId).executeAsOneOrNull()?.let { r ->
            when (field) {
                "title" -> JsonPrimitive(r.title)
                "schedule" -> JsonPrimitive(r.schedule)
                "target" -> JsonPrimitive(r.target)
                "durationMin" -> JsonPrimitive(r.duration_min)
                "status" -> JsonPrimitive(r.status)
                else -> null
            }
        }
        is PlanBlockProgressPayload -> {
            val r = q.selectBlockProgress(entityId).executeAsOneOrNull()
            when (field) {
                "status" -> JsonPrimitive(r?.status ?: STATUS_PLANNED)
                "startedAt" -> r?.started_at?.let(::JsonPrimitive)
                "finishedAt" -> r?.finished_at?.let(::JsonPrimitive)
                "skips" -> JsonPrimitive(r?.skips ?: 0L)
                else -> null
            }
        }
        else -> null
    }

    /** Current `done` value for a habit check-in row (undo conflict check). */
    fun currentHabitCheckin(entityId: String): Boolean =
        q.selectHabitCheckinById(entityId).executeAsOneOrNull()?.done == 1L

    private fun applyGoal(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val r = q.selectGoalById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var title = r?.title ?: ""
        var area = r?.area ?: ""
        var metric = r?.metric ?: ""
        var target = r?.target ?: ""
        var period = r?.period ?: ""
        var status = r?.status ?: STATUS_ACTIVE_DEFAULT
        var deleted = r?.deleted ?: 0L
        forEachWinning(changes, fh, hlc) { field, v ->
            when (field) {
                "title" -> title = v.str()
                "area" -> area = v.str()
                "metric" -> metric = v.str()
                "target" -> target = v.str()
                "period" -> period = v.str()
                "status" -> status = v.str().ifEmpty { STATUS_ACTIVE_DEFAULT }
                "deleted" -> deleted = v.flag()
                else -> return@forEachWinning false
            }
            true
        }
        q.upsertGoal(
            id = id, area = area, title = title, metric = metric, target = target, period = period, status = status,
            created_at = createdAt(r?.created_at, hlc), caps = mergeCaps(r?.caps, caps), field_hlc = encodeFieldHlc(fh), deleted = deleted,
        )
    }

    private fun applyProject(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val r = q.selectProjectById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var title = r?.title ?: ""
        var goalId = r?.goal_id
        var area = r?.area ?: ""
        var status = r?.status ?: STATUS_ACTIVE_DEFAULT
        var deadline = r?.deadline
        var deleted = r?.deleted ?: 0L
        forEachWinning(changes, fh, hlc) { field, v ->
            when (field) {
                "title" -> title = v.str()
                "goalId" -> goalId = v.strOrNull()
                "area" -> area = v.str()
                "status" -> status = v.str().ifEmpty { STATUS_ACTIVE_DEFAULT }
                "deadline" -> deadline = v.long()
                "deleted" -> deleted = v.flag()
                else -> return@forEachWinning false
            }
            true
        }
        q.upsertProject(
            id = id, goal_id = goalId, area = area, title = title, status = status, deadline = deadline,
            created_at = createdAt(r?.created_at, hlc), caps = mergeCaps(r?.caps, caps), field_hlc = encodeFieldHlc(fh), deleted = deleted,
        )
    }

    private fun applyHabit(id: String, hlc: Hlc, caps: List<CapSource>, changes: Map<String, FieldChange>) {
        val r = q.selectHabitById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var title = r?.title ?: ""
        var schedule = r?.schedule ?: "daily"
        var target = r?.target ?: ""
        var durationMin = r?.duration_min ?: DEFAULT_HABIT_MIN
        var status = r?.status ?: STATUS_ACTIVE_DEFAULT
        var deleted = r?.deleted ?: 0L
        forEachWinning(changes, fh, hlc) { field, v ->
            when (field) {
                "title" -> title = v.str()
                "schedule" -> schedule = v.str().ifEmpty { "daily" }
                "target" -> target = v.str()
                "durationMin" -> durationMin = v.long() ?: DEFAULT_HABIT_MIN
                "status" -> status = v.str().ifEmpty { STATUS_ACTIVE_DEFAULT }
                "deleted" -> deleted = v.flag()
                else -> return@forEachWinning false
            }
            true
        }
        q.upsertHabit(
            id = id, title = title, schedule = schedule, target = target, duration_min = durationMin, status = status,
            created_at = createdAt(r?.created_at, hlc), caps = mergeCaps(r?.caps, caps), field_hlc = encodeFieldHlc(fh), deleted = deleted,
        )
    }

    private fun applyHabitCheckin(id: String, hlc: Hlc, p: HabitCheckinSetPayload) {
        val r = q.selectHabitCheckinById(id).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var done = r?.done ?: 0L
        forEachWinning(mapOf("done" to FieldChange(null, JsonPrimitive(p.after))), fh, hlc) { _, v ->
            done = v.flag()
            true
        }
        // habit_id and day are part of the deterministic id, identical in every event for this row.
        q.upsertHabitCheckin(id = id, habit_id = p.habitId, day = p.day, done = done, field_hlc = encodeFieldHlc(fh))
    }

    private fun applyProgress(blockId: String, hlc: Hlc, changes: Map<String, FieldChange>) {
        val r = q.selectBlockProgress(blockId).executeAsOneOrNull()
        val fh = r?.let { decodeFieldHlc(it.field_hlc).toMutableMap() } ?: mutableMapOf()
        var status = r?.status ?: STATUS_PLANNED
        var startedAt = r?.started_at
        var finishedAt = r?.finished_at
        var skips = r?.skips ?: 0L
        forEachWinning(changes, fh, hlc) { field, v ->
            when (field) {
                "status" -> status = v.str().ifEmpty { STATUS_PLANNED }
                "startedAt" -> startedAt = v.long()
                "finishedAt" -> finishedAt = v.long()
                "skips" -> skips = v.long() ?: 0L
                else -> return@forEachWinning false
            }
            true
        }
        q.upsertBlockProgress(
            block_id = blockId, status = status, started_at = startedAt, finished_at = finishedAt, skips = skips,
            field_hlc = encodeFieldHlc(fh),
        )
    }

    /** Applies each change whose HLC beats the field's last writer; [apply] returns false for unknown fields. */
    private inline fun forEachWinning(
        changes: Map<String, FieldChange>,
        fieldHlc: MutableMap<String, String>,
        hlc: Hlc,
        apply: (field: String, value: JsonElement?) -> Boolean,
    ) {
        val hlcText = hlc.toFixedWidth()
        for ((field, change) in changes) {
            val prev = fieldHlc[field]
            if ((prev == null || hlcText > prev) && apply(field, change.after)) {
                fieldHlc[field] = hlcText
            }
        }
    }

    private fun goalFields(s: GoalSnapshot) = mapOf(
        "title" to set(JsonPrimitive(s.title)),
        "area" to set(JsonPrimitive(s.area)),
        "metric" to set(JsonPrimitive(s.metric)),
        "target" to set(JsonPrimitive(s.target)),
        "period" to set(JsonPrimitive(s.period)),
        "status" to set(JsonPrimitive(s.status)),
        "deleted" to set(JsonPrimitive(0L)),
    )

    private fun projectFields(s: ProjectSnapshot) = mapOf(
        "title" to set(JsonPrimitive(s.title)),
        "goalId" to set(s.goalId?.let(::JsonPrimitive)),
        "area" to set(JsonPrimitive(s.area)),
        "status" to set(JsonPrimitive(s.status)),
        "deadline" to set(s.deadline?.let(::JsonPrimitive)),
        "deleted" to set(JsonPrimitive(0L)),
    )

    private fun habitFields(s: HabitSnapshot) = mapOf(
        "title" to set(JsonPrimitive(s.title)),
        "schedule" to set(JsonPrimitive(s.schedule)),
        "target" to set(JsonPrimitive(s.target)),
        "durationMin" to set(JsonPrimitive(s.durationMin)),
        "status" to set(JsonPrimitive(s.status)),
        "deleted" to set(JsonPrimitive(0L)),
    )

    private fun undelete() = mapOf("deleted" to set(JsonPrimitive(0L)))
    private fun tombstone() = mapOf("deleted" to set(JsonPrimitive(1L)))
    private fun set(value: JsonElement?) = FieldChange(before = null, after = value)

    private fun createdAt(existing: Long?, hlc: Hlc): Long =
        if (existing == null || existing == 0L) hlc.wallMs else minOf(existing, hlc.wallMs)

    private fun mergeCaps(existing: String?, caps: List<CapSource>): String =
        EventCodec.encodeCaps(CapSource.merge(EventCodec.decodeCaps(existing), caps))

    private fun encodeFieldHlc(map: Map<String, String>): String =
        EventCodec.json.encodeToString(map.entries.sortedBy { it.key }.associate { it.key to it.value })

    private fun decodeFieldHlc(raw: String): Map<String, String> =
        if (raw.isBlank()) emptyMap() else EventCodec.json.decodeFromString(raw)

    private fun JsonElement?.strOrNull(): String? =
        if (this == null || this is JsonNull) null else (this as JsonPrimitive).content

    private fun JsonElement?.str(): String = strOrNull() ?: ""

    private fun JsonElement?.long(): Long? {
        if (this == null || this is JsonNull) return null
        val p = this as JsonPrimitive
        return p.longOrNull ?: p.content.toLongOrNull()
    }

    private fun JsonElement?.flag(): Long {
        if (this == null || this is JsonNull) return 0L
        val p = this as JsonPrimitive
        p.booleanOrNull?.let { return if (it) 1L else 0L }
        return if ((p.longOrNull ?: 0L) != 0L) 1L else 0L
    }

    companion object {
        const val STATUS_PLANNED = "planned"
        const val STATUS_STARTED = "started"
        const val STATUS_DONE = "done"
        const val STATUS_SKIPPED = "skipped"
        private const val STATUS_ACTIVE_DEFAULT = "active"
        private const val DEFAULT_HABIT_MIN = 15L
    }
}
