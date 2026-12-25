package com.vaultflow.shared

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.LlmPlanner
import com.vaultflow.shared.brain.LlmReader
import com.vaultflow.shared.brain.desk.LlamaCppEmbedder
import com.vaultflow.shared.brain.desk.LlamaCppExecutor
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.engines.PlatformAlarmScheduler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.guardian.CheckResult
import com.vaultflow.shared.guardian.ComponentId
import com.vaultflow.shared.guardian.GuardedComponent
import com.vaultflow.shared.guardian.GuardianComponents
import com.vaultflow.shared.guardian.GuardianConfig
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.GuardianReport
import com.vaultflow.shared.guardian.ProbeRunner
import com.vaultflow.shared.guardian.ProbeStatus
import com.vaultflow.shared.guardian.SandboxDb
import com.vaultflow.shared.guardian.ServiceWatch
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * H2 chaos tests (ARCHITECTURE §20 "Guardian: kill the model, corrupt the sandbox DB, drop … verify healing").
 * Real runtime + EventStore + Projector + Guardian on an in-memory SQLite vault; fakes only at true
 * boundaries: a loopback HTTP server for llama-server / the embedder, an in-memory alarm scheduler, a fake
 * clock. Synthetic data only.
 */
class GuardianChaosTest {
    private val t0 = 1_798_000_000_000L

