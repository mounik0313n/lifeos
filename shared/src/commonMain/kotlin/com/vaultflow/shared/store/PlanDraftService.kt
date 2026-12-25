package com.vaultflow.shared.store

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.NotTodaySnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.events.PlanDraftSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonPrimitive

/** A draft plan as shown in the Plan tab (titles joined from the source rows by id). */
data class PlanDraftView(
    val id: String,
    val day: String,
    val scope: String,
    val blocks: List<PlanDraftBlockView>,
    val supersededCount: Int,
    val notTodayCount: Int,
    val createdAtMs: Long,
)

data class PlanDraftBlockView(val blockId: String, val itemId: String?, val kind: String, val title: String, val startAtMs: Long, val endAtMs: Long)

sealed interface DraftResult {
    data class Done(val sagaId: String, val eventIds: List<Id>) : DraftResult
    data class Refused(val reason: String) : DraftResult
}

/**
 * `propose_plan` executor (Slice 8d, ARCHITECTURE §5 "plan blocks in draft state" + §8 Flow E):
 * - [buildDraft] runs the REAL deterministic planner ([DayPlanService.computeProposal]) for today or a later day,
 *   optionally clipped to a scope window, and returns a [BrainToolCommand.ProposeDraft] (nothing is appended here;
 *   the Interpreter appends it after the gates).
 * - [accept] commits a draft as ONE saga (`accept:<draftId>`) of `plan.block.updated` events with full before/after
 *   values (accepted blocks are locked so a re-plan keeps them) + `plan.draft.status_set` draft→accepted. It runs
 *   under the plan mutex and refuses a stale draft (locked / started / past / overlapping target). [undoAccept]
 *   undoes that saga; [reject] is `status_set` draft→rejected.
 * Locked, started, done and past blocks are never touched, in the draft or in accept.
 */
