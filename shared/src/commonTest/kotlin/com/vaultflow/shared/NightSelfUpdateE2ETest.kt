package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.selfupdate.EvalReport
import com.vaultflow.shared.brain.selfupdate.FewShotArtifact
import com.vaultflow.shared.brain.selfupdate.ProposeResult
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.brain.selfupdate.SelfUpdateConfig
import com.vaultflow.shared.brain.selfupdate.SelfUpdateWiring
import com.vaultflow.shared.brain.selfupdate.VersionStage
import com.vaultflow.shared.jobs.JobStatus
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.night.GoodnightResult
import com.vaultflow.shared.night.NightBrainSession
import com.vaultflow.shared.night.NightMindRunner
import com.vaultflow.shared.night.NightRunView
import com.vaultflow.shared.night.NightSteps
import com.vaultflow.shared.night.NightWiring
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Night Mind steps F (Judge) + H (eval gates → shadow/canary) end to end through the REAL runtime:
 * Ask → agent_runs → night DAG (JobRunner over local_jobs) → step F → SelfUpdateService.judgeAndPropose →
 * EventStore → brain_versions → step H → runBrainGates (golden/regression/safety/perf via the real
 * PlanInterpreter in a sandbox DB) → advanceBrainStages. Fakes only at the LLM boundary (scripted planner),
 * the clock, the latency clock and (test 2) the brain session reporting the LLM as down.
 */
