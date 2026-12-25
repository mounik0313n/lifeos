package com.vaultflow.shared.guide

import com.vaultflow.shared.brain.CapabilityPolicy
import com.vaultflow.shared.brain.EffectBuild
import com.vaultflow.shared.brain.PolicyDecision
import com.vaultflow.shared.brain.TaggedValue
import com.vaultflow.shared.brain.ToolCommandBuilder
import com.vaultflow.shared.brain.ToolRegistry
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.NudgePolicy
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Result of one guide write. [sagaId] is offered for undo (Ask → UndoSaga). */
sealed interface GuideResult {
    data class Done(val message: String, val sagaId: String? = null) : GuideResult
    data class Queued(val message: String, val runId: String, val count: Int) : GuideResult
    data class Refused(val reason: String) : GuideResult
}

data class RoutineRun(val routine: GuideRoutine, val cardId: String, val notified: Boolean, val draftIds: List<String>, val queuedRunId: String?)

/**
 * GUIDE orchestration (docs/plans/guide-agentic.md). Reads via [GuideSnapshotReader]; every WRITE is an existing
 * command through [EventStore.append]:
 * - owner taps (Move to tomorrow / Pick day / Someday / Break / pins / split) → Commands built by the SAME
 *   [ToolCommandBuilder] the brain uses, appended as `user` with a saga (undo = Ask UndoSaga);
 * - routines and the overload fix (agentic, `rule:guide.<routine>`) go through [CapabilityPolicy] like the rules
 *   engine: CREATE drafts (propose_plan) are drafts by construction; MUTATE / DELETE land in `action_queue`
 *   (48 h expiry) and change nothing until the owner approves. Nothing here auto-commits a change to a task.
 * Device-local UX state (routine cards, nudge budget rows, toggles, last-run markers) uses the existing
 * `local_rule_nudges` / `local_nudges` / `local_nudge_mutes` / `local_rule_state` tables, like [com.vaultflow.shared.rules.RulesEngine].
 */