    private class RecordingScheduler : PlatformAlarmScheduler {
        val armed = mutableMapOf<String, Long>()
        override fun canScheduleExactAlarms() = true
        override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) { armed[reminderId] = fireAtMs }
        override fun cancelAlarm(reminderId: String, requestCode: Int) { armed.remove(reminderId) }
    }

    /** One vault + Guardian wired like Desk's composition root. */
    private inner class Rig(
        brain: BrainWiring? = null,
        retrieval: RetrievalWiring? = null,
        val extra: (Rig) -> List<GuardedComponent> = { emptyList() },
        beforePersist: (suspend () -> Unit)? = null,
        corruptSandbox: ((JdbcSqliteDriver) -> Unit)? = null,
    ) {
        var now = t0
        val liveDriver = DesktopDbFactory().createDriver(JdbcSqliteDriver.IN_MEMORY) as JdbcSqliteDriver
        val db = VaultFlowDatabase(liveDriver)
        val runtime = VaultFlowRuntime(
            nodeId = "desk_h2",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { db },
            deviceAffinity = "desk",
            brain = brain,
            retrieval = retrieval,
            beforePersistHook = beforePersist,
        )
        val scheduler = RecordingScheduler()
        lateinit var reminders: ReminderEngine
        var lastSandboxDriver: JdbcSqliteDriver? = null
        private val sandbox: suspend () -> SandboxDb = {
            val d = DesktopDbFactory().createDriver(JdbcSqliteDriver.IN_MEMORY) as JdbcSqliteDriver
            lastSandboxDriver = d
            SandboxDb(VaultFlowDatabase(d)) { d.close() }
        }
        val probes = ProbeRunner(sandbox, { now }, onSandboxCopied = corruptSandbox?.let { c -> { _ -> c(checkNotNull(lastSandboxDriver)) } })
        lateinit var guardian: GuardianEngine

        suspend fun start(): Rig {
            runtime.start()
            val ready = runtime.awaitReady()
            reminders = ReminderEngine(db, ready.eventStore, scheduler, "desk", clockNowMs = { now })
            val config = GuardianConfig()
            guardian = GuardianEngine(
                database = { db },
                components = GuardianComponents.core(runtime.guardianPorts(), config, sandbox, probes, rearmReminders = { reminders.rearmAll(now) }) + extra(this),
                clockNowMs = { now },
                config = config,
                probes = probes,
                onState = runtime::publishGuardian,
            )
            runtime.attachGuardian(guardian)
            return this
        }

        suspend fun capture(text: String) = runtime.submitCapture(raw = text, source = "desk")

        suspend fun cycle(deep: Boolean = false, probes: Boolean = false): GuardianReport = guardian.runCycle("test", deep = deep, probesNow = probes)

        fun openIncidents() = db.guardianQueries.selectOpenIncidents().executeAsList()

        fun guardianCards() = db.vaultFlowQueries.selectActiveWarnings().executeAsList().filter { it.kind == GuardianEngine.WARN_GUARDIAN }

        fun lastIncident(c: ComponentId) = db.guardianQueries.selectRecentIncidents(50).executeAsList().first { it.component == c.name }

        fun eventsFingerprint() = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().joinToString { it.id + it.hash }
    }

    private fun GuardianReport.result(c: ComponentId): CheckResult = components.first { it.id == c }.result

    @Test
    fun healthyVaultIsGreenAndSandboxProbesNeverTouchTheLiveVault() = runBlockingTest {
        val r = Rig().start()
        r.capture("synthetic call the plumber in 30 mins")
        r.capture("synthetic buy paint")
        r.reminders.rearmAll(r.now)
        val before = r.eventsFingerprint()
        val rep = r.cycle(deep = true, probes = true)
        for (c in rep.components) assertFalse(c.result is CheckResult.Fail, "${c.id} failed: ${c.result}")
        assertEquals(
            mapOf("capture_reminder" to ProbeStatus.PASS, "approval_undo" to ProbeStatus.PASS, "retrieval" to ProbeStatus.PASS, "brain_roundtrip" to ProbeStatus.SKIP),
            rep.probes.associate { it.name to it.status },
        )
        assertTrue(r.openIncidents().isEmpty())
        assertEquals(before, r.eventsFingerprint(), "probes and the deep rebuild run in sandboxes only")
        assertTrue(r.db.guardianQueries.selectAllHealth().executeAsList().any { it.component == "PROJECTIONS" && it.last_ok == r.now })
        assertTrue(r.runtime.uiState.value.guardian.components.isNotEmpty())
    }

    @Test
    fun droppedFtsRowsFailTheInvariantAndHealByRebuild() = runBlockingTest {
        val r = Rig().start()
        r.capture("synthetic dentist appointment")
        r.capture("synthetic water plants")
        r.db.vaultFlowQueries.deleteAllItemsFts() // chaos
        val rep = r.cycle()
        assertTrue(rep.result(ComponentId.PROJECTIONS) is CheckResult.Ok)
        assertEquals("rebuild_derived", rep.components.first { it.id == ComponentId.PROJECTIONS }.healedBy)
        val inc = r.lastIncident(ComponentId.PROJECTIONS)
        assertNotNull(inc.closed)
        assertEquals(listOf("retry", "rebuild_derived"), GuardianEngine.decodeTried(inc.tried))
        assertEquals(2L, r.db.guardianQueries.countFtsRows().executeAsOne())
        assertTrue(r.guardianCards().isEmpty())
    }

    @Test
    fun deletedAlarmRegistrationIsRearmed() = runBlockingTest {
        val r = Rig().start()
        val h = r.capture("synthetic call mom in 30 mins")
        assertNotNull(h.createdEventId)
        r.reminders.rearmAll(r.now)
        val rid = r.db.vaultFlowQueries.selectAllLocalAlarms().executeAsList().single().reminder_id
        r.db.vaultFlowQueries.deleteLocalAlarmById(rid) // chaos
        r.scheduler.armed.clear()
        val rep = r.cycle()
        assertTrue(rep.result(ComponentId.REMINDERS) is CheckResult.Ok)
        assertEquals("rearm_all", rep.components.first { it.id == ComponentId.REMINDERS }.healedBy)
        assertTrue(rid in r.scheduler.armed)
        assertEquals(listOf("retry", "rearm_all"), GuardianEngine.decodeTried(r.lastIncident(ComponentId.REMINDERS).tried))
    }

    @Test
    fun killedLlamaServerIsRestartedByTheLadder() = runBlockingTest {
        var srv = FakeLlamaServer()
        // One client per server, like Desk's single DeskBrainControl.executor (a new HttpClient per probe was
        // slow enough under RAM pressure to time out and make this test flaky).
        var exec = LlamaCppExecutor(srv.baseUrl, "fake@llama.cpp")
        val watch = ServiceWatch().also { it.ownerStarted() } // owner pressed Start
        val chat = { rig: Rig ->
            listOf(
                GuardianComponents.service(
                    ComponentId.CHAT_MODEL, watch,
                    healthy = { exec.health(10_000) },
                    restart = {
                        srv = FakeLlamaServer() // the manager relaunches llama-server
                        exec = LlamaCppExecutor(srv.baseUrl, "fake@llama.cpp")
                        true
                    },
                    degrade = { rig.runtime.setBrainDegraded(true) },
                    recover = { rig.runtime.setBrainDegraded(false) },
                ),
            )
        }
        val r = Rig(extra = chat).start()
        assertTrue(r.cycle().result(ComponentId.CHAT_MODEL) is CheckResult.Ok)
        srv.close() // chaos: kill llama-server
        val rep = r.cycle()
        assertTrue(rep.result(ComponentId.CHAT_MODEL) is CheckResult.Ok)
        assertEquals("restart_server", rep.components.first { it.id == ComponentId.CHAT_MODEL }.healedBy)
        assertEquals(listOf("retry", "restart_server"), GuardianEngine.decodeTried(r.lastIncident(ComponentId.CHAT_MODEL).tried))
        srv.close()
    }

    @Test
    fun deadLlamaServerDegradesToOfflineModeEscalatesThenHealsWhenItReturns() = runBlockingTest {
        var srv = FakeLlamaServer()
        val executor = LlamaCppExecutor(srv.baseUrl, "fake@llama.cpp")
        val watch = ServiceWatch()
        var current = srv.baseUrl
        val brain = BrainWiring(LlmPlanner(executor, { t0 }), LlmReader(executor))
        val chat = { rig: Rig ->
            listOf(
                GuardianComponents.service(
                    ComponentId.CHAT_MODEL, watch,
                    healthy = { LlamaCppExecutor(current, "fake@llama.cpp").health(3_000) },
                    restart = { false }, // e.g. GPU busy / model file gone
                    degrade = { rig.runtime.setBrainDegraded(true) },
                    recover = { rig.runtime.setBrainDegraded(false) },
                ),
            )
        }
        val r = Rig(brain = brain, extra = chat).start()
        r.cycle()
        srv.close() // chaos
        val rep = r.cycle()
        assertTrue(rep.result(ComponentId.CHAT_MODEL) is CheckResult.Fail)
        val inc = r.lastIncident(ComponentId.CHAT_MODEL)
        assertEquals(GuardianEngine.STATUS_ESCALATED, inc.status)
        assertEquals(listOf("retry", "restart_server(failed:start_failed)", "degrade", "escalate"), GuardianEngine.decodeTried(inc.tried))
        assertEquals("CHAT_MODEL", r.guardianCards().single().scope)
        assertEquals("Local chat model broken, tried retry, restart_server(failed:start_failed), degrade, escalate.", r.runtime.uiState.value.guardian.incidents.single().summary)
        val ask = r.runtime.runAgentRequest("synthetic what is next")
        assertTrue(ask.plannerUnavailable, "degraded brain = offline mode")

        // Next cycle: still dead → stays escalated (no ladder spam).
        assertEquals(GuardianEngine.STATUS_ESCALATED, r.cycle().let { r.lastIncident(ComponentId.CHAT_MODEL).status })

        srv = FakeLlamaServer() // the model comes back
        current = srv.baseUrl
        val healed = r.cycle()
        assertTrue(healed.result(ComponentId.CHAT_MODEL) is CheckResult.Ok)
        assertNotNull(r.lastIncident(ComponentId.CHAT_MODEL).closed)
        assertTrue(r.guardianCards().isEmpty(), "card resolves when healed")
        srv.close()
    }

    @Test
    fun failingEmbedderDegradesToKeywordSearchAndHealsWhenItReturns() = runBlockingTest {
        FakeEmbeddingServer().use { srv ->
            val embedder = LlamaCppEmbedder(srv.baseUrl, "fake-gemma@256")
            val watch = ServiceWatch()
            val emb = { rig: Rig ->
                listOf(
                    GuardianComponents.service(
                        ComponentId.EMBEDDER, watch,
                        healthy = { embedder.health(3_000) },
                        restart = { false },
                        degrade = { rig.runtime.setSemanticDegraded(true) },
                        recover = { rig.runtime.setSemanticDegraded(false) },
                    ),
                )
            }
            val r = Rig(retrieval = RetrievalWiring(embedder, control = null, indexDebounceMs = 0), extra = emb).start()
            r.capture("synthetic dentist appointment")
            r.cycle()
            srv.healthCode = 503 // chaos: endpoint fails
            srv.code = 500
            r.cycle()
            assertEquals(GuardianEngine.STATUS_ESCALATED, r.lastIncident(ComponentId.EMBEDDER).status)
            val h = VaultFlowIntentHandler(r.runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
            h.handle(VaultIntent.QueryChanged("dentist"))
            val callsBefore = srv.inputs.size
            r.runtime.runVaultSearch()
            assertEquals("synthetic dentist appointment", r.runtime.uiState.value.vault.results.first().item.title)
            assertEquals(callsBefore, srv.inputs.size, "degraded: no embedding call, keyword + graph only")

            srv.healthCode = 200
            srv.code = 200
            assertTrue(r.cycle().result(ComponentId.EMBEDDER) is CheckResult.Ok)
            assertNotNull(r.lastIncident(ComponentId.EMBEDDER).closed)
            r.runtime.runVaultSearch()
            assertTrue(srv.inputs.size > callsBefore, "semantic retrieval back on")
        }
    }

    @Test
    fun corruptedSandboxCopyIsDetectedAndTheLiveVaultIsUntouched() = runBlockingTest {
        val r = Rig(corruptSandbox = { d -> d.execute(null, "UPDATE events SET hash = 'deadbeef' WHERE rowid = (SELECT MIN(rowid) FROM events)", 0) }).start()
        r.capture("synthetic one")
        r.capture("synthetic two")
        val before = r.eventsFingerprint()
        val items = r.db.vaultFlowQueries.selectActiveItems().executeAsList()
        val rep = r.cycle(deep = true)
        val p = rep.result(ComponentId.PROJECTIONS)
        assertTrue(p is CheckResult.Fail && p.errClass == "sandbox_corrupt", "$p")
        assertEquals(listOf("retry", "rebuild_derived(failed:sandbox_only)", "restore_from_backup(n/a:manual_only:no_backup_service)", "escalate"), GuardianEngine.decodeTried(r.lastIncident(ComponentId.PROJECTIONS).tried))
        assertEquals(before, r.eventsFingerprint())
        assertEquals(items, r.db.vaultFlowQueries.selectActiveItems().executeAsList())
        assertTrue(r.runtime.awaitReady().eventStore.verifyHashChain() is ChainVerificationResult.Valid)
    }

    @Test
    fun liveProjectionDriftIsFoundByTheSandboxRebuildAndHealedThroughTheSafePath() = runBlockingTest {
        val r = Rig().start()
        val h = r.capture("synthetic original title")
        r.liveDriver.execute(null, "UPDATE items SET title = 'drifted' WHERE id = '${h.itemId.value}'", 0) // chaos: read model drift
        val rep = r.cycle(deep = true)
        assertTrue(rep.result(ComponentId.PROJECTIONS) is CheckResult.Ok)
        assertEquals("rebuild_derived", rep.components.first { it.id == ComponentId.PROJECTIONS }.healedBy)
        assertEquals("synthetic original title", r.db.vaultFlowQueries.selectItemById(h.itemId.value).executeAsOne().title)
    }

    @Test
    fun deadLetteredCaptureIsRetriedByGuardian() = runBlockingTest {
        var fail = true
        val r = Rig(beforePersist = { if (fail) error("synthetic io") }).start()
        assertTrue(r.capture("synthetic failed capture").deadLettered)
        fail = false
        val rep = r.cycle()
        assertTrue(rep.result(ComponentId.CAPTURE_QUEUE) is CheckResult.Ok)
        assertEquals("retry_dead_letters", rep.components.first { it.id == ComponentId.CAPTURE_QUEUE }.healedBy)
        assertEquals(1, r.db.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun repairRestartsAnEscalatedLadderFromTheFirstRung() = runBlockingTest {
        var healthy = true
        var restartWorks = false
        val watch = ServiceWatch()
        val r = Rig(extra = { listOf(GuardianComponents.service(ComponentId.CHAT_MODEL, watch, { healthy }, { restartWorks.also { if (it) healthy = true } }, null, null)) }).start()
        r.cycle()
        healthy = false
        r.cycle()
        val inc = r.lastIncident(ComponentId.CHAT_MODEL)
        assertEquals(GuardianEngine.STATUS_ESCALATED, inc.status)
        restartWorks = true // owner fixed the cause; presses [Fix]
        r.guardian.repair(inc.id)
        val after = r.db.guardianQueries.selectIncidentById(inc.id).executeAsOne()
        assertNotNull(after.closed)
        assertTrue(GuardianEngine.decodeTried(after.tried).takeLast(2) == listOf("retry", "restart_server"))
    }
}
