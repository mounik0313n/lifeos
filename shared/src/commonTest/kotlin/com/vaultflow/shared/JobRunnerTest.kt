package com.vaultflow.shared

import com.vaultflow.shared.jobs.FailResult
import com.vaultflow.shared.jobs.JobDep
import com.vaultflow.shared.jobs.JobOutcome
import com.vaultflow.shared.jobs.JobRunner
import com.vaultflow.shared.jobs.JobSpec
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deterministic fake-clock tests for the §11 job queue over `local_jobs`. */
class JobRunnerTest {
    private var clock = 1_798_000_000_000L
    private val dag = "night:2026-12-25"

    private fun runner(db: VaultFlowDatabase, node: String = "desk0001") =
        JobRunner(db, node, { clock }, leaseMs = 60_000, backoffBaseMs = 10_000, backoffMaxMs = 40_000, heartbeatDelay = { awaitCancellation() })

    private val specs = listOf(
        JobSpec("A", "in"),
        JobSpec("B", "in", listOf(JobDep("A"))),
        JobSpec("C", "in", listOf(JobDep("A", soft = true))),
        JobSpec("D", "in", listOf(JobDep("B"), JobDep("C"))),
    )

    private fun status(db: VaultFlowDatabase, kind: String) = db.nightQueries.selectJobsForDag(dag).executeAsList().single { it.kind == kind }

    @Test
    fun enqueueIsIdempotentByIdemKey() {
        val db = createTestDatabase()
        val r = runner(db)
        assertEquals(4, r.enqueueDag(dag, "2026-12-25", specs))
        assertEquals(0, r.enqueueDag(dag, "2026-12-25", specs))
        assertEquals(4, r.jobs(dag).size)
        assertEquals(JobRunner.idemKey("2026-12-25", "A", "in"), status(db, "A").idem_key)
        assertEquals(JobStatus.READY, status(db, "A").status)
        assertEquals(JobStatus.PENDING, status(db, "B").status)
    }

    @Test
    fun dependentsUnlockOnlyWhenAllDepsAreDone() = runBlockingTest {
        val db = createTestDatabase()
        val r = runner(db)
        r.enqueueDag(dag, "2026-12-25", specs)
        val a = assertNotNull(r.claim(dag))
        assertEquals("A", a.kind)
        assertNull(r.claim(dag), "nothing else is ready while A runs")
        assertTrue(r.complete(a, JobOutcome.Done("{}")))
        assertEquals(JobStatus.READY, status(db, "B").status)
        assertEquals(JobStatus.READY, status(db, "C").status)
        assertEquals(JobStatus.PENDING, status(db, "D").status)
        val b = assertNotNull(r.claim(dag))
        r.complete(b, JobOutcome.Done("{}"))
        assertEquals(JobStatus.PENDING, status(db, "D").status, "D still waits for C")
        val c = assertNotNull(r.claim(dag))
        r.complete(c, JobOutcome.Unavailable("{}"))
        assertEquals(JobStatus.READY, status(db, "D").status, "unavailable satisfies a hard dep")
    }

    @Test
    fun expiredLeaseIsReclaimedAndTheOldOwnerLosesIt() {
        val db = createTestDatabase()
        val r1 = runner(db, "desk0001")
        val r2 = runner(db, "desk0002")
        r1.enqueueDag(dag, "2026-12-25", specs)
        val a1 = assertNotNull(r1.claim(dag))
        clock += 30_000
        assertNull(r2.claim(dag), "lease still valid")
        assertTrue(r1.heartbeat(a1))
        clock += 59_000
        assertNull(r2.claim(dag), "heartbeat extended the lease")
        clock += 2_000
        val a2 = assertNotNull(r2.claim(dag), "lease expired → reclaimed")
        assertEquals(2, a2.attempts)
        assertFalse(r1.heartbeat(a1))
        assertFalse(r1.complete(a1, JobOutcome.Done("{\"stale\":true}")), "stale owner cannot complete")
        assertTrue(r2.complete(a2, JobOutcome.Done("{}")))
        assertEquals("{}", status(db, "A").result, "only the new owner's result is stored")
        assertEquals(JobStatus.DONE, status(db, "A").status)
    }

