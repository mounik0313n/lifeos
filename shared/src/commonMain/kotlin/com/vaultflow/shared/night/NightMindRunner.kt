package com.vaultflow.shared.night

import com.vaultflow.shared.brain.Reader
import com.vaultflow.shared.brain.UnconfiguredReader
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.jobs.ClaimedJob
import com.vaultflow.shared.jobs.JobDep
import com.vaultflow.shared.jobs.JobOutcome
import com.vaultflow.shared.jobs.JobRunner
import com.vaultflow.shared.jobs.JobSpec
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.memory.ConsolidationReport
import com.vaultflow.shared.memory.MemoryConsolidator
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/** The night DAG (ARCHITECTURE §11), in display order. */
object NightSteps {
    const val INGEST = "A1-ingest"
    const val PHONE_SYNC = "A2-phone-sync"
    const val WORK_TIMELINE = "A3-work-timeline"
    const val STATS = "B-stats"
    const val EMBED = "C-embed"
    const val MEMORY = "D-memory"
    /** Day review (night-day-review): the deterministic DayReviewEngine over the night's day. */
    const val REVIEW = "E0-day-review"
    const val ANTICIPATE = "E-anticipate"
    const val JUDGE = "F-judge"
    const val RETRAIN = "G-reflex-retrain"
    const val EVAL_GATES = "H-eval-gates"
    const val BACKUP = "I-backup"
    const val MORNING_PACK = "J-morning-pack"
    const val REPORT = "K-night-report"

    // Plain step names (screens audit 2026-12-26); shown on the Night screen.
    val LABELS: Map<String, String> = linkedMapOf(
        INGEST to "Gather today's data",
        PHONE_SYNC to "Sync with phone",
        WORK_TIMELINE to "Close today's work log",
        STATS to "Daily numbers",
        EMBED to "Index new items for search",
        MEMORY to "Sum up the day",
        REVIEW to "Review the day",
        ANTICIPATE to "Draft tomorrow's plan",
        JUDGE to "Review yesterday's answers",
        RETRAIN to "Improve quick sorting",
        EVAL_GATES to "Safety checks",
        BACKUP to "Backup and restore test",
        MORNING_PACK to "Morning briefing",
        REPORT to "Night report",
    )

    fun specs(input: String): List<JobSpec> {
        fun s(kind: String, vararg deps: JobDep, max: Int = 3) = JobSpec(kind, input, deps.toList(), maxAttempts = max)
        fun soft(k: String) = JobDep(k, soft = true)
        return listOf(
            s(INGEST),
            s(PHONE_SYNC, max = 1),
            s(WORK_TIMELINE),
            s(STATS, JobDep(INGEST), soft(WORK_TIMELINE)),
            s(EMBED, soft(INGEST), soft(PHONE_SYNC)),
            s(MEMORY, JobDep(INGEST), soft(PHONE_SYNC)),
            s(REVIEW, soft(INGEST), soft(PHONE_SYNC), soft(WORK_TIMELINE), soft(STATS)),
            s(ANTICIPATE, soft(STATS), soft(MEMORY), soft(REVIEW)),
            s(JUDGE, soft(MEMORY), max = 1),
            s(RETRAIN, soft(EMBED)),
            s(EVAL_GATES, soft(JUDGE), soft(RETRAIN), max = 1),
            s(BACKUP, soft(STATS), soft(EMBED), soft(MEMORY), soft(ANTICIPATE), soft(RETRAIN), soft(EVAL_GATES), max = 2),
            s(MORNING_PACK, soft(STATS), soft(MEMORY), soft(REVIEW), soft(ANTICIPATE), soft(BACKUP)),
            s(REPORT, soft(MORNING_PACK), soft(BACKUP), soft(EVAL_GATES)),
        )
    }
}

data class NightStepView(
    val kind: String,
    val label: String,
    val status: String,
    val summary: String,
    val ms: Long?,
    val attempts: Int,
    val error: String?,
)

