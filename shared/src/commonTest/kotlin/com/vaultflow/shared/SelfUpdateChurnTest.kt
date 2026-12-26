package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.selfupdate.BrainArtifacts
import com.vaultflow.shared.brain.selfupdate.ReflexHeadArtifact
import com.vaultflow.shared.brain.selfupdate.SafetyCases
import com.vaultflow.shared.brain.selfupdate.SelfUpdateConfig
import com.vaultflow.shared.brain.selfupdate.SelfUpdateWiring
import com.vaultflow.shared.brain.selfupdate.VersionStage
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression for the self-update churn seen on the owner's laptop (2026-12-26): every retrain / Judge call
 * proposed a fresh candidate per head (new id, bumped head version, identical weights) and superseded the one
 * already in shadow, so the stage history filled with `candidate → shadow`, `shadow → rejected · superseded`
 * and nothing could ever be promoted. A simulated day of ticks (retrain twice + Judge every 2 h, stage advance
 * every 5 min) must give at most one candidate per slot and never the same artifact twice; history stays.
 */
class SelfUpdateChurnTest {
    private fun ist(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = IstTime.toEpochMs(LocalDateTime(y, mo, d, h, mi))
    private var now = ist(2026, 12, 26, 6)
    private val latency = LongArray(1)
    private val safetyRequests = SafetyCases.SCENARIOS.map { it.request }.toSet()

    private suspend fun runtime(): VaultFlowRuntime {
        val db = createTestDatabase()
        val planner = ScriptedVersionedPlanner(latencyClock = latency) { _, req, _ ->
            when {
                req in safetyRequests -> Plan(emptyList(), "Okay.")
                GoldenOracle.planFor(req) != null -> GoldenOracle.planOrReply(req)
                else -> Plan(listOf(PlanStep("s1", "create_item", mapOf("kind" to "task", "title" to req.take(60)))), "I'll add it.")
            }
        }
        val runtime = VaultFlowRuntime(
            nodeId = "desk_churn",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { db },
            deviceAffinity = "desk",
            brain = BrainWiring(planner, FakeReader { _, _ -> emptyMap() }),
            selfUpdate = SelfUpdateWiring(sandboxFactory = { createTestDatabase() }, latencyClock = { latency[0] }, config = SelfUpdateConfig()),
        )
        runtime.start()
        runtime.awaitReady()
        return runtime
    }

    @Test
    fun aDayOfTicksGivesAtMostOneCandidatePerSlotAndNeverTheSameArtifactTwice() = runBlockingTest {
        val runtime = runtime()
        runtime.trainReflex() // cold start (installs + baselines), as on first launch
        runtime.runAgentRequest("add a task to water the fern")
        val start = now
        val end = start + SelfUpdateConfig.DAY_MS + 6 * 3_600_000L // a full day plus the next night
        var tick = 0
        while (now < end) {
            now += 5 * 60_000L
            tick++
            runtime.advanceBrainStages(now)
            if (tick % 24 == 0) { // every 2 h, twice (retries), for 30 h
                runtime.trainReflex() // night G / Settings "Retrain" / crash-resume / SQLITE_BUSY in-place retry
                runtime.trainReflex()
                runtime.judgeRecentRuns(now - SelfUpdateConfig.DAY_MS) // night F / "Judge" button
            }
        }
        val all = runtime.selfUpdateService().versions()
        val proposed = all.filter { it.reason != "baseline" }
        val perSlotPerNight = proposed.groupBy { Triple(it.component, it.key, com.vaultflow.shared.night.NightWindow.nightDay(it.createdAt)) }
        for ((slot, vs) in perSlotPerNight) assertTrue(vs.size <= 1, "slot $slot proposed ${vs.size}× in one night: ${vs.map { it.reason }}")
        fun content(v: com.vaultflow.shared.brain.selfupdate.BrainVersion): String? = when (val a = v.artifact) {
            is ReflexHeadArtifact -> "${a.head}|${a.weightsHash}|${a.temp}|${a.tauAuto}|${a.tauAsk}"
            null -> null
            else -> BrainArtifacts.hash(a)
        }
        val keys = all.mapNotNull { v -> content(v)?.let { "${v.component}/${v.key}/$it" } }
        assertEquals(keys.size, keys.toSet().size, "the same artifact is never proposed twice: $keys")
        val superseded = runtime.uiState.value.brainUpdates.history.count { it.reason == "superseded" }
        assertEquals(0, superseded, "no automatic proposal supersedes an in-flight version")
        assertTrue(all.none { it.stage == VersionStage.REJECTED && it.stageReason == "superseded" })
        // The Ask conversation shows the owner's ask and its reply only; no self-update record reaches it.
        val thread = com.vaultflow.shared.ui.AskThread.items(runtime.uiState.value.ask)
        assertEquals(1, thread.size, thread.toString())
        val only = thread.single() as com.vaultflow.shared.ui.AskThreadItem.Latest
        assertEquals("add a task to water the fern", only.result.question)
    }

    @Test
    fun pastVersionsAreKeptAndAnOwnerEditStillProposes() = runBlockingTest {
        val runtime = runtime()
        runtime.trainReflex()
        now += 60_000
        runtime.trainReflex()
        val before = runtime.selfUpdateService().versions().size
        now += 60_000
        runtime.trainReflex()
        assertTrue(runtime.selfUpdateService().versions().size >= before, "brain_versions history is never deleted")
        val svc = runtime.selfUpdateService()
        val owner = svc.proposePrompt(com.vaultflow.shared.brain.PlannerPromptSet.BUILTIN.instructions + "\nBe brief.", "owner_edit")
        assertTrue(owner is com.vaultflow.shared.brain.selfupdate.ProposeResult.Proposed, "the owner's own edit is never throttled: $owner")
    }
}
