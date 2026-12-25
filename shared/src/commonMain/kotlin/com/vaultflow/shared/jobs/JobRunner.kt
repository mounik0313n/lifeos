package com.vaultflow.shared.jobs

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Local_jobs
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

/** Job statuses in `local_jobs.status`. */
object JobStatus {
    const val PENDING = "pending" // waiting for deps
    const val READY = "ready"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"

    /** Terminal: the component this step needs is not installed / not wired (honest no-op). */
    const val UNAVAILABLE = "unavailable"

    /** Terminal: DAG slot owned by a later slice (e.g. 9c judge / eval gates). Never reported as done. */
    const val NOT_IMPLEMENTED = "not_implemented"

    /** Terminal: a hard dependency failed, so this job never ran. */
    const val SKIPPED = "skipped"

    /** Terminal states that satisfy a HARD dependency. */
    val SATISFYING: Set<String> = setOf(DONE, UNAVAILABLE, NOT_IMPLEMENTED)
    val TERMINAL: Set<String> = SATISFYING + setOf(FAILED, SKIPPED)
}

/** A dependency on another job of the same DAG. Soft deps only order (any terminal state unlocks). */
data class JobDep(val kind: String, val soft: Boolean = false)

data class JobSpec(
    val kind: String,
    val input: String,
    val deps: List<JobDep> = emptyList(),
    val maxAttempts: Int = 3,
    val nodeAffinity: String? = null,
    val budget: String? = null,
)

data class ClaimedJob(
    val id: String,
    val dagId: String,
    val kind: String,
    val input: String,
    val attempts: Int,
    val leaseUntil: Long,
)

/** What a job handler returns. Throwing an [Exception] = failure (retry with backoff). */
sealed interface JobOutcome {
    data class Done(val result: String) : JobOutcome
    data class Unavailable(val result: String) : JobOutcome
    data class NotImplemented(val result: String) : JobOutcome
}

sealed interface FailResult {
    data class Retrying(val attempts: Int, val nextAt: Long) : FailResult
    data class Failed(val attempts: Int) : FailResult
    data object LostLease : FailResult
}

/**
 * Device-local job queue over `local_jobs` (ARCHITECTURE §11 "Job queue logic"). Not event-sourced.
 * - claim: one atomic `UPDATE … WHERE (lease_until IS NULL OR lease_until < now)`; an expired lease of a
 *   crashed worker is reclaimed by the next claim. Every claim counts as one attempt.
 * - heartbeat every `lease / 3` while a handler runs ([runDag]).
 * - complete → terminal status + result, then dependents whose deps are all satisfied become `ready`.
 * - fail → `attempts < max_attempts`: back to `ready` with exponential backoff (`lease_until` = not before);
 *   else `failed` + a `local_warnings` incident; hard dependents become `skipped`.
 * - `idem_key = sha256(day | kind | input)` (UNIQUE): re-enqueueing the same DAG is a no-op.
 * All times come from [clockNowMs] (fake clock in tests).
 */