class PlanDraftService(
    database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    internal val dayPlanService: DayPlanService,
) {
    private val queries = database.vaultFlowQueries
    private val goalsQueries = database.goalsQueries

    /** QA fix: habit titles for the brain's `move_block` descriptions (read-only). */
    internal val goalsQueriesForBrain get() = goalsQueries
    private val draftQueries = database.brainToolsQueries
    private val brainQueries = database.brainQueries

    /** Builds (does not append) a draft for [dayArg] (`YYYY-MM-DD` | `today` | `tomorrow` | null) and [scope]. */
    fun buildDraft(dayArg: String?, scope: String?, nowMs: Long): DraftBuild {
        val today = dayPlanService.today(nowMs)
        val day = resolveDay(dayArg, today) ?: return DraftBuild.Invalid("bad_day")
        if (day < today || day > today.plus(DatePeriod(days = MAX_DAYS_AHEAD))) return DraftBuild.Invalid("day_out_of_range")
        val sc = (scope ?: SCOPE_DAY).lowercase()
        val window = SCOPES[sc] ?: return DraftBuild.Invalid("bad_scope")
        val p = dayPlanService.computeProposal(day, nowMs, DayPlanService.TRIGGER_MANUAL, window.takeIf { sc != SCOPE_DAY })
        if (p.newBlocks.isEmpty() && p.superseded.isEmpty()) return DraftBuild.Invalid("nothing_to_plan")
        val snapshot = PlanDraftSnapshot(p.day, sc, p.newBlocks, p.superseded, p.notToday)
        return DraftBuild.Ready(snapshot, p.caps)
    }

    sealed interface DraftBuild {
        data class Ready(val snapshot: PlanDraftSnapshot, val caps: List<CapSource>) : DraftBuild
        data class Invalid(val code: String) : DraftBuild
    }

    fun openDrafts(nowMs: Long = clockNowMs()): List<PlanDraftView> =
        draftQueries.selectOpenPlanDraftsFromDay(DayPlanService.istDay(nowMs)).executeAsList().map { row ->
            val blocks = EventCodec.json.decodeFromString<List<PlanBlockSnapshot>>(row.blocks)
            PlanDraftView(
                id = row.id,
                day = row.day,
                scope = row.scope,
                blocks = blocks.map { b -> PlanDraftBlockView(b.blockId, b.itemId, b.kind, titleOf(b.kind, b.itemId), b.startAt, b.endAt) },
                supersededCount = EventCodec.json.decodeFromString<List<String>>(row.superseded).size,
                notTodayCount = EventCodec.json.decodeFromString<List<NotTodaySnapshot>>(row.not_today).size,
                createdAtMs = row.created_at,
            )
        }

    suspend fun accept(draftId: String): DraftResult = dayPlanService.underPlanLock { _ ->
        val nowMs = clockNowMs()
        val row = draftQueries.selectPlanDraftById(draftId).executeAsOneOrNull()
            ?.takeIf { it.field_hlc.contains("\"${PlanDraftProjector.GROUP_CONTENT}\"") }
            ?: return@underPlanLock DraftResult.Refused("draft_not_found")
        if (row.status != PlanDraftProjector.STATUS_DRAFT) return@underPlanLock DraftResult.Refused("already_${row.status}")
        val blocks = EventCodec.json.decodeFromString<List<PlanBlockSnapshot>>(row.blocks)
        val supersededIds = EventCodec.json.decodeFromString<List<String>>(row.superseded).toMutableSet()
        val progress = goalsQueries.selectBlockProgressForDay("plan:${row.day}:%").executeAsList().associateBy { it.block_id }
        fun immovable(r: com.vaultflow.shared.store.Plan_blocks): Boolean {
            val st = progress[r.id]?.status
            return r.locked == 1L || r.start_at <= nowMs ||
                st == GoalsProjector.STATUS_STARTED || st == GoalsProjector.STATUS_DONE
        }
        val active = queries.selectActivePlanBlocksForDay(row.day).executeAsList()
        val activeById = active.associateBy { it.id }
        val draftIds = blocks.map { it.blockId }.toSet()
        val fixed = queries.selectActiveFixedEventsBetween(
            dayPlanService.atMinute(LocalDate.parse(row.day), 0),
            dayPlanService.atMinute(LocalDate.parse(row.day).plus(DatePeriod(days = 1)), 0),
        ).executeAsList()
        for (b in blocks) {
            if (b.startAt <= nowMs) return@underPlanLock DraftResult.Refused("stale_draft:in_past")
            activeById[b.blockId]?.let { if (immovable(it)) return@underPlanLock DraftResult.Refused("stale_draft:locked") }
            if (b.kind == DayPlanService.KIND_TASK) {
                val item = b.itemId?.let { queries.selectItemById(it).executeAsOneOrNull() }
                if (item == null || item.deleted == 1L || item.status == DayPlanService.STATUS_DONE) {
                    return@underPlanLock DraftResult.Refused("stale_draft:item_gone")
                }
            }
            if (fixed.any { it.start_at < b.endAt && b.startAt < it.end_at }) return@underPlanLock DraftResult.Refused("stale_draft:fixed_event")
            for (r in active) {
                if (r.id in draftIds || r.start_at >= b.endAt || b.startAt >= r.end_at) continue
                // An overlapping block the draft did not plan: immovable → stale; movable → superseded with the rest.
                if (immovable(r)) return@underPlanLock DraftResult.Refused("stale_draft:overlap")
                supersededIds += r.id
            }
        }
        val caps = EventCodec.decodeCaps(row.caps)
        val cmds = mutableListOf<Command>()
        for (b in blocks) {
            val cur = activeById[b.blockId]
            val changes = if (cur != null) {
                buildMap {
                    if (cur.start_at != b.startAt) put("startAt", FieldChange(JsonPrimitive(cur.start_at), JsonPrimitive(b.startAt)))
                    if (cur.end_at != b.endAt) put("endAt", FieldChange(JsonPrimitive(cur.end_at), JsonPrimitive(b.endAt)))
                    put("locked", FieldChange(JsonPrimitive(false), JsonPrimitive(true)))
                }
            } else {
                val old = queries.selectPlanBlockById(b.blockId).executeAsOneOrNull()
                fun j(s: String?) = s?.let(::JsonPrimitive)
                mapOf(
                    "day" to FieldChange(j(old?.day), JsonPrimitive(b.day)),
                    "startAt" to FieldChange(old?.start_at?.let(::JsonPrimitive), JsonPrimitive(b.startAt)),
                    "endAt" to FieldChange(old?.end_at?.let(::JsonPrimitive), JsonPrimitive(b.endAt)),
                    "itemId" to FieldChange(j(old?.item_id), j(b.itemId)),
                    "kind" to FieldChange(j(old?.kind), JsonPrimitive(b.kind)),
                    "reason" to FieldChange(j(old?.reason), JsonPrimitive(b.reason)),
                    "locked" to FieldChange(JsonPrimitive((old?.locked ?: 0L) == 1L), JsonPrimitive(true)),
                    "deleted" to FieldChange(JsonPrimitive(1L), JsonPrimitive(0L)),
                )
            }
            cmds += Command.UpdatePlanBlock(b.blockId, changes, caps)
        }
        for (id in supersededIds.sorted()) {
            val r = activeById[id] ?: continue
            if (immovable(r) || id in draftIds) continue
            cmds += Command.UpdatePlanBlock(id, mapOf("deleted" to FieldChange(JsonPrimitive(0L), JsonPrimitive(1L))), caps)
        }
        cmds += BrainToolCommand.SetDraftStatus(Id(draftId), PlanDraftProjector.STATUS_DRAFT, PlanDraftProjector.STATUS_ACCEPTED)
        val saga = Id(acceptSagaId(draftId))
        val outs = eventStore.append(cmds, Actor.USER, saga)
        val ids = outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }
        DraftResult.Done(saga.value, ids)
    }

    suspend fun reject(draftId: String): DraftResult = dayPlanService.underPlanLock { _ ->
        val row = draftQueries.selectPlanDraftById(draftId).executeAsOneOrNull()
            ?: return@underPlanLock DraftResult.Refused("draft_not_found")
        if (row.status != PlanDraftProjector.STATUS_DRAFT) return@underPlanLock DraftResult.Refused("already_${row.status}")
        val out = eventStore.append(
            listOf(BrainToolCommand.SetDraftStatus(Id(draftId), PlanDraftProjector.STATUS_DRAFT, PlanDraftProjector.STATUS_REJECTED)),
            Actor.USER,
        ).single()
        when (out) {
            is AppendOutcome.Applied -> DraftResult.Done("", listOf(out.event.id))
            is AppendOutcome.Conflict -> DraftResult.Refused("conflict")
            is AppendOutcome.Refused -> DraftResult.Refused(out.reason)
        }
    }

    /** Undoes an accepted draft (newest event first); the draft returns to `draft`. */
    suspend fun undoAccept(draftId: String): DraftResult = dayPlanService.underPlanLock { _ ->
        val ids = brainQueries.selectUndoableSagaEvents(acceptSagaId(draftId)).executeAsList()
        if (ids.isEmpty()) return@underPlanLock DraftResult.Refused("nothing_to_undo")
        val done = mutableListOf<Id>()
        for (id in ids) {
            when (val out = eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER).single()) {
                is AppendOutcome.Applied -> done += out.event.id
                is AppendOutcome.Conflict, is AppendOutcome.Refused -> Unit
            }
        }
        if (done.size == ids.size) DraftResult.Done(acceptSagaId(draftId), done) else DraftResult.Refused("undo_partial:${done.size}/${ids.size}")
    }

    fun draftStatus(draftId: String): String? = draftQueries.selectPlanDraftById(draftId).executeAsOneOrNull()?.status

    private fun titleOf(kind: String, itemId: String?): String = when {
        itemId == null -> ""
        kind == DayPlanService.KIND_HABIT -> goalsQueries.selectHabitById(itemId).executeAsOneOrNull()?.title ?: ""
        else -> queries.selectItemById(itemId).executeAsOneOrNull()?.title ?: ""
    }

    companion object {
        const val SCOPE_DAY = "day"
        const val MAX_DAYS_AHEAD = 7

        /** IST minute windows per scope (clipped to the day profile). */
        val SCOPES: Map<String, IntRange> = mapOf(
            SCOPE_DAY to 0..(24 * 60),
            "morning" to (6 * 60)..(12 * 60),
            "afternoon" to (12 * 60)..(17 * 60),
            "evening" to (17 * 60)..(23 * 60),
        )

        fun acceptSagaId(draftId: String) = "accept:$draftId"

        fun resolveDay(arg: String?, today: LocalDate): LocalDate? = when (val a = arg?.trim()?.lowercase()) {
            null, "", "today" -> today
            "tomorrow" -> today.plus(DatePeriod(days = 1))
            else -> runCatching { LocalDate.parse(a) }.getOrNull()
        }
    }
}
