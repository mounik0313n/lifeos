package com.vaultflow.shared.store

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.EnergyCheckin
import com.vaultflow.shared.engines.FixedEvent
import com.vaultflow.shared.engines.PlannedBlock
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive

/** Read-only view of one planned day, built from the read models. */
data class PlanView(
    val day: String,
    val dayStartMs: Long,
    val dayEndMs: Long,
    val blocks: List<PlanBlockView>,
    val fixedEvents: List<FixedEventView>,
    val notToday: List<NotTodaySnapshot>,
    val latestEnergy: Int?,
    val hasPlan: Boolean,
)

data class PlanBlockView(
    val id: String,
    val itemId: String?,
    val title: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val locked: Boolean,
)

data class FixedEventView(
    val id: String,
    val title: String,
    val startAtMs: Long,
    val endAtMs: Long,
)

data class PlanOutcome(val changed: Boolean, val eventId: Id?)

sealed interface PlanEditResult {
    data class Applied(val eventId: Id) : PlanEditResult
    data class Rejected(val reason: String) : PlanEditResult
}

/**
 * Connects the deterministic [DayPlanner] to the event store (ARCHITECTURE §8, Flow E):
 * read models → planner inputs → `DayPlanner` → `plan.proposed` / `plan.block.updated` events.
 * - Only task blocks are stored in `plan_blocks`; fixed events stay in `fixed_events`.
 * - A re-plan never supersedes a locked or already-started block.
 * - An unchanged plan appends nothing (no event-log churn on every tab open).
 * - All writes go through [EventStore.append]. Times are UTC ms; IST only for day boundaries.
 */
