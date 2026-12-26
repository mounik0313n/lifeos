package com.vaultflow.shared.night

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.WorkSignalReader
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.DayReviewedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.PlanBlockUpdatedPayload
import com.vaultflow.shared.events.PlanDraftSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.BrainToolCommand
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsProjector
import com.vaultflow.shared.store.PlanDraftProjector
import com.vaultflow.shared.store.RecordDayReviewCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Reads one IST day's [DayFacts] from the read models (+ hot-tier work signals, sleep / alignment sources). */
class DayFactsReader(
    private val db: VaultFlowDatabase,
    private val sources: DayReviewSources = DayReviewSources(),
    private val planner: DayPlanner = DayPlanner(),
) {
    fun read(day: LocalDate, nowMs: Long): DayFacts {
        val q = db.vaultFlowQueries
        val g = db.goalsQueries
        val dayStr = day.toString()
        val from = NightWindow.istDayStartMs(day)
        val to = NightWindow.istDayStartMs(day.plus(DatePeriod(days = 1)))
        val blocks = q.selectActivePlanBlocksForDay(dayStr).executeAsList()
        val progress = g.selectBlockProgressForDay("plan:$dayStr:%").executeAsList().associateBy { it.block_id }
        val blockIds = blocks.map { it.id }.toSet()

        // Same-day events: moved blocks (a start change on an existing block) and tasks marked done.
        val moved = mutableSetOf<String>()
        val doneOnDay = mutableSetOf<String>()
        for (e in db.nightQueries.selectEventsBetweenHlc(ActivityIngest.hlcBound(from), ActivityIngest.hlcBound(to)).executeAsList()) {
            when (val p = runCatching { EventCodec.decodePayload(e.payload) }.getOrNull()) {
                is PlanBlockUpdatedPayload -> if (e.entity_id in blockIds) {
                    val c = p.changes["startAt"]
                    if (c != null && c.before != null && c.before !is JsonNull && c.before != c.after) moved += e.entity_id
                }
                is com.vaultflow.shared.events.ItemUpdatedPayload -> {
                    val after = (p.changes["status"]?.after as? JsonPrimitive)?.content
                    if (after == DayPlanService.STATUS_DONE) doneOnDay += e.entity_id
                }
                else -> Unit
            }
        }
        val open = q.selectPlannableTasks().executeAsList()
        val openIds = open.map { it.id }.toSet()
        // Undo-aware: a task re-opened later does not count as done.
        val done = doneOnDay.filter { id -> q.selectItemById(id).executeAsOneOrNull()?.let { it.status == DayPlanService.STATUS_DONE && it.kind == "task" } == true }.toSet()
        val linked = g.selectGoalLinkedProjectIds().executeAsList().toSet()
        val urgency = open.associate { row ->
            row.id to planner.scoreTask(
                CandidateTask(
                    id = row.id, title = row.title, estimateMin = row.estimate_min?.toInt() ?: 0, priority = row.priority.toInt(),
                    energyNeed = row.energy?.toInt() ?: DayPlanService.DEFAULT_ENERGY_NEED, dueAtMs = row.due_at, createdAtMs = row.created_at,
                    goalLinked = row.project_id != null && row.project_id in linked,
                ),
                to,
            )
        }
        val habits = g.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE && HabitSchedule.matches(it.schedule, day) }
        val habitDone = g.selectHabitIdsDoneOnDay(dayStr).executeAsList().toSet()
        val workActs = WorkSignalReader(db).activitiesBetween(from, to, nowMs)
        val work: Int? = if (workActs.isEmpty()) null else (workActs.sumOf { it.seconds.toLong() } / 60L).toInt()
        val sleep: Int? = sources.sleep?.sleepMinutes(day, nowMs) ?: HealthDailyReader(db).day(day, nowMs)?.sleepMin?.toInt()
        val energy = q.selectAllCheckins().executeAsList()
            .filter { it.kind == CheckinRecordedPayload.KIND_ENERGY && it.at >= from && it.at < to }.map { it.value_.toInt() }
        return DayFacts(
            day = day,
            blocks = blocks.map { b ->
                val p = progress[b.id]
                BlockFact(b.id, b.item_id, b.kind, p?.status ?: GoalsProjector.STATUS_PLANNED, b.start_at, b.end_at, p?.started_at, p?.finished_at, b.id in moved)
            },
            doneTaskIds = done,
            openTaskIds = openIds,
            overdueOpenIds = open.filter { it.due_at != null && it.due_at < to }.map { it.id },
            urgency = urgency,
            habitsDue = habits.size,
            habitsDone = habits.count { it.id in habitDone },
            workMin = work,
            sleepMin = sleep,
            alignmentPct = sources.alignment.alignmentPct(day, nowMs),
            energy = energy,
        )
    }
}

