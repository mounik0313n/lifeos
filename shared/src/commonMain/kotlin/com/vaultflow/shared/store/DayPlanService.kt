package com.vaultflow.shared.store

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.SlotTemplate
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.EnergyCheckin
import com.vaultflow.shared.engines.FixedEvent
import com.vaultflow.shared.engines.PlannedBlock
import com.vaultflow.shared.engines.PlanningHabit
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.FixedEventSnapshot
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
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
    // Slice 5a: block kind (task | habit), Start/Done/Skip progress, overdue task flag.
    val kind: String = DayPlanService.KIND_TASK,
    val status: String = GoalsProjector.STATUS_PLANNED,
    val skips: Int = 0,
    val overdue: Boolean = false,
)

data class FixedEventView(
    val id: String,
    val title: String,
    val startAtMs: Long,
    val endAtMs: Long,
)

data class PlanOutcome(val changed: Boolean, val eventId: Id?)

sealed interface PlanEditResult {
    /** [alsoUndo]: other events of the same action (e.g. the reminder that followed a due change), undone together. */
    data class Applied(val eventId: Id, val alsoUndo: List<Id> = emptyList()) : PlanEditResult
    data class Rejected(val reason: String) : PlanEditResult
}

/**
 * Connects the deterministic [DayPlanner] to the event store (ARCHITECTURE §8, Flow E):
 * read models → planner inputs → `DayPlanner` → `plan.proposed` / `plan.block.updated` events.
 * - Only task blocks are stored in `plan_blocks`; fixed events stay in `fixed_events`.
 * - A re-plan never supersedes a locked or already-started block.
 * - An unchanged plan appends nothing (no event-log churn on every tab open).
 * - All writes go through [EventStore.append]. Times are UTC ms; IST only for day boundaries.
 * - Every read-check-append (re-plan, lock, move, fixed events, energy, undo, and Slice 5a block actions via
 *   [underPlanLock]) runs under ONE mutex, so a concurrent re-plan can never move / supersede a block
 *   between an edit's read and its append (audit fix).
 */