class DayPlanService(
    database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val profile: DayProfile = DayProfile(),
    private val planner: DayPlanner = DayPlanner(profile),
) {
    private val queries = database.vaultFlowQueries
    private val mutex = Mutex()

    fun today(nowMs: Long = clockNowMs()): LocalDate = IstTime.toLocalDateTime(nowMs).date

    /** IST wall-clock minute-of-day on [day] → UTC epoch ms. */
    fun atMinute(day: LocalDate, minuteOfDay: Int): Long =
        IstTime.toEpochMs(LocalDateTime(day, LocalTime(minuteOfDay / 60, minuteOfDay % 60)))

    suspend fun ensurePlanned(): PlanOutcome {
        val day = today()
        if (queries.selectPlanDay(day.toString()).executeAsOneOrNull() != null) {
            return PlanOutcome(changed = false, eventId = null)
        }
        return planToday(TRIGGER_DAY_OPEN)
    }

    suspend fun planToday(trigger: String): PlanOutcome = mutex.withLock {
        val nowMs = clockNowMs()
        val day = today(nowMs)
        val dayStr = day.toString()
        val dayStartMs = atMinute(day, profile.dayStartMin)
        val dayEndMs = atMinute(day, profile.dayEndMin)

        val taskRows = queries.selectPlannableTasks().executeAsList()
        val titleById = taskRows.associate { it.id to it.title }
        val tasks = taskRows.map { row ->
            CandidateTask(
                id = row.id,
                title = row.title,
                estimateMin = row.estimate_min?.toInt() ?: 0,
                priority = row.priority.toInt(),
                energyNeed = row.energy?.toInt() ?: DEFAULT_ENERGY_NEED,
                dueAtMs = row.due_at,
                createdAtMs = row.created_at,
                goalLinked = row.project_id != null,
                recentlyTouched = row.updated_at >= nowMs - DAY_MS,
            )
        }
        val fixed = fixedEventsBetween(dayStartMs, dayEndMs).map { FixedEvent(it.id, it.title, it.startAtMs, it.endAtMs) }
        val existingRows = queries.selectActivePlanBlocksForDay(dayStr).executeAsList()
        val existing = existingRows.map { r ->
            PlannedBlock(r.id, r.day, r.start_at, r.end_at, r.item_id, r.kind, locked = r.locked == 1L, reason = r.reason ?: "")
        }
        val energy = latestEnergy(day)?.let { listOf(EnergyCheckin(it.second, it.first)) }.orEmpty()

        val plan = planner.plan(day, nowMs, tasks, fixed, existing, energy)

        val immovableIds = existing.filter { it.locked || it.startAtMs <= nowMs }.map { it.id }.toSet()
        val existingById = existingRows.associateBy { it.id }
        val newBlocks = plan.blocks
            .filter { it.kind == KIND_TASK && it.id !in immovableIds }
            .map { b ->
                PlanBlockSnapshot(
                    blockId = b.id,
                    day = dayStr,
                    startAt = b.startAtMs,
                    endAt = b.endAtMs,
                    itemId = b.itemId,
                    kind = KIND_TASK,
                    title = b.itemId?.let(titleById::get) ?: "",
                    reason = b.reason,
                )
            }
        val newIds = newBlocks.map { it.blockId }.toSet()
        val superseded = existing
            .filter { it.id !in immovableIds && it.id !in newIds }
            .map { it.id }
            .sorted()
        val notToday = plan.notToday.map { NotTodaySnapshot(it.itemId, titleById[it.itemId] ?: "", it.reason) }

        val unchanged = superseded.isEmpty() &&
            newBlocks.all { nb ->
                val row = existingById[nb.blockId]
                row != null && row.start_at == nb.startAt && row.end_at == nb.endAt && row.title == nb.title
            } &&
            queries.selectPlanDay(dayStr).executeAsOneOrNull()?.not_today ==
            EventCodec.json.encodeToString<List<NotTodaySnapshot>>(notToday)
        if (unchanged) return PlanOutcome(changed = false, eventId = null)

        val out = eventStore.append(
            listOf(Command.ProposePlan(dayStr, trigger, newBlocks, superseded, notToday)),
            Actor.SYSTEM,
        ).single()
        PlanOutcome(changed = true, eventId = (out as? AppendOutcome.Applied)?.event?.id)
    }

    suspend fun setLocked(blockId: String, locked: Boolean): PlanEditResult {
        val row = queries.selectPlanBlockById(blockId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L || row.kind.isEmpty()) return PlanEditResult.Rejected("block_not_found")
        val current = row.locked == 1L
        if (current == locked) return PlanEditResult.Rejected("unchanged")
        return update(blockId, mapOf("locked" to FieldChange(JsonPrimitive(current), JsonPrimitive(locked))))
    }

    /** Moves a block (snapped to the 15-min grid) and locks it so a re-plan keeps the user's choice. */
    suspend fun moveBlock(blockId: String, requestedStartMs: Long): PlanEditResult {
        val nowMs = clockNowMs()
        val row = queries.selectPlanBlockById(blockId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L || row.kind.isEmpty()) return PlanEditResult.Rejected("block_not_found")
        val grid = profile.slotGranularityMin * 60_000L
        val newStart = (requestedStartMs + grid / 2).floorDiv(grid) * grid
        val duration = row.end_at - row.start_at
        val newEnd = newStart + duration
        val day = LocalDate.parse(row.day)
        val dayStartMs = atMinute(day, profile.dayStartMin)
        val dayEndMs = atMinute(day, profile.dayEndMin)

        if (newStart == row.start_at) return PlanEditResult.Rejected("unchanged")
        if (newStart < dayStartMs || newEnd > dayEndMs) return PlanEditResult.Rejected("outside_day")
        if (newStart < nowMs) return PlanEditResult.Rejected("in_past")
        val others = queries.selectActivePlanBlocksForDay(row.day).executeAsList().filter { it.id != blockId }
        if (others.any { it.start_at < newEnd && newStart < it.end_at }) return PlanEditResult.Rejected("overlaps_block")
        if (fixedEventsBetween(dayStartMs, dayEndMs).any { it.startAtMs < newEnd && newStart < it.endAtMs }) {
            return PlanEditResult.Rejected("overlaps_fixed_event")
        }
        val due = row.item_id?.let { queries.selectItemById(it).executeAsOneOrNull()?.due_at }
        if (due != null && due > nowMs && newEnd > due) return PlanEditResult.Rejected("misses_deadline")

        val changes = buildMap {
            put("startAt", FieldChange(JsonPrimitive(row.start_at), JsonPrimitive(newStart)))
            put("endAt", FieldChange(JsonPrimitive(row.end_at), JsonPrimitive(newEnd)))
            if (row.locked != 1L) put("locked", FieldChange(JsonPrimitive(false), JsonPrimitive(true)))
        }
        return update(blockId, changes)
    }

    suspend fun addFixedEvent(title: String, startMs: Long, endMs: Long): PlanEditResult {
        val clean = title.trim()
        if (clean.isEmpty()) return PlanEditResult.Rejected("title_required")
        if (endMs <= startMs) return PlanEditResult.Rejected("end_before_start")
        val id = Id.uuidv7(clockNowMs())
        val out = eventStore.append(
            listOf(Command.CreateFixedEvent(id, FixedEventSnapshot(clean, startMs, endMs))),
            Actor.USER,
        ).single()
        planToday(TRIGGER_FIXED_ADDED)
        return applied(out)
    }

    suspend fun deleteFixedEvent(fixedEventId: String): PlanEditResult {
        val row = queries.selectFixedEventById(fixedEventId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L) return PlanEditResult.Rejected("fixed_event_not_found")
        val out = eventStore.append(
            listOf(Command.DeleteFixedEvent(Id(row.id), FixedEventSnapshot(row.title, row.start_at, row.end_at))),
            Actor.USER,
        ).single()
        planToday(TRIGGER_FIXED_REMOVED)
        return applied(out)
    }

    /** Records energy 1..5; a low reading (≤ 2) re-plans the rest of the day. */
    suspend fun logEnergy(value: Int): PlanEditResult {
        if (value !in 1..5) return PlanEditResult.Rejected("energy_out_of_range")
        val nowMs = clockNowMs()
        val out = eventStore.append(
            listOf(Command.RecordCheckin(Id.uuidv7(nowMs), CheckinRecordedPayload.KIND_ENERGY, value, nowMs)),
            Actor.USER,
        ).single()
        if (value <= LOW_ENERGY_MAX) planToday(TRIGGER_LOW_ENERGY)
        return applied(out)
    }

    suspend fun undo(eventId: Id): PlanEditResult {
        val out = eventStore.append(listOf(Command.Undo(eventId)), Actor.USER).single()
        return when (out) {
            is AppendOutcome.Applied -> PlanEditResult.Applied(out.event.id)
            is AppendOutcome.Conflict -> PlanEditResult.Rejected("undo_conflict")
            is AppendOutcome.Refused -> PlanEditResult.Rejected("undo_refused")
        }
    }

    fun view(nowMs: Long = clockNowMs()): PlanView {
        val day = today(nowMs)
        val dayStr = day.toString()
        val dayStartMs = atMinute(day, profile.dayStartMin)
        val dayEndMs = atMinute(day, profile.dayEndMin)
        val planDay = queries.selectPlanDay(dayStr).executeAsOneOrNull()
        val notToday = planDay?.not_today?.let { EventCodec.json.decodeFromString<List<NotTodaySnapshot>>(it) }.orEmpty()
        return PlanView(
            day = dayStr,
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            blocks = queries.selectActivePlanBlocksForDay(dayStr).executeAsList().map {
                PlanBlockView(it.id, it.item_id, it.title, it.start_at, it.end_at, it.locked == 1L)
            },
            fixedEvents = fixedEventsBetween(dayStartMs, dayEndMs),
            notToday = notToday,
            latestEnergy = latestEnergy(day)?.first,
            hasPlan = planDay != null,
        )
    }

    private suspend fun update(blockId: String, changes: Map<String, FieldChange>): PlanEditResult {
        val out = eventStore.append(
            listOf(Command.UpdatePlanBlock(blockId, changes, listOf(CapSource.USER))),
            Actor.USER,
        ).single()
        return applied(out)
    }

    private fun applied(out: AppendOutcome): PlanEditResult = when (out) {
        is AppendOutcome.Applied -> PlanEditResult.Applied(out.event.id)
        is AppendOutcome.Conflict -> PlanEditResult.Rejected("conflict")
        is AppendOutcome.Refused -> PlanEditResult.Rejected(out.reason)
    }

    private fun fixedEventsBetween(fromMs: Long, toMs: Long): List<FixedEventView> =
        queries.selectActiveFixedEventsBetween(fromMs, toMs).executeAsList()
            .map { FixedEventView(it.id, it.title, it.start_at, it.end_at) }

    /** Latest energy check-in during the IST calendar day, as (value, atMs). */
    private fun latestEnergy(day: LocalDate): Pair<Int, Long>? {
        val from = atMinute(day, 0)
        val to = atMinute(day.plus(DatePeriod(days = 1)), 0)
        return queries.selectLatestCheckinBetween(CheckinRecordedPayload.KIND_ENERGY, from, to)
            .executeAsOneOrNull()
            ?.let { it.value_.toInt() to it.at }
    }

    companion object {
        const val KIND_TASK = "task"
        const val DEFAULT_ENERGY_NEED = 3
        const val LOW_ENERGY_MAX = 2
        const val DAY_MS = 86_400_000L

        const val TRIGGER_MANUAL = "manual"
        const val TRIGGER_DAY_OPEN = "day_open"
        const val TRIGGER_FIXED_ADDED = "fixed_event_added"
        const val TRIGGER_FIXED_REMOVED = "fixed_event_removed"
        const val TRIGGER_LOW_ENERGY = "low_energy"

        /** IST calendar day of [nowMs] as `YYYY-MM-DD`. */
        fun istDay(nowMs: Long): String = IstTime.toLocalDateTime(nowMs).date.toString()

        /** UTC ms of [minuteOfDay] (IST) on the IST calendar day of [nowMs]. */
        fun istMinuteOfDayMs(nowMs: Long, minuteOfDay: Int): Long =
            IstTime.toEpochMs(
                LocalDateTime(IstTime.toLocalDateTime(nowMs).date, LocalTime(minuteOfDay / 60, minuteOfDay % 60)),
            )
    }
}