class JobRunner(
    private val database: VaultFlowDatabase,
    private val node: String,
    private val clockNowMs: () -> Long,
    val leaseMs: Long = DEFAULT_LEASE_MS,
    private val backoffBaseMs: Long = DEFAULT_BACKOFF_BASE_MS,
    private val backoffMaxMs: Long = DEFAULT_BACKOFF_MAX_MS,
    private val heartbeatDelay: suspend (Long) -> Unit = { delay(it) },
) {
    private val q = database.nightQueries
    private val warnings = database.vaultFlowQueries

    /** Inserts the DAG's jobs (idempotent). Returns how many jobs were newly inserted. */
    fun enqueueDag(dagId: String, day: String, specs: List<JobSpec>): Int {
        val idByKind = specs.mapIndexed { i, s -> s.kind to jobId(dagId, i, s.kind) }.toMap()
        var inserted = 0
        database.transaction {
            specs.forEachIndexed { i, s ->
                val deps = s.deps.map { d ->
                    val depId = requireNotNull(idByKind[d.kind]) { "unknown dep ${d.kind} for ${s.kind}" }
                    if (d.soft) SOFT_PREFIX + depId else depId
                }
                val before = q.selectJobById(jobId(dagId, i, s.kind)).executeAsOneOrNull()
                q.insertJobIfAbsent(
                    id = jobId(dagId, i, s.kind),
                    dag_id = dagId,
                    kind = s.kind,
                    input = s.input,
                    deps = EventCodec.json.encodeToString(deps),
                    node_affinity = s.nodeAffinity,
                    status = if (deps.isEmpty()) JobStatus.READY else JobStatus.PENDING,
                    max_attempts = s.maxAttempts.toLong(),
                    budget = s.budget,
                    idem_key = idemKey(day, s.kind, s.input),
                )
                if (before == null && q.selectJobById(jobId(dagId, i, s.kind)).executeAsOneOrNull() != null) inserted++
            }
            unlockInTx(dagId)
        }
        return inserted
    }

    /** Atomically leases the next claimable job of [dagId] for this node, or null. */
    fun claim(dagId: String): ClaimedJob? {
        var claimed: ClaimedJob? = null
        database.transaction {
            val now = clockNowMs()
            sweepExhaustedInTx(dagId, now)
            val id = q.selectClaimCandidate(dagId, node, now).executeAsOneOrNull() ?: return@transaction
            val leaseUntil = now + leaseMs
            val rows = q.claimJob(node, leaseUntil, id, now).value
            if (rows != 1L) return@transaction
            val j = q.selectJobById(id).executeAsOne()
            claimed = ClaimedJob(j.id, dagId, j.kind, j.input, j.attempts.toInt(), leaseUntil)
        }
        return claimed
    }

    /** Extends the lease. False if the lease was lost (another node reclaimed it). */
    fun heartbeat(job: ClaimedJob): Boolean =
        q.heartbeatJob(clockNowMs() + leaseMs, job.id, node).value == 1L

    /** Records a terminal outcome. False if this node no longer holds the lease (result discarded). */
    fun complete(job: ClaimedJob, outcome: JobOutcome): Boolean {
        val (status, result) = when (outcome) {
            is JobOutcome.Done -> JobStatus.DONE to outcome.result
            is JobOutcome.Unavailable -> JobStatus.UNAVAILABLE to outcome.result
            is JobOutcome.NotImplemented -> JobStatus.NOT_IMPLEMENTED to outcome.result
        }
        var ok = false
        database.transaction {
            ok = q.finishJob(status, result, job.id, node).value == 1L
            if (ok) unlockInTx(job.dagId)
        }
        return ok
    }

    fun fail(job: ClaimedJob, err: String): FailResult {
        var out: FailResult = FailResult.LostLease
        database.transaction {
            val now = clockNowMs()
            val j = q.selectJobById(job.id).executeAsOneOrNull() ?: return@transaction
            if (j.lease_owner != node || j.status != JobStatus.RUNNING) return@transaction
            val code = err.take(MAX_ERR_CHARS)
            out = if (j.attempts < j.max_attempts) {
                val nextAt = now + backoffMs(j.attempts.toInt())
                q.retryJob(code, nextAt, j.id, node)
                FailResult.Retrying(j.attempts.toInt(), nextAt)
            } else {
                q.failJob(code, j.id, node)
                incidentInTx(j, code, now)
                unlockInTx(job.dagId)
                FailResult.Failed(j.attempts.toInt())
            }
        }
        return out
    }

    fun jobs(dagId: String): List<Local_jobs> = q.selectJobsForDag(dagId).executeAsList()

    fun isFinished(dagId: String): Boolean = jobs(dagId).all { it.status in JobStatus.TERMINAL }

    /** Earliest time a currently blocked (backoff / leased) job may become claimable. */
    fun nextWakeAt(dagId: String): Long? = q.selectNextLeaseExpiry(dagId).executeAsOne().next_at

    /**
     * Drains [dagId]: claim → [handler] (heartbeat every lease/3) → complete / fail, until every job is
     * terminal. When only backoff / foreign-leased jobs remain, waits via [idleSleep] until the next one
     * may be claimed (at most [maxIdleWaits] times). A thrown [Error] (crash) propagates and leaves the
     * job leased; a later runner reclaims it once the lease expires.
     */
    suspend fun runDag(
        dagId: String,
        idleSleep: suspend (Long) -> Unit = { delay(it) },
        maxIdleWaits: Int = 20,
        handler: suspend (ClaimedJob) -> JobOutcome,
    ) {
        var idleWaits = 0
        while (true) {
            val job = claim(dagId)
            if (job == null) {
                if (isFinished(dagId)) return
                val next = nextWakeAt(dagId) ?: return // nothing claimable and nothing will become so
                if (idleWaits++ >= maxIdleWaits) return
                idleSleep(maxOf(1L, next - clockNowMs() + 1L))
                continue
            }
            idleWaits = 0
            val outcome: Result<JobOutcome> = coroutineScope {
                val hb = launch {
                    while (isActive) {
                        heartbeatDelay(leaseMs / 3)
                        if (!heartbeat(job)) break
                    }
                }
                try {
                    Result.success(handler(job))
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    hb.cancel()
                }
            }
            outcome.fold(
                onSuccess = { complete(job, it) },
                onFailure = { fail(job, it::class.simpleName + ": " + (it.message ?: "")) },
            )
        }
    }

    fun backoffMs(attempt: Int): Long {
        var b = backoffBaseMs
        repeat((attempt - 1).coerceIn(0, 20)) { b = minOf(backoffMaxMs, b * 2) }
        return minOf(backoffMaxMs, b)
    }

    /** pending → ready when every dep is satisfied; pending → skipped when a hard dep failed / was skipped. */
    private fun unlockInTx(dagId: String) {
        var changed = true
        while (changed) {
            changed = false
            val all = q.selectJobsForDag(dagId).executeAsList()
            val byId = all.associateBy { it.id }
            for (j in all.filter { it.status == JobStatus.PENDING }) {
                val deps = decodeDeps(j.deps)
                val hardBroken = deps.firstOrNull { d ->
                    !d.startsWith(SOFT_PREFIX) && byId[d]?.status in setOf(JobStatus.FAILED, JobStatus.SKIPPED)
                }
                if (hardBroken != null) {
                    q.setJobStatus(JobStatus.SKIPPED, "dep_failed:" + (byId[hardBroken]?.kind ?: hardBroken), j.id)
                    changed = true
                    continue
                }
                val ready = deps.all { d ->
                    val soft = d.startsWith(SOFT_PREFIX)
                    val st = byId[d.removePrefix(SOFT_PREFIX)]?.status
                    if (soft) st in JobStatus.TERMINAL else st in JobStatus.SATISFYING
                }
                if (ready) {
                    q.setJobStatus(JobStatus.READY, null, j.id)
                    changed = true
                }
            }
        }
    }

    /** Jobs whose last allowed attempt crashed (lease expired, attempts exhausted) become failed. */
    private fun sweepExhaustedInTx(dagId: String, now: Long) {
        val exhausted = q.selectExhaustedJobs(dagId, now).executeAsList()
        for (j in exhausted) {
            q.failJob("lease_expired_after_${j.attempts}_attempts", j.id, j.lease_owner ?: "")
            incidentInTx(j, "lease_expired", now)
        }
        if (exhausted.isNotEmpty()) unlockInTx(dagId)
    }

    private fun incidentInTx(j: Local_jobs, code: String, now: Long) {
        warnings.insertWarningIfAbsent(
            id = Id.uuidv7(now).value,
            kind = WARN_JOB_FAILED,
            scope = j.id,
            severity = "warn",
            message_code = "job_failed:${j.kind}:" + code.substringBefore(':').take(40),
            created_at = now,
        )
    }

    companion object {
        const val DEFAULT_LEASE_MS = 120_000L
        const val DEFAULT_BACKOFF_BASE_MS = 30_000L
        const val DEFAULT_BACKOFF_MAX_MS = 10 * 60_000L
        const val WARN_JOB_FAILED = "night_job_failed"
        private const val SOFT_PREFIX = "~"
        private const val MAX_ERR_CHARS = 300

        fun jobId(dagId: String, index: Int, kind: String): String =
            "$dagId/" + index.toString().padStart(2, '0') + "-" + kind

        fun idemKey(day: String, kind: String, input: String): String = sha256Hex("$day|$kind|$input")

        private fun decodeDeps(raw: String?): List<String> =
            if (raw.isNullOrBlank()) emptyList() else EventCodec.json.decodeFromString(raw)
    }
}
