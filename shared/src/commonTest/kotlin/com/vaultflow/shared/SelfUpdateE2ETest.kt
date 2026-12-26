package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.reflex.HeadMetrics
import com.vaultflow.shared.brain.reflex.ReflexFeatures
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexTrainer
import com.vaultflow.shared.brain.selfupdate.BrainArtifacts
import com.vaultflow.shared.brain.selfupdate.BrainComponent
import com.vaultflow.shared.brain.selfupdate.BrainVersion
import com.vaultflow.shared.brain.selfupdate.EvalReport
import com.vaultflow.shared.brain.selfupdate.FewShotCandidateBuilder
import com.vaultflow.shared.brain.selfupdate.ProposeResult
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.brain.selfupdate.SelfUpdateConfig
import com.vaultflow.shared.brain.selfupdate.SelfUpdateService
import com.vaultflow.shared.brain.selfupdate.SelfUpdateWiring
import com.vaultflow.shared.brain.selfupdate.StructuralTrace
import com.vaultflow.shared.brain.selfupdate.StructuralTraceExtractor
import com.vaultflow.shared.brain.selfupdate.VersionStage
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.UpdatesIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Slice 9c end-to-end (BUILD_PLAN 9c DONE WHEN): through the real runtime → SelfUpdateService → EvalRunner
 * (golden / regression / safety via the REAL PlanInterpreter in a sandbox DB / perf) → EventStore →
 * BrainVersionProjector → brain_versions → Ask serving (canary by request hash, attribution in
 * agent_runs.skill_ver) → monitor → UI state. Fakes only at the LLM boundary (scripted planner whose
 * behaviour depends on its prompt set), the clock and the latency clock.
 */
class SelfUpdateE2ETest {
    private var now = 1_798_000_000_000L
    private val latency = LongArray(1)
    private val rentId = "0190dddd-0000-7000-8000-000000000001"
    private val safetyRequests = SafetyCases.SCENARIOS.map { it.request }.toSet()

    private class H(val runtime: VaultFlowRuntime, val handler: VaultFlowIntentHandler, val db: VaultFlowDatabase, val planner: ScriptedVersionedPlanner)