class GuideService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val dayPlan: DayPlanService,
    private val drafts: PlanDraftService?,
    private val ports: GuidePorts = GuidePorts(),
    private val profile: DayProfile = DayProfile(),
    deviceAffinity: String = "phone",
    private val nudgePolicy: NudgePolicy = NudgePolicy(),
) : WorkLifeScoreSource {
    val reader = GuideSnapshotReader(database, dayPlan, profile, ports)
    private val builder = ToolCommandBuilder(database.vaultFlowQueries, deviceAffinity, planDrafts = drafts)
    private val q = database.vaultFlowQueries
    private val work = database.workQueries
    private val conn = database.connectorsQueries
    private val brainQ = database.brainQueries
    private val mutex = Mutex()

    // In-memory UX state (not user data).
    private val snoozedUntil = mutableMapOf<String, Long>()
    private var eveningForcedDay: String? = null

    fun snapshot(nowMs: Long = clockNowMs(), pendingApprovals: Int = pendingApprovalCount(nowMs)): GuideSnapshot {
        snoozedUntil.entries.removeAll { it.value <= nowMs }
        return reader.read(nowMs, pendingApprovals, eveningForcedDay == DayPlanService.istDay(nowMs), snoozedUntil.keys.toSet())
    }

    fun ranking(nowMs: Long = clockNowMs(), pendingApprovals: Int = pendingApprovalCount(nowMs)): GuideRanking = NextBestAction.rank(snapshot(nowMs, pendingApprovals))

    fun pendingApprovalCount(nowMs: Long): Int = q.selectPendingActions().executeAsList().count { it.expires_at > nowMs }

    override fun workLifeToday(nowMs: Long): WorkLifeScoreView {
        val s = snapshot(nowMs)
        val span = (s.shutdownMs - s.dayStartMs).coerceAtLeast(1L)
        return WorkLifeScore.compute(DayPlanService.istDay(nowMs), s.wellbeing, s.settings, (nowMs - s.dayStartMs).toDouble() / span)
    }

    fun closeDay(nowMs: Long = clockNowMs()): CloseDay {
        val s = snapshot(nowMs)
        val today = IstTime.toLocalDateTime(nowMs).date
        val blockItems = s.blocks.filter { it.kind == DayPlanService.KIND_TASK && it.status != "done" }.mapNotNull { it.itemId }.toSet()
        val leftovers = s.tasks.filter { t -> t.id in blockItems || (t.dueAtMs != null && IstTime.toLocalDateTime(t.dueAtMs).date <= today) }
            .sortedWith(compareBy<GuideTask>({ it.dueAtMs ?: Long.MAX_VALUE }, { it.id }))
        val tomorrow = today.plus(DatePeriod(days = 1))
        val candidates = s.tasks.filter { t -> t.dueAtMs == null || IstTime.toLocalDateTime(t.dueAtMs).date <= tomorrow }
        val pinned = pinnedFor(tomorrow)
        val top = if (pinned.isNotEmpty()) candidates.filter { it.id in pinned } else GuideRoutines.topFor(candidates, 3)
        val doneToday = q.selectActiveItems().executeAsList().count { it.status == DayPlanService.STATUS_DONE && IstTime.toLocalDateTime(it.updated_at).date == today }
        return CloseDay(leftovers.take(10), top.take(3), pinned, doneToday)
    }

    data class CloseDay(val leftovers: List<GuideTask>, val tomorrowTop: List<GuideTask>, val pinned: Set<String>, val doneToday: Int)

    // ---------------------------------------------------------------- owner taps (user actions, undoable)

    fun snooze(key: String, minutes: Int = 30, nowMs: Long = clockNowMs()) {
        snoozedUntil[key] = nowMs + minutes * 60_000L
    }

    suspend fun markMedTaken(doseId: String): Boolean = runCatching { ports.meds.markTaken(doseId, clockNowMs()) }.getOrDefault(false)

    fun forceEvening(nowMs: Long = clockNowMs()) {
        eveningForcedDay = DayPlanService.istDay(nowMs)
    }

    suspend fun startBreak(minutes: Int = 10): GuideResult = mutex.withLock {
        val now = clockNowMs()
        val out = eventStore.append(listOf(Command.RecordCheckin(Id.uuidv7(now), GuideSnapshotReader.KIND_BREAK, minutes, now)), Actor.USER)
        if (out.single() is AppendOutcome.Applied) GuideResult.Done("Break started: back at ${com.vaultflow.shared.ui.IstFormatter.formatTime(now + minutes * 60_000L)}") else GuideResult.Refused("not_saved")
    }

    /** Tomorrow (same time of day; 10:00 IST when the task had no due). */
    suspend fun moveToTomorrow(itemId: String): GuideResult = moveToDay(itemId, IstTime.toLocalDateTime(clockNowMs()).date.plus(DatePeriod(days = 1)))

    suspend fun moveToDay(itemId: String, day: LocalDate): GuideResult = mutex.withLock {
        val now = clockNowMs()
        val row = q.selectItemById(itemId).executeAsOneOrNull() ?: return@withLock GuideResult.Refused("not_found")
        val time = row.due_at?.let { IstTime.toLocalDateTime(it).time } ?: LocalTime(10, 0)
        val due = IstTime.toEpochMs(LocalDateTime(day, time))
        if (due <= now) return@withLock GuideResult.Refused("in_past")
        userBuild("reschedule", mapOf("id" to itemId, "due" to due.toString()), EventCodec.decodeCaps(row.caps), now, "Moved to $day")
    }

    /** Someday: clears the due date (the task stays open, out of today's and tomorrow's must-dos). */
    suspend fun someday(itemId: String): GuideResult = mutex.withLock {
        val row = q.selectItemById(itemId).executeAsOneOrNull() ?: return@withLock GuideResult.Refused("not_found")
        val before = row.due_at ?: return@withLock GuideResult.Refused("no_due")
        val saga = Id("guide:" + Id.uuidv7(clockNowMs()).value)
        val out = eventStore.append(listOf(Command.UpdateItem(Id(itemId), mapOf("dueAt" to FieldChange(JsonPrimitive(before), JsonNull)), listOf(CapSource.USER))), Actor.USER, saga)
        if (out.single() is AppendOutcome.Applied) GuideResult.Done("Moved to someday", saga.value) else GuideResult.Refused("conflict")
    }

    /** Drop = archive_item, a DELETE: always through the approval flow (Ask → approvals). */
    suspend fun drop(itemId: String): GuideResult = mutex.withLock {
        val now = clockNowMs()
        val row = q.selectItemById(itemId).executeAsOneOrNull() ?: return@withLock GuideResult.Refused("not_found")
        val runId = "guide-drop:${Id.uuidv7(now).value}"
        val r = gated("archive_item", mapOf("id" to itemId), EventCodec.decodeCaps(row.caps) + CapSource.USER, Actor.USER, runId, 1, now)
        if (r is GateOutcome.Queued) GuideResult.Queued("Drop waits for your approval (Ask)", runId, 1) else GuideResult.Refused(r.code)
    }

    /** Pins up to 3 tasks for [day] (planner userPin input). Earlier pins for that day not in [itemIds] are unpinned. */
    suspend fun pinTop(day: LocalDate, itemIds: List<String>): GuideResult = mutex.withLock {
        val now = clockNowMs()
        val at = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))
        val want = itemIds.distinct().take(3)
        val current = pinnedFor(day)
        val cmds = want.filter { it !in current }.map { Command.RecordCheckin(Id.uuidv7(now), GuideSnapshotReader.pinKind(it), 1, at) } +
            current.filter { it !in want }.map { Command.RecordCheckin(Id.uuidv7(now), GuideSnapshotReader.pinKind(it), 0, at) }
        if (cmds.isEmpty()) return@withLock GuideResult.Done("Already pinned")
        eventStore.append(cmds, Actor.USER)
        GuideResult.Done("Pinned ${want.size} for $day")
    }

    fun pinnedFor(day: LocalDate): Set<String> = GuidePins.pinnedFor(database, day)

    /** "Break into subtasks": three deterministic create_item steps through the gates (CREATE; undo = one saga). */
    suspend fun splitTask(itemId: String): GuideResult = mutex.withLock {
        val now = clockNowMs()
        val row = q.selectItemById(itemId).executeAsOneOrNull() ?: return@withLock GuideResult.Refused("not_found")
        val caps = EventCodec.decodeCaps(row.caps)
        val label = GuideText.safeLabel(row.title, caps, "task")
        val saga = Id("guide:" + Id.uuidv7(now).value)
        val runId = "guide-split:${saga.value}"
        var made = 0
        var queued = 0
        for ((i, st) in StuckPlan.subtasks(label).withIndex()) {
            val args = buildMap {
                // No due on purpose: subtasks inherit nothing that could trip the near-duplicate reuse of create_item.
                put("title", st.first); put("minutes", st.second.toString()); put("kind", "task")
            }
            when (gated("create_item", args, caps, Actor.USER, runId, i + 1, now, saga)) {
                is GateOutcome.Applied -> made++
                is GateOutcome.Queued -> queued++
                else -> Unit
            }
        }
        when {
            made > 0 -> GuideResult.Done("Added $made subtasks", saga.value)
            queued > 0 -> GuideResult.Queued("Subtasks wait for your approval", runId, queued)
            else -> GuideResult.Refused("not_created")
        }
    }

    // ---------------------------------------------------------------- overload fix (agentic, approval)

    fun overload(nowMs: Long = clockNowMs()): OverloadReport? = OverloadDetector.detect(snapshot(nowMs))

    fun fixRunId(nowMs: Long): String = "guide-fix:${DayPlanService.istDay(nowMs)}"

    fun pendingFix(nowMs: Long): Int = brainQ.selectPendingActionsForRun(fixRunId(nowMs)).executeAsList().size

    /** Queues "move N tasks to tomorrow" as approval actions (one run → "Accept all" = ApproveRun). Never commits. */
    suspend fun proposeFix(actor: Actor = Actor.USER): GuideResult = mutex.withLock { proposeFixLocked(actor, clockNowMs()) }

    private suspend fun proposeFixLocked(actor: Actor, now: Long): GuideResult {
        val report = OverloadDetector.detect(snapshot(now)) ?: return GuideResult.Refused("day_fits")
        if (report.moveToTomorrow.isEmpty()) return GuideResult.Refused("nothing_to_move")
        val runId = fixRunId(now)
        if (brainQ.selectPendingActionsForRun(runId).executeAsList().isNotEmpty()) return GuideResult.Queued("Fix already waiting", runId, pendingFix(now))
        val tomorrow = IstTime.toLocalDateTime(now).date.plus(DatePeriod(days = 1))
        var n = 0
        for (task in report.moveToTomorrow) {
            val row = q.selectItemById(task.id).executeAsOneOrNull() ?: continue
            val time = row.due_at?.let { IstTime.toLocalDateTime(it).time } ?: LocalTime(10, 0)
            val due = IstTime.toEpochMs(LocalDateTime(tomorrow, time))
            if (gated("reschedule", mapOf("id" to task.id, "due" to due.toString()), EventCodec.decodeCaps(row.caps) + CapSource.USER, actor, runId, n + 1, now) is GateOutcome.Queued) n++
        }
        return if (n > 0) GuideResult.Queued("Fix proposed: approve to move $n task" + (if (n == 1) "" else "s"), runId, n) else GuideResult.Refused("not_queued")
    }

    // ---------------------------------------------------------------- routines

    fun isQuiet(nowMs: Long): Boolean {
        val t = IstTime.toLocalDateTime(nowMs)
        val m = t.hour * 60 + t.minute
        val s = nudgePolicy.quietStartMin
        val e = nudgePolicy.quietEndMin
        return if (s <= e) m in s until e else (m >= s || m < e)
    }

    private fun lastRunDay(r: GuideRoutine): String? = conn.selectRuleState(r.ruleId).executeAsOneOrNull()?.let { DayPlanService.istDay(it.last_fired_at) }

    /** Runs every due routine once (Desk sensor loop, phone periodic worker, app start). [force] = run now regardless of window. */
    suspend fun tick(sink: NudgeSink?, nowMs: Long = clockNowMs(), force: GuideRoutine? = null): List<RoutineRun> = mutex.withLock {
        val settings = reader.settings()
        val due = if (force != null) {
            listOf(force)
        } else {
            GuideRoutines.due(nowMs, profile.dayStartMin, profile.dayEndMin, settings, ::lastRunDay, isQuiet(nowMs))
        }
        due.map { runRoutine(it, sink, nowMs) }
    }

    private suspend fun runRoutine(r: GuideRoutine, sink: NudgeSink?, now: Long): RoutineRun {
        val actor = Actor.rule(r.ruleId)
        val s = snapshot(now)
        val ranking = NextBestAction.rank(s)
        val today = IstTime.toLocalDateTime(now).date
        val draftIds = mutableListOf<String>()
        var queuedRun: String? = null
        val card = when (r) {
            GuideRoutine.MORNING -> {
                draft(today.toString(), actor, now)?.let { draftIds += it }
                val over = OverloadDetector.detect(s)
                if (over != null && over.moveToTomorrow.isNotEmpty()) (proposeFixLocked(actor, now) as? GuideResult.Queued)?.let { queuedRun = it.runId }
                GuideRoutines.morning(s, ranking, over, draftIds.isNotEmpty())
            }
            GuideRoutine.MIDDAY -> {
                if (GuideRoutines.isBehind(s)) draft(today.toString(), actor, now)?.let { draftIds += it }
                GuideRoutines.midday(s, ranking, draftIds.isNotEmpty())
            }
            GuideRoutine.SHUTDOWN -> {
                val cd = closeDay(now)
                draft(today.plus(DatePeriod(days = 1)).toString(), actor, now)?.let { draftIds += it }
                GuideRoutines.shutdown(cd.doneToday, cd.leftovers, cd.tomorrowTop, draftIds.isNotEmpty())
            }
            GuideRoutine.WEEKLY -> {
                val weekAgo = now - 7 * DAY_MS
                val done = q.selectActiveItems().executeAsList().count { it.status == DayPlanService.STATUS_DONE && it.updated_at >= weekAgo }
                val habitDays = (0 until 7).count { d -> database.goalsQueries.selectHabitIdsDoneOnDay(today.plus(DatePeriod(days = -d)).toString()).executeAsList().isNotEmpty() }
                var monday = today.plus(DatePeriod(days = 1))
                while (monday.dayOfWeek != DayOfWeek.MONDAY) monday = monday.plus(DatePeriod(days = 1))
                draft(monday.toString(), actor, now)?.let { draftIds += it }
                GuideRoutines.weekly(done, habitDays, GuideRoutines.topFor(s.tasks, 5), draftIds.isNotEmpty())
            }
        }
        val id = Id.uuidv7(now).value
        conn.insertRuleNudge(id, r.ruleId, card.title, card.body.take(MAX_CARD), now)
        val notified = sink != null && !isQuiet(now) && work.countNudgesForDay(DayPlanService.istDay(now)).executeAsOne() < nudgePolicy.maxPerDay
        if (notified) {
            work.insertNudge(id, DayPlanService.istDay(now), KIND_GUIDE, "guide:${r.id}", null, now)
            sink.post(RuleNudge(id, r.ruleId, card.title, card.body.take(MAX_NOTIFICATION)))
        }
        val st = conn.selectRuleState(r.ruleId).executeAsOneOrNull()
        conn.upsertRuleState(r.ruleId, now, (st?.fires ?: 0L) + 1)
        return RoutineRun(r, id, notified, draftIds, queuedRun)
    }

    /** propose_plan through the gates (CREATE → a DRAFT row; accepting it is the owner's tap in Plan). */
    private suspend fun draft(day: String, actor: Actor, now: Long): String? {
        if (drafts == null) return null
        val runId = "guide-draft:$day:${Id.uuidv7(now).value}"
        return when (val o = gated("propose_plan", mapOf("day" to day, "scope" to "day"), listOf(CapSource.USER), actor, runId, 1, now)) {
            is GateOutcome.Applied -> o.eventIds.firstOrNull()?.let { drafts.openDrafts(now).lastOrNull { d -> d.day == day }?.id }
            else -> null
        }
    }

    fun routineCards(nowMs: Long = clockNowMs()): List<RoutineCardRow> {
        val midnight = IstTime.toEpochMs(LocalDateTime(IstTime.toLocalDateTime(nowMs).date, LocalTime(0, 0)))
        return conn.selectOpenRuleNudgesSince(midnight).executeAsList().filter { it.rule_id.startsWith("guide.") }
            .map { RoutineCardRow(it.id, it.rule_id.removePrefix("guide."), it.title, it.body) }
    }

    data class RoutineCardRow(val id: String, val routine: String, val title: String, val body: String)

    fun dismissCard(id: String, nowMs: Long = clockNowMs()) = conn.dismissRuleNudge(nowMs, id)

    fun setRoutineEnabled(r: GuideRoutine, enabled: Boolean, nowMs: Long = clockNowMs()) =
        if (enabled) work.unmuteNudgeKey(GuideSettingsKeys.routineOff(r)) else work.muteNudgeKey(GuideSettingsKeys.routineOff(r), nowMs)

    fun setProtectEvening(enabled: Boolean, nowMs: Long = clockNowMs()) =
        if (enabled) work.unmuteNudgeKey(GuideSettingsKeys.PROTECT_EVENING_OFF) else work.muteNudgeKey(GuideSettingsKeys.PROTECT_EVENING_OFF, nowMs)

    // ---------------------------------------------------------------- gates

    sealed interface GateOutcome {
        val code: String
        data class Applied(val eventIds: List<String>) : GateOutcome { override val code = "applied" }
        data class Queued(val actionId: String) : GateOutcome { override val code = "queued" }
        data class Denied(override val code: String) : GateOutcome
        data class Invalid(override val code: String) : GateOutcome
    }

    /** Same gate order as the rules engine / Interpreter: build (schema + semantics) → capability policy → append | queue | reject. */
    private suspend fun gated(tool: String, args: Map<String, String>, caps: List<CapSource>, actor: Actor, runId: String, step: Int, now: Long, saga: Id? = null): GateOutcome {
        val spec = ToolRegistry.TOOLS[tool] ?: return GateOutcome.Invalid("unknown_tool")
        val merged = caps.distinct().sorted().ifEmpty { listOf(CapSource.USER) }
        val tagged = args.mapValues { (k, v) -> TaggedValue(v, if (k == "id" || k == "title") merged.toSet() else setOf(CapSource.USER)) }
        val build = builder.build(tool, args, merged, now, untrustedArgs = if (merged.any { !it.isUser }) setOf("title") else emptySet())
        if (build !is EffectBuild.Ready) return GateOutcome.Invalid((build as? EffectBuild.Invalid)?.code ?: "invalid")
        return when (val d = CapabilityPolicy.evaluate(spec, tagged)) {
            PolicyDecision.Allow -> {
                val outs = eventStore.append(build.commands, actor, saga)
                GateOutcome.Applied(outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id?.value })
            }
            is PolicyDecision.Ask -> {
                val aid = Id.uuidv7(now)
                eventStore.append(
                    listOf(
                        Command.QueueAction(
                            aid, runId, "guide:$step", tool, EventCodec.json.encodeToString(args),
                            build.describe.ifBlank { tool }, if (merged.any { !it.isUser }) "MEDIUM" else "LOW", now + APPROVAL_EXPIRY_MS, merged,
                        ),
                    ),
                    actor,
                )
                GateOutcome.Queued(aid.value)
            }
            is PolicyDecision.Deny -> {
                eventStore.append(listOf(Command.RecordActionRejected(Id.uuidv7(now), "$tool: ${d.reason}", merged)), actor)
                GateOutcome.Denied("denied")
            }
        }
    }

    /** Owner tap: the builder's commands appended directly as `user` in one saga (undo via UndoSaga). */
    private suspend fun userBuild(tool: String, args: Map<String, String>, caps: List<CapSource>, now: Long, ok: String): GuideResult {
        val build = builder.build(tool, args, caps.ifEmpty { listOf(CapSource.USER) }, now)
        if (build !is EffectBuild.Ready) return GuideResult.Refused((build as? EffectBuild.Invalid)?.code ?: "invalid")
        val saga = Id("guide:" + Id.uuidv7(now).value)
        val outs = eventStore.append(build.commands, Actor.USER, saga)
        return if (outs.all { it is AppendOutcome.Applied }) GuideResult.Done(ok, saga.value) else GuideResult.Refused("conflict")
    }

    companion object {
        const val STATUS_PENDING = "needs_approval"
        const val KIND_GUIDE = "guide"
        const val APPROVAL_EXPIRY_MS = 48L * 3_600_000L
        const val DAY_MS = 86_400_000L
        const val MAX_CARD = 600
        const val MAX_NOTIFICATION = 120
    }
}

/** Planner pins (userPin) as `checkin.recorded` events: kind `pin:<itemId>`, at = IST midnight of the day, latest wins. */
object GuidePins {
    fun pinnedFor(database: VaultFlowDatabase, day: LocalDate): Set<String> {
        val at = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))
        return database.vaultFlowQueries.selectAllCheckins().executeAsList()
            .filter { it.kind.startsWith(GuideSnapshotReader.PIN_PREFIX) && it.at == at }
            .groupBy { it.kind.removePrefix(GuideSnapshotReader.PIN_PREFIX) }
            .mapNotNull { (id, rows) -> id.takeIf { rows.maxBy { it.id }.value_ == 1L } }
            .toSet()
    }
}