data class NightRunView(
    val id: String,
    val day: String,
    val trigger: String,
    val status: String,
    val startedAt: Long,
    val finishedAt: Long?,
    val steps: List<NightStepView>,
)

sealed interface GoodnightResult {
    data class Ran(val run: NightRunView) : GoodnightResult
    data class AlreadyRan(val run: NightRunView) : GoodnightResult
}

@Serializable
private data class NightReport(val status: String, val counts: Map<String, Int>, val failed: List<String>)

/**
 * Runs the night DAG as `local_jobs` through [JobRunner]. Every step is deterministic code; the LLM is used
 * only by the quarantined Reader inside step D and by the planner eval suites inside step H (Slice 9c).
 * Unwired pieces, or a brain that is down, report `unavailable` with a reason — never "done".
 */
class NightMindRunner(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val reader: Reader,
    private val wiring: NightWiring,
    node: String,
    private val clockNowMs: () -> Long,
    val jobRunner: JobRunner = JobRunner(database, node, clockNowMs),
    private val idleSleep: suspend (Long) -> Unit = { delay(it) },
    /** Day review + next-day draft (night-day-review). Null = step "Review the day" is unavailable. */
    private val dayReview: DayReviewService? = null,
) {
    private val n = database.nightQueries
    private val mutex = Mutex()
    private val packs = MorningPackBuilder(database)
    private val previews = PlanPreviewBuilder(database)

    /** "Goodnight" / night-window trigger. Same day twice is a no-op unless [force] ("Run again"). */
    suspend fun goodnight(trigger: String, force: Boolean = false): GoodnightResult = mutex.withLock {
        val now = clockNowMs()
        val day = NightWindow.nightDay(now)
        val runs = n.selectNightRunsForDay(day.toString()).executeAsList()
        val last = runs.lastOrNull()
        if (last != null && !force && last.finished_at != null) return@withLock GoodnightResult.AlreadyRan(view(last.id)!!)
        val dagId = if (last != null && (force && last.finished_at != null)) "night:$day/r${runs.size}" else last?.id ?: "night:$day"
        n.insertNightRunIfAbsent(dagId, day.toString(), trigger, now)
        n.reopenNightRun(dagId)
        jobRunner.enqueueDag(dagId, day.toString(), NightSteps.specs(dagId))
        drain(dagId, day)
        GoodnightResult.Ran(view(dagId)!!)
    }

    /** Crash-resume: every run without `finished_at` continues where it stopped (expired leases are reclaimed). */
    suspend fun resumeUnfinished(): List<String> = mutex.withLock {
        val ids = n.selectUnfinishedNightRuns().executeAsList()
        for (r in ids) {
            jobRunner.enqueueDag(r.id, r.day, NightSteps.specs(r.id)) // idempotent; restores missing rows only
            drain(r.id, LocalDate.parse(r.day))
        }
        ids.map { it.id }
    }

    fun latest(): NightRunView? = n.selectLatestNightRun().executeAsOneOrNull()?.let { view(it.id) }

    fun view(runId: String): NightRunView? {
        val r = n.selectNightRunById(runId).executeAsOneOrNull() ?: return null
        val jobs = jobRunner.jobs(runId).associateBy { it.kind }
        val steps = NightSteps.LABELS.map { (kind, label) ->
            val j = jobs[kind]
            val rep = j?.result?.let { decodeReport(it) }
            NightStepView(kind, label, j?.status ?: "missing", rep?.summary ?: "", rep?.ms, j?.attempts?.toInt() ?: 0, j?.err)
        }
        return NightRunView(r.id, r.day, r.trigger, r.status, r.started_at, r.finished_at, steps)
    }

    private suspend fun drain(dagId: String, day: LocalDate) {
        jobRunner.runDag(dagId, idleSleep) { job -> runStep(job, day) }
        val jobs = jobRunner.jobs(dagId)
        if (!jobs.all { it.status in JobStatus.TERMINAL }) return // still leased elsewhere / waiting: stays unfinished
        val failed = jobs.filter { it.status == JobStatus.FAILED || it.status == JobStatus.SKIPPED }.map { it.kind }
        val status = if (failed.isEmpty()) "ok" else if (failed.size == jobs.size) "failed" else "partial"
        val report = NightReport(status, jobs.groupingBy { it.status }.eachCount(), failed)
        n.finishNightRun(clockNowMs(), status, EventCodec.json.encodeToString(NightReport.serializer(), report), dagId)
    }

    private suspend fun runStep(job: ClaimedJob, day: LocalDate): JobOutcome {
        val mark = TimeSource.Monotonic.markNow()
        val results = jobRunner.jobs(job.dagId).filter { it.status in JobStatus.TERMINAL && it.result != null }
            .associate { it.kind to decodeReport(it.result!!) }
        val outcome = withLockRetry { step(job.kind, day, NightContext(day.toString(), job.dagId, results)) }
        val ms = mark.elapsedNow().inWholeMilliseconds
        fun enc(summary: String, data: JsonObject = JsonObject(emptyMap())) =
            EventCodec.json.encodeToString(StepReport.serializer(), StepReport(summary, ms, data))
        return when (outcome) {
            is StepOutcome.Done -> JobOutcome.Done(enc(outcome.summary, outcome.data))
            is StepOutcome.Unavailable -> JobOutcome.Unavailable(enc(outcome.reason))
            is StepOutcome.NotImplemented -> JobOutcome.NotImplemented(enc(outcome.reason))
        }
    }

    /**
     * SQLite reports SQLITE_BUSY at once (no busy wait) when two deferred transactions on different
     * connections both try to upgrade to a write lock, e.g. a night step's event append racing the
     * runtime's background Reflex/indexing writes. That is transient: retry the step in place a few
     * times before letting the job fail into the queue's backoff. Every step is idempotent (deterministic
     * ids, LWW events), so a retry after partial progress is safe. Other errors propagate unchanged.
     */
    private suspend fun <T> withLockRetry(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val busy = msg.contains("SQLITE_BUSY") || msg.contains("database is locked")
                if (!busy || attempt >= LOCK_RETRIES) throw e
                attempt++
                delay(LOCK_RETRY_BASE_MS * attempt)
            }
        }
    }

    /**
     * Step A2 (Slice 7b): sync with every dialable paired peer at night start. A phone has no listener (it
     * dials Desk), so Desk<->phone night sync still needs the phone side (next mobile slice). An
     * unreachable peer is `unavailable` (the night continues on local data), never "done".
     */
    private suspend fun nightSync(): StepOutcome {
        val sync = wiring.syncNow ?: return StepOutcome.Unavailable("sync not wired on this device")
        val r = sync("night_start")
        return when {
            r.note == "sync_disabled" -> StepOutcome.Unavailable("LAN sync is off on this device")
            r.note != null -> StepOutcome.Unavailable("no dialable paired peer (${r.note}); a phone dials Desk itself")
            !r.ok -> StepOutcome.Unavailable("peer unreachable: " + r.sessions.filter { !it.ok }.joinToString { "${it.peer}: ${it.error}" }.take(200))
            else -> StepOutcome.Done(
                "${r.sessions.size} peer(s): sent ${r.sessions.sumOf { it.sent }}, received ${r.sessions.sumOf { it.received }}",
                buildJsonObject {
                    put("peers", r.sessions.size)
                    put("sent", r.sessions.sumOf { it.sent })
                    put("received", r.sessions.sumOf { it.received })
                    put("held", r.sessions.sumOf { it.heldByUs })
                },
            )
        }
    }

    /**
     * Step F (Slice 9c): the structural Judge over the night day's agent runs (no LLM, no content) →
     * at most one few-shot candidate (always needs an owner approval card) + Reflex threshold nudges.
     */
    private suspend fun nightJudge(day: LocalDate): StepOutcome {
        val su = wiring.selfUpdate ?: return StepOutcome.Unavailable("self-update brain not wired on this device")
        val r = su.judge(NightWindow.istDayStartMs(day)) ?: return StepOutcome.Unavailable("self-update brain not ready")
        return StepOutcome.Done(
            "judged ${r.judged} run(s) (${r.rejectedRuns} rejected, ${r.undoneRuns} undone); few-shot ${r.fewShot}; " +
                "${r.reflexNudges} Reflex nudge(s); ${r.candidates.size} candidate(s)",
            EventCodec.json.encodeToJsonElement(NightJudgeResult.serializer(), r) as JsonObject,
        )
    }

    /**
     * Step H (Slice 9c): eval gates for every pending candidate, then shadow → canary → promote / rollback.
     * Planner (prompt / few-shot) gates need the LLM: the brain session is acquired only when such a
     * candidate is pending. If the LLM is down those candidates are HELD (kept as candidates, never
     * rejected) and the step is `unavailable` with the reason; Reflex gates and stage moves still run.
     */
    private suspend fun nightEvalGates(): StepOutcome {
        val su = wiring.selfUpdate ?: return StepOutcome.Unavailable("self-update brain not wired on this device")
        val pending = su.pendingGates() ?: return StepOutcome.Unavailable("self-update brain not ready")
        val session = wiring.brainSession
        val useSession = pending.needLlm > 0 && session != null
        val llm = when {
            pending.needLlm == 0 -> false
            session != null -> runCatching { session.acquire() }.getOrDefault(false)
            else -> reader !is UnconfiguredReader
        }
        try {
            val r = su.evalGates(clockNowMs(), llm) ?: return StepOutcome.Unavailable("self-update brain not ready")
            val summary = "gated ${r.gated} candidate(s): ${r.passed} passed, ${r.blocked} blocked; ${r.stageChanges.size} stage change(s)"
            if (r.heldNoLlm > 0) {
                return StepOutcome.Unavailable("brain unavailable: ${r.heldNoLlm} planner candidate(s) held for gates (not rejected); $summary")
            }
            return StepOutcome.Done(summary, EventCodec.json.encodeToJsonElement(NightGatesResult.serializer(), r) as JsonObject)
        } finally {
            if (useSession) runCatching { session.release() }
        }
    }

    private suspend fun step(kind: String, day: LocalDate, ctx: NightContext): StepOutcome = when (kind) {
        NightSteps.INGEST -> {
            val recs = ActivityIngest.records(database, day)
            val byKind = recs.groupingBy { it.kind }.eachCount()
            StepOutcome.Done(
                "${recs.size} activities on $day",
                buildJsonObject {
                    put("activities", recs.size)
                    put("untrusted", recs.count { r -> r.caps.any { it != "USER" } })
                    put("byKind", EventCodec.json.encodeToJsonElement(byKind))
                },
            )
        }
        NightSteps.PHONE_SYNC -> nightSync()
        NightSteps.WORK_TIMELINE -> WorkDaySummary.summarize(database, day, clockNowMs())
        NightSteps.STATS -> NightStats.compute(
            database, day, ActivityIngest.records(database, day), NightStats.workMinutesOf(ctx.results[NightSteps.WORK_TIMELINE]),
        )
        NightSteps.EMBED -> {
            val res = wiring.embedder.embedPending(MAX_EMBED)
            when {
                res == null -> StepOutcome.Unavailable("no embedder configured on this device")
                res.notReady -> StepOutcome.Unavailable("embedder not ready (${res.failure}); ${res.pending} item(s) pending")
                // A real indexing failure fails the job (retried with backoff), never "done".
                res.failure != null -> error("embed failed: ${res.failure}")
                else -> StepOutcome.Done(
                    "embedded ${res.embedded} item(s), ${res.pending} pending",
                    buildJsonObject { put("embedded", res.embedded); put("pending", res.pending) },
                )
            }
        }
        NightSteps.MEMORY -> {
            val session = wiring.brainSession
            val llm = if (session != null) runCatching { session.acquire() }.getOrDefault(false) else reader !is UnconfiguredReader
            try {
                val rep = MemoryConsolidator(database, eventStore, reader, clockNowMs).consolidate(
                    day.toString(), ActivityIngest.records(database, day), llmUsable = llm && reader !is UnconfiguredReader,
                )
                StepOutcome.Done(memorySummary(rep), EventCodec.json.encodeToJsonElement(ConsolidationReport.serializer(), rep) as JsonObject)
            } finally {
                if (session != null) runCatching { session.release() }
            }
        }
        NightSteps.REVIEW -> {
            val svc = dayReview
            if (svc == null) {
                StepOutcome.Unavailable("day review not wired on this device")
            } else {
                val (rev, appended) = svc.reviewDay(day, runTrigger(ctx), force = isRerun(ctx))
                StepOutcome.Done(
                    "tasks ${rev.tasksDone}/${rev.tasksPlanned}" + (rev.completionPct?.let { " ($it%)" } ?: "") +
                        ", ${rev.carried.size} carried, habits ${rev.habitsDone}/${rev.habitsDue}, focus ${rev.focusMin} min" +
                        (rev.capacityNext?.let { "; plan $it tomorrow" } ?: "") + if (appended) "" else " (kept earlier review)",
                    buildJsonObject {
                        put("tasksPlanned", rev.tasksPlanned)
                        put("tasksDone", rev.tasksDone)
                        rev.completionPct?.let { put("completionPct", it) }
                        put("carried", rev.carried.size)
                        rev.capacityNext?.let { put("capacityNext", it) }
                    },
                )
            }
        }
        NightSteps.ANTICIPATE -> {
            // Day review: the REAL draft for tomorrow (carry-overs first, learned capacity), Accept / Reject in the UI.
            val draft = dayReview?.let { svc ->
                svc.review(day.toString())?.let { svc.draftNextDay(it, force = isRerun(ctx)) }
            }
            val p = previews.preview(day.plus(DatePeriod(days = 1)))
            val draftText = when (draft) {
                is NightDraftOutcome.Proposed -> "draft ${draft.tasks} task(s), ${draft.blocks} block(s) for ${draft.day}" +
                    if (draft.capacityOut > 0) ", ${draft.capacityOut} left for later" else ""
                is NightDraftOutcome.Skipped -> "no new draft (${draft.reason})"
                null -> "preview ${p.blocks.size} block(s) for ${p.day}, ${p.notTodayCount} not today (not committed)"
            }
            StepOutcome.Done(
                draftText,
                buildJsonObject {
                    put("preview", EventCodec.json.encodeToJsonElement(PlanPreview.serializer(), p))
                    if (draft is NightDraftOutcome.Proposed) put("draftId", draft.draftId)
                },
            )
        }
        NightSteps.JUDGE -> nightJudge(day)
        NightSteps.RETRAIN -> when (val s = wiring.reflexTrainer.trainAll()) {
            null -> StepOutcome.Unavailable("Reflex trainer not configured on this device")
            else -> StepOutcome.Done(s)
        }
        NightSteps.EVAL_GATES -> nightEvalGates()
        NightSteps.BACKUP -> {
            val b = wiring.backup
            if (b == null) {
                StepOutcome.Unavailable("backup not available on this device")
            } else {
                val now = clockNowMs()
                val info = b.backup(day.toString(), now)
                val lastDrill = n.selectLatestDrillAt().executeAsOne().last_at
                val drill = if (lastDrill == null || now - lastDrill >= DRILL_EVERY_MS) b.restoreDrill(info.id, now) else null
                if (drill != null && !drill.ok) error("restore drill failed: ${drill.detail}")
                StepOutcome.Done(
                    "backup ${info.size} bytes" + (drill?.let { "; restore drill OK (${it.tablesCompared} tables, ${it.nodesCompared} chain heads)" } ?: "; drill not due"),
                    buildJsonObject {
                        put("backupId", info.id)
                        put("size", info.size)
                        put("drill", drill?.ok?.toString() ?: "not_due")
                    },
                )
            }
        }
        NightSteps.MORNING_PACK -> {
            val preview = ctx.results[NightSteps.ANTICIPATE]?.data?.get("preview")?.let {
                runCatching { EventCodec.json.decodeFromJsonElement(PlanPreview.serializer(), it) }.getOrNull()
            }
            val packDay = day.plus(DatePeriod(days = 1))
            val entries = packs.build(packDay, MorningPackKind.FULL, clockNowMs(), ctx.results[NightSteps.STATS], preview)
            StepOutcome.Done(
                "pack for $packDay: ${entries.size} entries",
                buildJsonObject {
                    put("entries", entries.size)
                    put("byKind", EventCodec.json.encodeToJsonElement(entries.groupingBy { it.kind }.eachCount()))
                },
            )
        }
        NightSteps.REPORT -> {
            val jobs = jobRunner.jobs(ctx.dagId)
            val bad = jobs.filter { it.status == JobStatus.FAILED || it.status == JobStatus.SKIPPED }.map { it.kind }
            val now = clockNowMs()
            val metric = EventCodec.json.encodeToString(
                NightReport.serializer(),
                NightReport(if (bad.isEmpty()) "ok" else "partial", jobs.groupingBy { it.status }.eachCount(), bad),
            )
            n.upsertHealth(COMPONENT, if (bad.isEmpty()) now else n.selectHealth(COMPONENT).executeAsOneOrNull()?.last_ok, if (bad.isEmpty()) null else "failed:" + bad.joinToString(","), metric, now)
            StepOutcome.Done(if (bad.isEmpty()) "all steps terminal, none failed" else "failed/skipped: ${bad.joinToString()}")
        }
        else -> error("unknown night step $kind")
    }

    /** "Run again" runs use a `/r<N>` dag id (see [goodnight]). */
    private fun isRerun(ctx: NightContext): Boolean = ctx.dagId.contains("/r")

    private fun runTrigger(ctx: NightContext): String = n.selectNightRunById(ctx.dagId).executeAsOneOrNull()?.trigger ?: TRIGGER_WINDOW

    private fun memorySummary(r: ConsolidationReport): String = buildString {
        append("${r.recorded} episode(s) (${r.readerSummaries} LLM, ${r.deterministicSummaries} deterministic")
        if (r.readerFailures > 0) append(", LLM failed")
        if (!r.llmUsable) append(", LLM offline")
        append("); facts +${r.factsAsserted} reinforced ${r.factsReinforced} superseded ${r.factsSuperseded} alt ${r.factsAlt}")
        if (r.archivedDecay + r.archivedGovernance > 0) append("; archived ${r.archivedDecay} decay ${r.archivedGovernance} governance")
    }

    companion object {
        const val COMPONENT = "night_mind"
        const val MAX_EMBED = 500
        const val LOCK_RETRIES = 5
        const val LOCK_RETRY_BASE_MS = 300L
        const val DRILL_EVERY_MS = 7 * 24 * 3_600_000L
        const val TRIGGER_GOODNIGHT = "goodnight"
        const val TRIGGER_WINDOW = "window"
        const val TRIGGER_SELFTEST = "selftest"

        fun decodeReport(raw: String): StepReport =
            runCatching { EventCodec.json.decodeFromString(StepReport.serializer(), raw) }.getOrDefault(StepReport(raw.take(200)))
    }
}