class DayPlanService(
    database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val profile: DayProfile = DayProfile(),
    private val planner: DayPlanner = DayPlanner(profile),
    /** Onboarding: the owner's day profile, read on every planning pass (null = the fixed [profile]). */
    private val profileSource: (() -> DayProfile)? = null,
) {
    private val queries = database.vaultFlowQueries
    private val goalsQueries = database.goalsQueries
    private val lifeQueries = database.lifeQueries
    private val healthReader = com.vaultflow.shared.connectors.HealthDailyReader(database)
    private val pinsDb = database // GUIDE: planner userPin input (docs/plans/guide-agentic.md)
    private val draftQueriesForCapacity = database.brainToolsQueries // Day review: accepted night draft capacity
    private val mutex = Mutex()

    /** The day profile for this pass: the owner's onboarding answers when wired, else the fixed one. */
    private fun currentProfile(): DayProfile = profileSource?.invoke() ?: profile

    fun today(nowMs: Long = clockNowMs()): LocalDate = IstTime.toLocalDateTime(nowMs).date

    /** IST wall-clock minute-of-day on [day] → UTC epoch ms. */
    fun atMinute(day: LocalDate, minuteOfDay: Int): Long =
        IstTime.toEpochMs(LocalDateTime(day, LocalTime(minuteOfDay / 60, minuteOfDay % 60)))

    suspend fun ensurePlanned(): PlanOutcome = mutex.withLock {
        val day = today()
        if (queries.selectPlanDay(day.toString()).executeAsOneOrNull() != null) {
            PlanOutcome(changed = false, eventId = null)
        } else {
            planTodayLocked(TRIGGER_DAY_OPEN)
        }
    }

    suspend fun planToday(trigger: String): PlanOutcome = mutex.withLock { planTodayLocked(trigger) }

    /**
     * Runs [action] under the plan mutex. [action] gets a `replan(trigger)` that re-plans WITHOUT re-taking the
     * (non-reentrant) mutex. Used by [BlockActionService] and task / habit done so their read → append → re-plan
     * is atomic with respect to every other plan edit.
     */
    suspend fun <T> underPlanLock(action: suspend (replan: suspend (String) -> PlanOutcome) -> T): T =
        mutex.withLock { action { trigger -> planTodayLocked(trigger) } }

    private suspend fun planTodayLocked(trigger: String): PlanOutcome {
        val nowMs = clockNowMs()
        val p = computeProposal(today(nowMs), nowMs, trigger)
        val unchanged = p.superseded.isEmpty() && p.resets.isEmpty() &&
            p.newBlocks.all { nb ->
                val row = p.existingById[nb.blockId]
                row != null && row.start_at == nb.startAt && row.end_at == nb.endAt
            } &&
            queries.selectPlanDay(p.day).executeAsOneOrNull()?.not_today ==
            EventCodec.json.encodeToString<List<NotTodaySnapshot>>(p.notToday)
        if (unchanged) return PlanOutcome(changed = false, eventId = null)

        val out = eventStore.append(
            listOf(Command.ProposePlan(p.day, trigger, p.newBlocks, p.superseded, p.notToday, caps = p.caps)) + p.resets,
            Actor.SYSTEM,
        ).first()
        return PlanOutcome(changed = true, eventId = (out as? AppendOutcome.Applied)?.event?.id)
    }

    /** Result of one deterministic planning pass (nothing appended). */
    internal data class Proposal(
        val day: String,
        val newBlocks: List<PlanBlockSnapshot>,
        val superseded: List<String>,
        val notToday: List<NotTodaySnapshot>,
        val caps: List<CapSource>,
        val resets: List<GoalsCommand.UpdateBlockProgress>,
        val existingById: Map<String, Plan_blocks>,
    )

    /**
     * Pure planning pass over the read models for [day] (Flow E steps 1–6): builds planner inputs, runs the
     * [DayPlanner], and returns the blocks to (re)place, the blocks to supersede and "Not today". Never appends.
     * With a [window] (IST minutes, Slice 8d `propose_plan` scopes) only blocks fully inside the window may
     * move, and new blocks are placed only inside it. Locked / started / done / past blocks never move.
     */
    internal fun computeProposal(
        day: LocalDate,
        nowMs: Long,
        trigger: String,
        window: IntRange? = null,
        /**
         * Day review (night-day-review): picks which candidate tasks the planner may place (the night draft's
         * learned capacity, carry-overs first). Tasks it drops go to Not today with [REASON_CAPACITY].
         * Null = every candidate, except the capacity-trimmed tasks of an ACCEPTED night draft for [day].
         */
        taskSelector: ((List<CandidateTask>) -> List<CandidateTask>)? = null,
    ): Proposal {
        val dayStr = day.toString()
        val profile = currentProfile()
        val startMin = window?.let { maxOf(profile.dayStartMin, it.first) } ?: profile.dayStartMin
        val endMin = window?.let { minOf(profile.dayEndMin, it.last) } ?: profile.dayEndMin
        val dayStartMs = atMinute(day, startMin)
        val dayEndMs = atMinute(day, endMin)
        val activePlanner = when {
            window != null -> DayPlanner(profile.copy(dayStartMin = startMin, dayEndMin = endMin))
            profileSource != null -> DayPlanner(profile)
            else -> planner
        }

        // Slice 5a inputs: goal links, block progress (Start/Done/Skip), today's habits.
        val linkedProjectIds = goalsQueries.selectGoalLinkedProjectIds().executeAsList().toSet()
        val progress = goalsQueries.selectBlockProgressForDay("plan:$dayStr:%").executeAsList().associateBy { it.block_id }
        val habitsDoneToday = goalsQueries.selectHabitIdsDoneOnDay(dayStr).executeAsList().toSet()
        val habitRows = goalsQueries.selectVisibleHabits().executeAsList()
            .filter { it.status == STATUS_ACTIVE && it.id !in habitsDoneToday }
        fun skips(blockId: String): Long = progress[blockId]?.skips ?: 0L

        val allTaskRows = queries.selectPlannableTasks().executeAsList()
        val skippedTwice = allTaskRows.filter { skips("plan:$dayStr:${it.id}") >= SKIP_LIMIT }.map { it.id to it.title } +
            habitRows.filter { skips("plan:$dayStr:habit:${it.id}") >= SKIP_LIMIT }.map { it.id to it.title }
        val skippedTwiceIds = skippedTwice.map { it.first }.toSet()
        val taskRows = allTaskRows.filter { it.id !in skippedTwiceIds }
        val habits = habitRows.filter { it.id !in skippedTwiceIds }
            .map { PlanningHabit(it.id, it.title, it.duration_min.toInt(), it.schedule) }
        // Provenance (audit fix): plan events carry ids only, never titles; the event's caps are the union of
        // the caps of every task / habit it places or lists, so NOTE- or NOTIF-derived inputs are never USER-labelled.
        val capsById = allTaskRows.associate { it.id to EventCodec.decodeCaps(it.caps) } +
            habitRows.associate { "habit:" + it.id to EventCodec.decodeCaps(it.caps) }
        val pinned = com.vaultflow.shared.guide.GuidePins.pinnedFor(pinsDb, day) // GUIDE: Close the day → top 3 pinned
        val allCandidates = taskRows.map { row ->
            CandidateTask(
                id = row.id,
                title = row.title,
                estimateMin = row.estimate_min?.toInt() ?: 0,
                priority = row.priority.toInt(),
                energyNeed = row.energy?.toInt() ?: DEFAULT_ENERGY_NEED,
                dueAtMs = row.due_at,
                createdAtMs = row.created_at,
                goalLinked = row.project_id != null && row.project_id in linkedProjectIds,
                recentlyTouched = row.updated_at >= nowMs - DAY_MS,
                userPinned = row.id in pinned,
                area = row.area,
            )
        }
        // Day review (night-day-review): learned capacity. A night draft picks its tasks; on a day whose night draft
        // was ACCEPTED, the tasks that draft left out for capacity stay out (new captures and pinned tasks still flow in).
        val capacityOut: Set<String> = if (taskSelector != null) {
            val kept = taskSelector(allCandidates).map { it.id }.toSet()
            allCandidates.map { it.id }.filter { it !in kept }.toSet()
        } else {
            acceptedNightDraftCapacityOut(dayStr) - pinned
        }
        val tasks = allCandidates.filter { it.id !in capacityOut }
        val fixed = fixedEventsBetween(dayStartMs, dayEndMs).map { FixedEvent(it.id, it.title, it.startAtMs, it.endAtMs) }
        val existingRows = queries.selectActivePlanBlocksForDay(dayStr).executeAsList()
        val openTaskIds = allTaskRows.map { it.id }.toSet()
        val activeHabitIds = habitRows.map { it.id }.toSet()
        // Immovable = history or the user's explicit choice. A skipped block is free to re-place; a
        // future block whose task is done / habit is checked in or archived leaves the plan (even if locked);
        // on an `overrun` re-plan, unlocked never-started blocks that are not over yet are displaced too.
        val immovableIds = existingRows.filter { r ->
            val status = progress[r.id]?.status ?: GoalsProjector.STATUS_PLANNED
            val future = r.start_at > nowMs
            val gone = when (r.kind) {
                KIND_HABIT -> r.item_id !in activeHabitIds
                else -> r.item_id !in openTaskIds
            }
            when {
                // Slice 8d scoped draft: anything not fully inside the window stays exactly where it is.
                window != null && (r.start_at < dayStartMs || r.end_at > dayEndMs) -> true
                status == GoalsProjector.STATUS_SKIPPED -> false
                status == GoalsProjector.STATUS_DONE || status == GoalsProjector.STATUS_STARTED -> true
                gone && r.start_at >= nowMs -> false
                // Overrun: an unlocked block the overrun ran into (never started, not yet over) is displaced, so it may move.
                trigger == TRIGGER_OVERRUN && r.locked == 0L && r.end_at > nowMs -> false
                else -> r.locked == 1L || !future
            }
        }.map { it.id }.toSet()
        val existing = existingRows.filter { it.id in immovableIds }.map { r ->
            PlannedBlock(r.id, r.day, r.start_at, r.end_at, r.item_id, r.kind, locked = true, reason = r.reason ?: "")
        }
        val energy = latestEnergy(day)?.let { listOf(EnergyCheckin(it.second, it.first)) }.orEmpty()

        // Connectors (Health Connect): a short night lowers the day's energy curve by 1 (numbers only).
        val energyOffset = healthReader.energyOffset(day, nowMs)
        val plan = activePlanner.plan(day, nowMs, tasks, fixed, existing, energy, habits, energyOffset, slotTemplates())

        val existingById = existingRows.associateBy { it.id }
        val newBlocks = plan.blocks
            .filter { (it.kind == KIND_TASK || it.kind == KIND_HABIT) && it.id !in immovableIds }
            .map { b ->
                PlanBlockSnapshot(
                    blockId = b.id,
                    day = dayStr,
                    startAt = b.startAtMs,
                    endAt = b.endAtMs,
                    itemId = b.itemId,
                    kind = b.kind,
                    reason = b.reason,
                )
            }
        val newIds = newBlocks.map { it.blockId }.toSet()
        val superseded = existingRows
            .filter { it.id !in immovableIds && it.id !in newIds }
            .map { it.id }
            .sorted()
        val notToday = plan.notToday.map { NotTodaySnapshot(itemId = it.itemId, reason = it.reason) } +
            skippedTwice.map { (id, _) -> NotTodaySnapshot(itemId = id, reason = REASON_SKIPPED_TWICE) } +
            capacityOut.sorted().map { NotTodaySnapshot(itemId = it, reason = REASON_CAPACITY) }
        fun capsOf(kind: String, id: String?): List<CapSource> =
            id?.let { if (kind == KIND_HABIT) capsById["habit:$it"] else capsById[it] }.orEmpty()
        val planCaps = (
            newBlocks.flatMap { capsOf(it.kind, it.itemId) } +
                notToday.flatMap { capsById[it.itemId] ?: capsById["habit:${it.itemId}"].orEmpty() }
            ).distinct().sortedBy { it.tag }.ifEmpty { listOf(CapSource.USER) }
        // A re-placed skipped block is planned again (its skip count is kept).
        val resets = newBlocks
            .filter { progress[it.blockId]?.status == GoalsProjector.STATUS_SKIPPED }
            .map { nb ->
                GoalsCommand.UpdateBlockProgress(
                    nb.blockId,
                    mapOf(
                        "status" to FieldChange(
                            JsonPrimitive(GoalsProjector.STATUS_SKIPPED),
                            JsonPrimitive(GoalsProjector.STATUS_PLANNED),
                        ),
                    ),
                    planCaps,
                )
            }
        return Proposal(dayStr, newBlocks, superseded, notToday, planCaps, resets, existingById)
    }

    /** Day review: task ids an ACCEPTED night draft for [day] left out for capacity (empty = no such draft). */
    private fun acceptedNightDraftCapacityOut(day: String): Set<String> {
        val row = draftQueriesForCapacity.selectPlanDraftById(nightDraftId(day)).executeAsOneOrNull() ?: return emptySet()
        if (row.status != PlanDraftProjector.STATUS_ACCEPTED) return emptySet()
        return runCatching { EventCodec.json.decodeFromString<List<NotTodaySnapshot>>(row.not_today) }.getOrDefault(emptyList())
            .filter { it.reason == REASON_CAPACITY }.map { it.itemId }.toSet()
    }

    suspend fun setLocked(blockId: String, locked: Boolean): PlanEditResult = mutex.withLock {
        val row = queries.selectPlanBlockById(blockId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L || row.kind.isEmpty()) return PlanEditResult.Rejected("block_not_found")
        val current = row.locked == 1L
        if (current == locked) return PlanEditResult.Rejected("unchanged")
        update(blockId, mapOf("locked" to FieldChange(JsonPrimitive(current), JsonPrimitive(locked))))
    }

    /** Moves a block (snapped to the 15-min grid) and locks it so a re-plan keeps the user's choice. */
    suspend fun moveBlock(blockId: String, requestedStartMs: Long): PlanEditResult = mutex.withLock {
        when (val m = moveChanges(blockId, requestedStartMs, clockNowMs())) {
            is MoveBuild.Invalid -> PlanEditResult.Rejected(m.code)
            is MoveBuild.Ready -> update(blockId, m.changes)
        }
    }

    sealed interface MoveBuild {
        data class Ready(val changes: Map<String, FieldChange>, val newStart: Long, val newEnd: Long) : MoveBuild
        data class Invalid(val code: String) : MoveBuild
    }

    /**
     * Read-only validation + field changes of a block move (snapped to the grid, locks the block). Shared by
     * [moveBlock] (Plan tab, under the plan lock) and the brain's `move_block` tool (ToolCommandBuilder; the
     * approved command then goes through EventStore.append like any other).
     */
    fun moveChanges(blockId: String, requestedStartMs: Long, nowMs: Long): MoveBuild {
        val row = queries.selectPlanBlockById(blockId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L || row.kind.isEmpty()) return MoveBuild.Invalid("block_not_found")
        val profile = currentProfile()
        val grid = profile.slotGranularityMin * 60_000L
        val newStart = (requestedStartMs + grid / 2).floorDiv(grid) * grid
        val duration = row.end_at - row.start_at
        val newEnd = newStart + duration
        val day = LocalDate.parse(row.day)
        val dayStartMs = atMinute(day, profile.dayStartMin)
        val dayEndMs = atMinute(day, profile.dayEndMin)

        if (newStart == row.start_at) return MoveBuild.Invalid("unchanged")
        if (newStart < dayStartMs || newEnd > dayEndMs) return MoveBuild.Invalid("outside_day")
        if (newStart < nowMs) return MoveBuild.Invalid("in_past")
        val others = queries.selectActivePlanBlocksForDay(row.day).executeAsList().filter { it.id != blockId }
        if (others.any { it.start_at < newEnd && newStart < it.end_at }) return MoveBuild.Invalid("overlaps_block")
        if (fixedEventsBetween(dayStartMs, dayEndMs).any { it.startAtMs < newEnd && newStart < it.endAtMs }) {
            return MoveBuild.Invalid("overlaps_fixed_event")
        }
        val due = row.item_id?.let { queries.selectItemById(it).executeAsOneOrNull()?.due_at }
        if (due != null && due > nowMs && newEnd > due) return MoveBuild.Invalid("misses_deadline")

        val changes = buildMap {
            put("startAt", FieldChange(JsonPrimitive(row.start_at), JsonPrimitive(newStart)))
            put("endAt", FieldChange(JsonPrimitive(row.end_at), JsonPrimitive(newEnd)))
            if (row.locked != 1L) put("locked", FieldChange(JsonPrimitive(false), JsonPrimitive(true)))
        }
        return MoveBuild.Ready(changes, newStart, newEnd)
    }

    suspend fun addFixedEvent(title: String, startMs: Long, endMs: Long): PlanEditResult = mutex.withLock {
        val clean = title.trim()
        if (clean.isEmpty()) return PlanEditResult.Rejected("title_required")
        if (endMs <= startMs) return PlanEditResult.Rejected("end_before_start")
        val id = Id.uuidv7(clockNowMs())
        val out = eventStore.append(
            listOf(Command.CreateFixedEvent(id, FixedEventSnapshot(clean, startMs, endMs))),
            Actor.USER,
        ).single()
        planTodayLocked(TRIGGER_FIXED_ADDED)
        applied(out)
    }

    suspend fun deleteFixedEvent(fixedEventId: String): PlanEditResult = mutex.withLock {
        val row = queries.selectFixedEventById(fixedEventId).executeAsOneOrNull()
        if (row == null || row.deleted == 1L) return PlanEditResult.Rejected("fixed_event_not_found")
        val out = eventStore.append(
            listOf(Command.DeleteFixedEvent(Id(row.id), FixedEventSnapshot(row.title, row.start_at, row.end_at))),
            Actor.USER,
        ).single()
        planTodayLocked(TRIGGER_FIXED_REMOVED)
        applied(out)
    }

    /** Records energy 1..5; a low reading (≤ 2) re-plans the rest of the day. */
    suspend fun logEnergy(value: Int): PlanEditResult = mutex.withLock {
        if (value !in 1..5) return PlanEditResult.Rejected("energy_out_of_range")
        val nowMs = clockNowMs()
        val out = eventStore.append(
            listOf(Command.RecordCheckin(Id.uuidv7(nowMs), CheckinRecordedPayload.KIND_ENERGY, value, nowMs)),
            Actor.USER,
        ).single()
        if (value <= LOW_ENERGY_MAX) planTodayLocked(TRIGGER_LOW_ENERGY)
        applied(out)
    }

    suspend fun undo(eventId: Id): PlanEditResult = mutex.withLock {
        val out = eventStore.append(listOf(Command.Undo(eventId)), Actor.USER).single()
        when (out) {
            is AppendOutcome.Applied -> PlanEditResult.Applied(out.event.id)
            is AppendOutcome.Conflict -> PlanEditResult.Rejected("undo_conflict")
            is AppendOutcome.Refused -> PlanEditResult.Rejected("undo_refused")
        }
    }

    fun view(nowMs: Long = clockNowMs()): PlanView {
        val profile = currentProfile()
        val day = today(nowMs)
        val dayStr = day.toString()
        val dayStartMs = atMinute(day, profile.dayStartMin)
        val dayEndMs = atMinute(day, profile.dayEndMin)
        val planDay = queries.selectPlanDay(dayStr).executeAsOneOrNull()
        // Titles are joined from the source rows by id (plan events never carry them; legacy titles are a fallback).
        fun habitTitle(id: String?) = id?.let { goalsQueries.selectHabitById(it).executeAsOneOrNull()?.title }
        fun itemTitle(id: String?) = id?.let { queries.selectItemById(it).executeAsOneOrNull()?.title }
        // The stored list is the last proposal's; anything deleted, archived, done (or a habit checked in /
        // archived) since then is dropped here, with the same "still plannable" rule computeProposal uses.
        val stored = planDay?.not_today?.let { EventCodec.json.decodeFromString<List<NotTodaySnapshot>>(it) }.orEmpty()
        val live = if (stored.isEmpty()) emptySet() else plannableIds(dayStr)
        val notToday = stored.filter { it.itemId in live }
            .map { n -> n.copy(title = itemTitle(n.itemId) ?: habitTitle(n.itemId) ?: n.title) }
        val progress = goalsQueries.selectBlockProgressForDay("plan:$dayStr:%").executeAsList().associateBy { it.block_id }
        fun overdue(itemId: String?): Boolean {
            val item = itemId?.let { queries.selectItemById(it).executeAsOneOrNull() } ?: return false
            return item.status != STATUS_DONE && item.due_at != null && item.due_at <= nowMs
        }
        return PlanView(
            day = dayStr,
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            blocks = queries.selectActivePlanBlocksForDay(dayStr).executeAsList().map {
                val p = progress[it.id]
                PlanBlockView(
                    id = it.id,
                    itemId = it.item_id,
                    title = (if (it.kind == KIND_HABIT) habitTitle(it.item_id) else itemTitle(it.item_id)) ?: it.title,
                    startAtMs = it.start_at,
                    endAtMs = it.end_at,
                    locked = it.locked == 1L,
                    kind = it.kind,
                    status = p?.status ?: GoalsProjector.STATUS_PLANNED,
                    skips = (p?.skips ?: 0L).toInt(),
                    overdue = it.kind == KIND_TASK && overdue(it.item_id),
                )
            },
            fixedEvents = fixedEventsBetween(dayStartMs, dayEndMs),
            notToday = notToday,
            latestEnergy = latestEnergy(day)?.first,
            hasPlan = planDay != null,
        )
    }

    /** Ids that may still appear in today's plan: open tasks, and active habits not yet done on [dayStr]. */
    private fun plannableIds(dayStr: String): Set<String> {
        val habitsDone = goalsQueries.selectHabitIdsDoneOnDay(dayStr).executeAsList().toSet()
        return queries.selectPlannableTasks().executeAsList().map { it.id }.toSet() +
            goalsQueries.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE && it.id !in habitsDone }.map { it.id }
    }

    /** True when today's stored "Not today" list names something that is no longer plannable (deleted / done). */
    fun notTodayIsStale(nowMs: Long = clockNowMs()): Boolean {
        val dayStr = today(nowMs).toString()
        val stored = queries.selectPlanDay(dayStr).executeAsOneOrNull()?.not_today
            ?.let { EventCodec.json.decodeFromString<List<NotTodaySnapshot>>(it) }.orEmpty()
        if (stored.isEmpty()) return false
        val live = plannableIds(dayStr)
        return stored.any { it.itemId !in live }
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

    /** Live ideal-week templates (Wave 2) for the planner. */
    fun slotTemplates(): List<SlotTemplate> = slotTemplatesOf(lifeQueries)

    companion object {
        /** Live ideal-week slot templates as planner input (shared by the day plan and the Night Mind preview). */
        fun slotTemplatesOf(q: com.vaultflow.shared.store.LifeQueries): List<SlotTemplate> =
            q.selectLiveSlotTemplates().executeAsList().map { SlotTemplate(it.id, it.area, it.label, it.days.split(",").filter(String::isNotEmpty).toSet(), it.start_min.toInt(), it.end_min.toInt(), it.created_at) }

        const val KIND_TASK = "task"
        const val KIND_HABIT = "habit"
        const val STATUS_DONE = "done"
        const val SKIP_LIMIT = 2L
        const val REASON_SKIPPED_TWICE = "skipped_twice"
        /** Day review: left out of a night draft by the learned capacity (night-day-review). */
        const val REASON_CAPACITY = "capacity"
        /** Day review: the night draft for the next day (night-day-review). */
        const val TRIGGER_NIGHT_REVIEW = "night_review"

        /** Deterministic id of the night draft for [day] (one per day, whichever device drafts it). */
        fun nightDraftId(day: String) = "nightdraft:$day"
        const val DEFAULT_ENERGY_NEED = 3
        const val LOW_ENERGY_MAX = 2
        const val DAY_MS = 86_400_000L

        const val TRIGGER_MANUAL = "manual"
        const val TRIGGER_DAY_OPEN = "day_open"
        const val TRIGGER_FIXED_ADDED = "fixed_event_added"
        const val TRIGGER_FIXED_REMOVED = "fixed_event_removed"
        const val TRIGGER_LOW_ENERGY = "low_energy"
        const val TRIGGER_OVERRUN = "overrun"
        const val TRIGGER_SKIPPED_TWICE = "skipped_twice"
        const val TRIGGER_TASK_DONE = "task_done"
        /** "Not today" named a task / habit that was deleted, archived or done since (any device, any path). */
        const val TRIGGER_ITEMS_CHANGED = "items_changed"

        /** IST calendar day of [nowMs] as `YYYY-MM-DD`. */
        fun istDay(nowMs: Long): String = IstTime.toLocalDateTime(nowMs).date.toString()

        /** UTC ms of [minuteOfDay] (IST) on the IST calendar day of [nowMs]. */
        fun istMinuteOfDayMs(nowMs: Long, minuteOfDay: Int): Long =
            IstTime.toEpochMs(
                LocalDateTime(IstTime.toLocalDateTime(nowMs).date, LocalTime(minuteOfDay / 60, minuteOfDay % 60)),
            )
    }
}