sealed interface NightDraftOutcome {
    data class Proposed(val draftId: String, val day: String, val tasks: Int, val blocks: Int, val capacityOut: Int) : NightDraftOutcome
    data class Skipped(val reason: String) : NightDraftOutcome
}

data class DayReviewOutcome(val review: DayReviewedPayload, val appended: Boolean, val draft: NightDraftOutcome)

/**
 * Runs the [DayReviewEngine] for a day and drafts the next day (ARCHITECTURE §11 Night Mind step "Review the day" +
 * step E; also on Goodnight, and at the first app open after 04:00 when the previous day has no review).
 * Writes only through [EventStore.append]: one Irreversible `day.reviewed` (USER provenance: the owner's own plan,
 * tasks and habits as numbers + ids) and one `plan.draft.proposed` DRAFT (actor system, caps = the planned rows').
 * The draft is never committed here; the owner accepts it (existing draft flow, an undoable saga).
 */
class DayReviewService(
    private val db: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val dayPlanService: DayPlanService?,
    private val clockNowMs: () -> Long,
    sources: DayReviewSources = DayReviewSources(),
) {
    private val facts = DayFactsReader(db, sources)
    private val planner = DayPlanner()
    private val r = db.dayReviewQueries

    fun review(day: String): DayReviewedPayload? = r.selectDayReview(day).executeAsOneOrNull()?.let { decode(it.data_) }

    fun latestUpTo(day: String): DayReviewedPayload? = r.selectLatestDayReviewUpTo(day).executeAsOneOrNull()?.let { decode(it.data_) }

    fun between(from: String, to: String): List<DayReviewedPayload> = r.selectDayReviewsBetween(from, to).executeAsList().mapNotNull { decode(it.data_) }

    /** Reviews [day] (a stored review is reused unless [force]) and drafts the following day. */
    suspend fun reviewAndPlan(day: LocalDate, trigger: String, force: Boolean = false): DayReviewOutcome {
        val (rev, appended) = reviewDay(day, trigger, force)
        val draft = draftNextDay(rev, force)
        return DayReviewOutcome(rev, appended, draft)
    }

    suspend fun reviewDay(day: LocalDate, trigger: String, force: Boolean = false): Pair<DayReviewedPayload, Boolean> {
        val existing = review(day.toString())
        if (existing != null && !force) return existing to false
        val now = clockNowMs()
        val history = between(day.plus(DatePeriod(days = -(DayReviewEngine.TREND_DAYS - 1))).toString(), day.plus(DatePeriod(days = -1)).toString())
            .map { it.toPast() }
        val payload = DayReviewEngine.review(facts.read(day, now), history, now, trigger)
        val out = eventStore.append(listOf(RecordDayReviewCommand(payload)), Actor.SYSTEM).single()
        return payload to (out is AppendOutcome.Applied)
    }

    /**
     * Drafts the day after [review] with the real planner: carry-overs first (most urgent first), then by score, up
     * to the learned capacity; the rest goes to Not today ("capacity"). One draft per day (`nightdraft:<day>`):
     * an accepted / rejected one is never replaced; an open one only on [force] ("Run again").
     */
    suspend fun draftNextDay(review: DayReviewedPayload, force: Boolean = false): NightDraftOutcome {
        val dps = dayPlanService ?: return NightDraftOutcome.Skipped("no_planner")
        val target = LocalDate.parse(review.day).plus(DatePeriod(days = 1))
        val draftId = DayPlanService.nightDraftId(target.toString())
        return dps.underPlanLock { _ ->
            val now = clockNowMs()
            if (target < IstTime.toLocalDateTime(now).date) return@underPlanLock NightDraftOutcome.Skipped("day_past")
            val row = db.brainToolsQueries.selectPlanDraftById(draftId).executeAsOneOrNull()
            val status = row?.takeIf { it.field_hlc.contains("\"${PlanDraftProjector.GROUP_STATUS}\"") }?.status
            when {
                status == PlanDraftProjector.STATUS_ACCEPTED || status == PlanDraftProjector.STATUS_REJECTED ->
                    return@underPlanLock NightDraftOutcome.Skipped("already_$status")
                status == PlanDraftProjector.STATUS_DRAFT && !force -> return@underPlanLock NightDraftOutcome.Skipped("exists")
            }
            // Morning catch-up for today: a day that is already planned keeps its plan.
            if (target == IstTime.toLocalDateTime(now).date && db.vaultFlowQueries.selectPlanDay(target.toString()).executeAsOneOrNull() != null) {
                return@underPlanLock NightDraftOutcome.Skipped("already_planned")
            }
            val dayStart = NightWindow.istDayStartMs(target)
            val p = dps.computeProposal(target, now, DayPlanService.TRIGGER_NIGHT_REVIEW) { cands ->
                DayReviewEngine.pick(
                    cands, id = { it.id }, score = { planner.scoreTask(it, maxOf(now, dayStart)) }, pinned = { it.userPinned },
                    carried = review.carried, capacity = review.capacityNext,
                )
            }
            if (p.newBlocks.isEmpty()) return@underPlanLock NightDraftOutcome.Skipped("nothing_to_plan")
            val snapshot = PlanDraftSnapshot(p.day, "day", p.newBlocks, p.superseded, p.notToday)
            eventStore.append(listOf(BrainToolCommand.ProposeDraft(Id(draftId), snapshot, p.caps)), Actor.SYSTEM)
            NightDraftOutcome.Proposed(
                draftId, p.day,
                tasks = p.newBlocks.count { it.kind == DayPlanService.KIND_TASK },
                blocks = p.newBlocks.size,
                capacityOut = p.notToday.count { it.reason == DayPlanService.REASON_CAPACITY },
            )
        }
    }

    /**
     * First open after 04:00 IST: when the previous day has no review yet, review it and draft today.
     * Returns true when it reviewed something.
     */
    suspend fun catchUp(nowMs: Long): Boolean {
        val dt = IstTime.toLocalDateTime(nowMs)
        if (dt.hour < CATCH_UP_HOUR) return false
        val yesterday = dt.date.plus(DatePeriod(days = -1))
        if (review(yesterday.toString()) != null) return false
        if (!dayUsed(yesterday, nowMs)) return false
        reviewAndPlan(yesterday, TRIGGER_CATCH_UP)
        return true
    }

    /**
     * Phone overnight job (owner decision 2026-12-26, `NightReviewWorker`): inside the 23:30–05:00 window it reviews
     * tonight's day and drafts tomorrow; outside it, the 04:00 [catchUp]. Never twice per day: a stored review is
     * reused and the draft is one per day. Returns true when it reviewed something.
     */
    suspend fun autoTick(nowMs: Long): Boolean {
        if (!NightWindow.isInWindow(nowMs)) return catchUp(nowMs)
        val day = NightWindow.nightDay(nowMs)
        if (review(day.toString()) != null) return false
        if (!dayUsed(day, nowMs)) return false
        reviewAndPlan(day, TRIGGER_AUTO)
        return true
    }

    /** Only a day the owner actually used (a plan, or anything recorded) gets an automatic review. */
    private fun dayUsed(day: LocalDate, nowMs: Long): Boolean {
        val f = facts.read(day, nowMs)
        return !(f.blocks.isEmpty() && f.doneTaskIds.isEmpty() && f.habitsDone == 0 && f.energy.isEmpty())
    }

    private fun decode(raw: String): DayReviewedPayload? =
        runCatching { EventCodec.json.decodeFromString(DayReviewedPayload.serializer(), raw) }.getOrNull()

    companion object {
        const val CATCH_UP_HOUR = 4
        const val TRIGGER_CATCH_UP = "catch_up"
        const val TRIGGER_AUTO = "night_auto"
    }
}