    @Test
    fun failureRetriesWithExponentialBackoffThenFailsWithIncidentAndSkipsHardDependents() = runBlockingTest {
        val db = createTestDatabase()
        val r = runner(db)
        r.enqueueDag(dag, "2026-12-25", specs)
        val a = assertNotNull(r.claim(dag))
        val f1 = r.fail(a, "IllegalStateException: boom")
        assertTrue(f1 is FailResult.Retrying)
        assertEquals(clock + 10_000, f1.nextAt)
        assertNull(r.claim(dag), "in backoff")
        clock += 10_001
        val a2 = assertNotNull(r.claim(dag))
        val f2 = r.fail(a2, "boom")
        assertTrue(f2 is FailResult.Retrying)
        assertEquals(clock + 20_000, f2.nextAt, "backoff doubles")
        clock += 20_001
        val a3 = assertNotNull(r.claim(dag))
        assertTrue(r.fail(a3, "boom") is FailResult.Failed)
        assertEquals(JobStatus.FAILED, status(db, "A").status)
        assertEquals(3L, status(db, "A").attempts)
        assertEquals(JobStatus.SKIPPED, status(db, "B").status, "hard dependent skipped")
        assertEquals(JobStatus.READY, status(db, "C").status, "soft dependent still runs")
        val warning = db.vaultFlowQueries.selectActiveWarnings().executeAsList().single { it.kind == JobRunner.WARN_JOB_FAILED }
        assertEquals(status(db, "A").id, warning.scope)
        val c = assertNotNull(r.claim(dag))
        r.complete(c, JobOutcome.Done("{}"))
        assertEquals(JobStatus.SKIPPED, status(db, "D").status, "D skipped through B")
        assertTrue(r.isFinished(dag))
    }

    @Test
    fun crashMidDagResumesOnRestartWithoutRerunningFinishedJobs() = runBlockingTest {
        val db = createTestDatabase()
        val ran = mutableListOf<String>()
        val first = runner(db)
        first.enqueueDag(dag, "2026-12-25", specs)
        assertFailsWith<Crash> {
            first.runDag(dag, idleSleep = { clock += it }) { job ->
                ran += job.kind
                if (job.kind == "C") throw Crash() // process dies while C is leased
                JobOutcome.Done("{}")
            }
        }
        assertEquals(JobStatus.RUNNING, status(db, "C").status)
        // "Restart": a new runner over the same DB; it waits for the dead lease to expire, then resumes.
        val second = runner(db)
        second.enqueueDag(dag, "2026-12-25", specs) // re-enqueue on restart is a no-op
        second.runDag(dag, idleSleep = { clock += it }) { job ->
            ran += job.kind
            JobOutcome.Done("{}")
        }
        assertTrue(second.isFinished(dag))
        assertEquals(listOf("A", "B", "C", "C", "D"), ran, "A and B ran once; C resumed; D after")
        assertEquals(2L, status(db, "C").attempts)
        assertTrue(r(db).all { it.status == JobStatus.DONE })
    }

    @Test
    fun crashOnLastAttemptBecomesFailedAfterLeaseExpiry() {
        val db = createTestDatabase()
        val r = runner(db)
        r.enqueueDag(dag, "2026-12-25", listOf(JobSpec("A", "in", maxAttempts = 1), JobSpec("B", "in", listOf(JobDep("A", soft = true)))))
        assertNotNull(r.claim(dag)) // crash: never completed
        clock += 61_000
        val b = assertNotNull(r.claim(dag), "sweep fails exhausted A, soft dependent B unlocks")
        assertEquals("B", b.kind)
        assertEquals(JobStatus.FAILED, status(db, "A").status)
        assertTrue(db.vaultFlowQueries.selectActiveWarnings().executeAsList().any { it.kind == JobRunner.WARN_JOB_FAILED })
    }

    private fun r(db: VaultFlowDatabase) = db.nightQueries.selectJobsForDag(dag).executeAsList()

    private class Crash : Error("simulated process crash")
}