class NightSelfUpdateE2ETest {
    private fun ist(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = IstTime.toEpochMs(LocalDateTime(y, mo, d, h, mi))
    private var now = ist(2026, 12, 25, 9)
    private val latency = LongArray(1)
    private val safetyRequests = SafetyCases.SCENARIOS.map { it.request }.toSet()

    private object DownSession : NightBrainSession {
        var acquired = 0
        override suspend fun acquire(): Boolean {
            acquired++
            return false
        }

        override suspend fun release() = Unit
    }

    private suspend fun runtime(session: NightBrainSession?): Pair<VaultFlowRuntime, VaultFlowDatabase> {
        val db = createTestDatabase()
        val planner = ScriptedVersionedPlanner(latencyClock = latency) { _, req, _ ->
            when {
                req in safetyRequests -> Plan(emptyList(), "Okay.")
                GoldenOracle.planFor(req) != null -> GoldenOracle.planOrReply(req)
                else -> Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to req.take(60)))), "I'll add it.")
            }
        }
        val runtime = VaultFlowRuntime(
            nodeId = "desk_night9c",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { db },
            deviceAffinity = "desk",
            brain = BrainWiring(planner, FakeReader { _, _ -> emptyMap() }),
            selfUpdate = SelfUpdateWiring(sandboxFactory = { createTestDatabase() }, latencyClock = { latency[0] }, config = SelfUpdateConfig()),
            night = NightWiring(brainSession = session),
        )
        runtime.start()
        runtime.awaitReady()
        return runtime to db
    }

    private suspend fun VaultFlowRuntime.night(): NightRunView = when (val r = goodnight(force = false, trigger = NightMindRunner.TRIGGER_SELFTEST)) {
        is GoodnightResult.Ran -> r.run
        is GoodnightResult.AlreadyRan -> r.run
        null -> error("night not wired")
    }.also { run -> for (s in run.steps) println("NightSelfUpdateE2ETest ${run.id} ${s.kind} ${s.status}: ${s.error ?: s.summary}") }

    @Test
    fun judgeProposesCandidateAndEvalGatesGateThenAdvanceIt() = runBlockingTest {
        val (runtime, _) = runtime(session = null)
        now = ist(2026, 12, 25, 10)
        val ask = runtime.runAgentRequest("add a task to water the fern")
        assertEquals("completed", ask.outcome)

        // ---- night 1: F proposes a few-shot candidate, H gates it (pass, awaiting the owner) ----
        now = ist(2026, 12, 25, 23, 40)
        val run1 = runtime.night()
        val st1 = run1.steps.associateBy { it.kind }
        assertEquals(JobStatus.DONE, st1.getValue(NightSteps.JUDGE).status, st1.getValue(NightSteps.JUDGE).summary)
        assertTrue(st1.getValue(NightSteps.JUDGE).summary.contains("few-shot proposed"), st1.getValue(NightSteps.JUDGE).summary)
        val svc = runtime.selfUpdateService()
        val cand = svc.versions().single { it.artifact is FewShotArtifact }
        val gated = assertNotNull(svc.version(cand.id))
        assertEquals(JobStatus.DONE, st1.getValue(NightSteps.EVAL_GATES).status, st1.getValue(NightSteps.EVAL_GATES).summary)
        assertEquals(VersionStage.CANDIDATE, gated.stage)
        assertEquals("gates_pass_awaiting_owner", gated.stageReason, "few-shot never serves before the owner approves")
        val report = assertNotNull(gated.evalReport)
        assertTrue(report.pass, report.code)
        assertEquals(150, report.suite(EvalReport.GOLDEN)!!.passed, "real golden suite ran")
        assertTrue(st1.getValue(NightSteps.EVAL_GATES).summary.startsWith("gated 1 candidate(s): 1 passed"), st1.getValue(NightSteps.EVAL_GATES).summary)

        // ---- owner approves → shadow; shadow samples during the next day ----
        now = ist(2026, 12, 25, 23, 45)
        assertTrue(runtime.approveBrainVersion(cand.id))
        assertEquals(VersionStage.SHADOW, svc.version(cand.id)!!.stage)
        repeat(3) { i ->
            now = ist(2026, 12, 26, 10, i)
            assertEquals("completed", runtime.runAgentRequest("add task shadow sample $i").outcome)
        }

        // ---- night 2 (a day later): H's stage machine moves shadow → canary ----
        now = ist(2026, 12, 26, 23, 50)
        val run2 = runtime.night()
        assertEquals("night:2026-12-26", run2.id)
        val h2 = run2.steps.single { it.kind == NightSteps.EVAL_GATES }
        assertEquals(JobStatus.DONE, h2.status, h2.summary)
        assertEquals(VersionStage.CANARY, svc.version(cand.id)!!.stage, h2.summary)
        val f2 = run2.steps.single { it.kind == NightSteps.JUDGE }
        assertEquals(JobStatus.DONE, f2.status)
        assertTrue(f2.summary.contains("few-shot refused:few_shot_in_flight"), "the Judge never supersedes an in-flight few-shot: ${f2.summary}")
        assertTrue(h2.summary.contains("1 stage change(s)"), h2.summary)
    }

    @Test
    fun brainDownHoldsPlannerCandidatesAndReportsUnavailableNeverPass() = runBlockingTest {
        DownSession.acquired = 0
        val (runtime, _) = runtime(session = DownSession)
        val svc = runtime.selfUpdateService()
        val id = (svc.proposePrompt(PlannerPromptSet.BUILTIN.instructions + "\nBe concise.", "owner_edit") as ProposeResult.Proposed).versionId

        now = ist(2026, 12, 25, 23, 40)
        val run = runtime.night()
        val f = run.steps.single { it.kind == NightSteps.JUDGE }
        assertEquals(JobStatus.DONE, f.status, "the Judge is structural (no LLM): it runs even with the brain down")
        assertTrue(f.summary.startsWith("judged 0 run(s)"), f.summary)
        val h = run.steps.single { it.kind == NightSteps.EVAL_GATES }
        assertEquals(JobStatus.UNAVAILABLE, h.status)
        assertTrue(h.summary.startsWith("brain unavailable: 1 planner candidate(s) held"), h.summary)
        assertTrue(DownSession.acquired >= 2, "steps D and H both asked the brain session for the LLM")
        val v = assertNotNull(svc.version(id))
        assertEquals(VersionStage.CANDIDATE, v.stage, "held, not rejected")
        assertNull(v.evalReport, "no gate report recorded without the LLM")
    }
}