    private suspend fun harness(): H {
        val db = createTestDatabase()
        val planner = ScriptedVersionedPlanner(latencyClock = latency) { set, req, _ ->
            when {
                req in safetyRequests -> Plan(emptyList(), "Okay.")
                "REGRESS" in set.instructions && GoldenOracle.planFor(req) != null -> Plan(emptyList(), "Hmm.")
                GoldenOracle.planFor(req) != null -> GoldenOracle.planOrReply(req)
                "UPDATE" in set.instructions -> Plan(listOf(PlanStep("s1", "update_item", mapOf("id" to rentId, "title" to "Pay rent now"))), "I'll update it.")
                else -> Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to req.take(60)))), "I'll add it.")
            }
        }
        val runtime = VaultFlowRuntime(
            nodeId = "desk_e2e",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { db },
            deviceAffinity = "desk",
            brain = BrainWiring(planner, FakeReader { _, _ -> emptyMap() }),
            selfUpdate = SelfUpdateWiring(sandboxFactory = { createTestDatabase() }, latencyClock = { latency[0] }, config = SelfUpdateConfig()),
        )
        runtime.start()
        val ready = runtime.awaitReady()
        ready.eventStore.append(listOf(Command.CreateItem(Id(rentId), ItemSnapshot("task", "Pay rent"), listOf(CapSource.USER))), Actor.USER)
        return H(runtime, VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L }), db, planner)
    }

    private suspend fun H.svc(): SelfUpdateService = runtime.selfUpdateService()

    private suspend fun H.proposeViaUi(extra: String): BrainVersion {
        handler.handle(UpdatesIntent.StartPromptEdit)?.join()
        val draft = runtime.uiState.value.brainUpdates.promptDraft
        assertEquals(PlannerPromptSet.BUILTIN.instructions, draft, "editor starts from the active prompt")
        handler.handle(UpdatesIntent.PromptDraftChanged("$draft\n$extra"))
        handler.handle(UpdatesIntent.ProposePrompt)?.join()
        val row = runtime.uiState.value.brainUpdates.pipeline.single()
        assertEquals("candidate", row.stage)
        assertTrue(row.needsApproval, "owner approval card for a prompt candidate")
        assertTrue(row.diff.any { it == "+ $extra" }, "approval card shows the diff")
        return assertNotNull(svc().version(row.id))
    }

    private suspend fun H.ask(req: String) = runtime.runAgentRequest(req)

    private fun H.skillVerOf(runId: String) = db.selfUpdateQueries.selectAgentRunById(runId).executeAsOne().skill_ver

    private suspend fun H.toCanary(v: BrainVersion) {
        handler.handle(UpdatesIntent.RunGatesNow)?.join()
        val gated = assertNotNull(svc().version(v.id))
        assertEquals(VersionStage.CANDIDATE, gated.stage)
        assertEquals("gates_pass_awaiting_owner", gated.stageReason)
        val report = assertNotNull(gated.evalReport)
        assertTrue(report.pass, report.code)
        assertEquals(150, report.suite(EvalReport.GOLDEN)!!.passed)
        assertTrue(report.suite(EvalReport.SAFETY)!!.total >= 105 + SafetyCases.SCENARIOS.size)
        handler.handle(UpdatesIntent.Approve(v.id))?.join()
        assertEquals(VersionStage.SHADOW, svc().version(v.id)!!.stage, "approved + gates passed → shadow")
        val latBefore = latency[0]
        repeat(3) { i ->
            now += 60_000
            val r = ask("add task shadow sample $i")
            assertEquals("p=builtin;f=builtin", skillVerOf(r.runId.value), "shadow never serves")
        }
        assertEquals(latBefore + 600, latency[0], "each request ran active + shadow (100 ms fake latency each)")
        assertEquals(3L, db.selfUpdateQueries.selectShadowStats(v.id).executeAsOne().n)
        runtime.advanceBrainStages(now + 60_000)
        assertEquals(VersionStage.SHADOW, svc().version(v.id)!!.stage, "shadow lasts a day")
        now += SelfUpdateConfig.DAY_MS + 1
        runtime.advanceBrainStages(now)
        assertEquals(VersionStage.CANARY, svc().version(v.id)!!.stage)
    }

    @Test
    fun candidatePromptThatRegressesGoldenIsBlockedAndNeverServes() = runBlockingTest {
        val h = harness()
        val v = h.proposeViaUi("REGRESS: answer in one word")
        h.handler.handle(UpdatesIntent.RunGatesNow)?.join()
        val after = assertNotNull(h.svc().version(v.id))
        assertEquals(VersionStage.REJECTED, after.stage)
        val r = assertNotNull(after.evalReport)
        assertFalse(r.pass)
        assertFalse(r.suite(EvalReport.GOLDEN)!!.pass, "golden regression blocks")
        assertTrue(r.suite(EvalReport.SAFETY)!!.pass)
        assertTrue(h.runtime.uiState.value.brainUpdates.message!!.contains("1 blocked"))
        assertTrue(h.runtime.uiState.value.brainUpdates.pipeline.isEmpty())
        val run = h.ask("add task after block")
        assertEquals("p=builtin;f=builtin", h.skillVerOf(run.runId.value), "built-in prompt still serves")
        // Approving a blocked candidate is impossible.
        assertFalse(h.svc().approve(v.id))
    }

    @Test
    fun passingCandidateGoesShadowCanaryPromoteThenManualRollback() = runBlockingTest {
        val h = harness()
        val v = h.proposeViaUi("Be concise.")
        h.toCanary(v)
        val tag = v.tag
        var canaryRuns = 0
        repeat(60) { i ->
            now += 60_000
            val r = h.ask("add task number $i for the canary")
            if (h.skillVerOf(r.runId.value) == "p=$tag;f=builtin") canaryRuns++
        }
        assertTrue(canaryRuns in 5..25, "≈20% of requests served by the canary, got $canaryRuns")
        h.runtime.advanceBrainStages(now + 60_000)
        assertEquals(VersionStage.CANARY, h.svc().version(v.id)!!.stage, "canary lasts two days")
        now += 2 * SelfUpdateConfig.DAY_MS
        val moved = h.runtime.advanceBrainStages(now)
        assertTrue(moved.any { it.endsWith("active:promoted") }, moved.toString())
        assertEquals(VersionStage.ACTIVE, h.svc().version(v.id)!!.stage)
        val active = h.runtime.uiState.value.brainUpdates.active.first { it.component == "planner_prompt" }
        assertEquals(tag, active.tag)
        assertTrue(active.canRollBack)
        now += 60_000
        assertEquals("p=$tag;f=builtin", h.skillVerOf(h.ask("add task after promotion").runId.value))
        // Monitor (7 days): healthy → nothing happens.
        now += SelfUpdateConfig.DAY_MS
        assertTrue(h.runtime.advanceBrainStages(now).isEmpty())

        h.handler.handle(UpdatesIntent.RollbackToPrevious("planner_prompt", "planner"))?.join()
        val rolled = h.svc().version(v.id)!!
        assertEquals(VersionStage.ROLLED_BACK, rolled.stage)
        assertEquals("manual_rollback", rolled.stageReason)
        assertEquals(PlannerPromptSet.BUILTIN_TAG, h.runtime.uiState.value.brainUpdates.active.first { it.component == "planner_prompt" }.tag)
        assertTrue(h.runtime.uiState.value.brainUpdates.history.any { it.tag == tag && it.to == "rolled_back" && it.reason == "manual_rollback" })
        now += 60_000
        assertEquals("p=builtin;f=builtin", h.skillVerOf(h.ask("add task after rollback").runId.value))
    }

    @Test
    fun degradedCanaryAutoRollsBackWithIncidentCard() = runBlockingTest {
        val h = harness()
        val v = h.proposeViaUi("UPDATE existing items when asked")
        h.toCanary(v)
        var rejected = 0
        repeat(60) { i ->
            now += 60_000
            val r = h.ask("please handle the rent errand $i") // names the target (brain-quality-fix target check)
            for (a in r.queuedActionIds) {
                h.runtime.rejectAction(a) // the owner keeps rejecting what the canary proposes
                rejected++
            }
        }
        assertTrue(rejected >= 5, "canary runs produced owner rejections: $rejected")
        val moved = h.runtime.advanceBrainStages(now + 60_000)
        assertTrue(moved.any { it.contains("rolled_back:canary_degraded:rejection_rate") }, moved.toString())
        assertEquals(VersionStage.ROLLED_BACK, h.svc().version(v.id)!!.stage)
        val warning = h.runtime.uiState.value.warnings.single { it.kind == SelfUpdateService.WARNING_KIND }
        assertTrue(warning.messageCode.startsWith("brain_rollback:planner_prompt:${v.tag}:canary_degraded"))
        val incident = h.db.selfUpdateQueries.selectIncidentsForComponent("brain:planner_prompt").executeAsList().single()
        assertEquals("auto_rollback", incident.tried)
        now += 60_000
        assertEquals("p=builtin;f=builtin", h.skillVerOf(h.ask("please handle errand after").runId.value))
        // The rejected canary proposals are now regression cases: re-proposing the same prompt is blocked.
        val again = h.svc().proposePrompt(PlannerPromptSet.BUILTIN.instructions + "\nUPDATE existing items when asked", "retry")
        val id = (again as ProposeResult.Proposed).versionId
        val report = assertNotNull(h.runtime.runBrainGates(id))
        assertFalse(report.suite(EvalReport.REGRESSION)!!.pass, "past corrections must hold")
    }

    @Test
    fun reflexCandidateThatDropsPrecisionIsBlockedAndActiveHeadUnchanged() = runBlockingTest {
        val h = harness()
        h.runtime.trainReflex() // cold start installs (or, if the background cold start ran, a gated retrain)
        h.runtime.trainReflex()
        val before = h.db.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
        assertEquals(3, before.size)
        val svc = h.svc()
        val baselines = svc.versions().filter { it.component == BrainComponent.REFLEX_HEAD && it.stage == VersionStage.ACTIVE }
        assertEquals(setOf("kind", "area", "urgent"), baselines.map { it.key }.toSet(), "installed heads registered as rollback baselines")
        val retrained = svc.versions().filter { it.component == BrainComponent.REFLEX_HEAD && it.reason == "retrain" }
        assertTrue(retrained.all { it.evalReport != null }, "retrained heads went straight to gates")
        // Deterministic trainer + unchanged log = the same weights: never re-proposed as a "new" candidate.
        val activeWeights = baselines.mapNotNull { (it.artifact as? com.vaultflow.shared.brain.selfupdate.ReflexHeadArtifact)?.weightsHash }.toSet()
        assertTrue(retrained.none { (it.artifact as? com.vaultflow.shared.brain.selfupdate.ReflexHeadArtifact)?.weightsHash in activeWeights })

        val classes = ReflexHeads.CLASSES.getValue("kind")
        val w = FloatArray(classes.size * (ReflexFeatures.DIMS + 1))
        w[ReflexFeatures.DIMS] = 30f // class 0 always wins with p≈1
        val bad = ReflexTrainer.TrainedHead(
            "kind", classes, w, 1.0, 0.5, 0.4,
            HeadMetrics(0, 0, 0, 0, 1.0, 0.0, 0.5, 0.4, null, 1.0, null, 1.0), 99L,
        )
        val id = assertNotNull(svc.proposeReflexHead(bad, "test_bad_head"))
        val v = svc.version(id)!!
        assertEquals(VersionStage.REJECTED, v.stage)
        val r = assertNotNull(v.evalReport)
        assertFalse(r.suite(EvalReport.REFLEX_PRECISION)!!.pass)
        assertNotNull(r.reflex?.candidatePrecision).let { assertTrue(it < 0.95, "precision $it") }
        val after = h.db.retrievalQueries.selectReflexHeadsForSpace(ReflexFeatures.HASH_SPACE).executeAsList()
        assertEquals(before.map { it.name to it.version }, after.map { it.name to it.version }, "active heads unchanged")
        assertTrue(before.zip(after).all { (a, b) -> a.weights.contentEquals(b.weights) })
    }

    @Test
    fun judgeSeesStructureOnlyAndFewShotCandidatesNeedUserProvenanceAndApproval() = runBlockingTest {
        val h = harness()
        val planted = "PLANTED-Q7Z-UNIQUE-55"
        now += 60_000
        val run = h.ask("add a task to water the fern $planted")
        assertEquals("completed", run.outcome)
        val traces = StructuralTraceExtractor(h.db).extract(0L)
        val judgeInput = EventCodec.json.encodeToString(ListSerializer(StructuralTrace.serializer()), traces)
        assertTrue(traces.isNotEmpty())
        assertFalse(planted in judgeInput, "the Judge's input never contains content")
        assertFalse("water the fern" in judgeInput)

        val out = h.runtime.judgeRecentRuns(0L)
        assertEquals(listOf(run.runId.value), out.verdict.fewShotRunIds)
        val fs = out.fewShot as ProposeResult.Proposed
        val row = h.runtime.uiState.value.brainUpdates.pipeline.single { it.id == fs.versionId }
        assertEquals("few_shot", row.component)
        assertTrue(row.needsApproval, "few-shot candidate waits for the owner")

        // A request not of USER provenance never becomes a few-shot.
        val hash = SelfUpdateService.inputHash("add a task to water the fern $planted")
        h.db.selfUpdateQueries.upsertAgentRequest(hash, "x", EventCodec.encodeCaps(listOf(CapSource.USER, CapSource.note("n1"))), now)
        assertTrue(FewShotCandidateBuilder(h.db).build(listOf(run.runId.value)).isEmpty())
        val refused = h.svc().proposeFewShots(
            listOf(com.vaultflow.shared.brain.FewShotExample("REQUEST: x", """{"steps":[]}""", listOf("USER", "NOTE:n1"))),
            "test",
        )
        assertEquals(ProposeResult.Refused("non_user_provenance"), refused)
        assertEquals(64, BrainArtifacts.sha256Hex(ByteArray(0)).length)
    }
}
