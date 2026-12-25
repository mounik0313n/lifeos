package com.vaultflow.shared

import com.vaultflow.shared.guardian.CheckResult
import com.vaultflow.shared.guardian.ComponentId
import com.vaultflow.shared.guardian.Fingerprint
import com.vaultflow.shared.guardian.GuardedComponent
import com.vaultflow.shared.guardian.GuardianComponents
import com.vaultflow.shared.guardian.GuardianConfig
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.HealthLight
import com.vaultflow.shared.guardian.Rung
import com.vaultflow.shared.guardian.RungKind
import com.vaultflow.shared.guardian.RungOutcome
import com.vaultflow.shared.guardian.SafeModeRule
import com.vaultflow.shared.guardian.ServiceWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Guardian loop logic with scripted components (deterministic fake clock, real local_* tables). */
class GuardianEngineTest {
    private val t0 = 1_798_000_000_000L

    private fun component(id: ComponentId, healthy: () -> Boolean, vararg rungs: Rung) =
        GuardedComponent(id, { if (healthy()) CheckResult.Ok() else CheckResult.Fail("down", "test") }, rungs.toList())

    @Test
    fun aFailureWhoseDependencyAlsoFailsIsReportedAgainstTheRootCauseOnly() = runBlockingTest {
        val db = createTestDatabase()
        val engine = GuardianEngine(
            database = { db },
            components = listOf(
                component(ComponentId.EVENT_STORE, { false }),
                component(ComponentId.PROJECTIONS, { false }),
                component(ComponentId.REMINDERS, { false }),
                component(ComponentId.DESK_SCHEDULER, { false }),
                component(ComponentId.APPROVALS, { true }),
            ),
            clockNowMs = { t0 },
        )
        val rep = engine.runCycle("test")
        val byId = rep.components.associateBy { it.id }
        assertEquals(null, byId.getValue(ComponentId.EVENT_STORE).rootCause)
        assertEquals(HealthLight.RED, byId.getValue(ComponentId.EVENT_STORE).light)
        for (symptom in listOf(ComponentId.PROJECTIONS, ComponentId.REMINDERS, ComponentId.DESK_SCHEDULER)) {
            assertEquals(ComponentId.EVENT_STORE, byId.getValue(symptom).rootCause, "$symptom")
            assertEquals(HealthLight.YELLOW, byId.getValue(symptom).light)
        }
        assertEquals(listOf("EVENT_STORE"), db.guardianQueries.selectOpenIncidents().executeAsList().map { it.component })
        assertEquals(HealthLight.GREEN, byId.getValue(ComponentId.APPROVALS).light)
        assertEquals("Projections + search index", engine.state.value.components.first { it.id == "PROJECTIONS" }.label)
        assertEquals("Event store", engine.state.value.components.first { it.id == "PROJECTIONS" }.rootCause)
    }

    @Test
    fun healingTheRootRechecksItsDependentsInTheSameCycle() = runBlockingTest {
        val db = createTestDatabase()
        var storeOk = false
        val engine = GuardianEngine(
            database = { db },
            components = listOf(
                component(ComponentId.EVENT_STORE, { storeOk }, Rung(RungKind.RESTART, "reopen") { storeOk = true; RungOutcome.Done }),
                component(ComponentId.PROJECTIONS, { storeOk }),
            ),
            clockNowMs = { t0 },
        )
        val rep = engine.runCycle("test")
        assertTrue(rep.components.all { it.result is CheckResult.Ok })
        assertEquals("reopen", rep.components.first { it.id == ComponentId.EVENT_STORE }.healedBy)
        assertTrue(db.guardianQueries.selectOpenIncidents().executeAsList().isEmpty())
    }

    @Test
    fun ladderRunsInOrderRecordsEveryRungAndNotAvailableRestoreIsTyped() = runBlockingTest {
        val db = createTestDatabase()
        val calls = mutableListOf<String>()
        val engine = GuardianEngine(
            database = { db },
            components = listOf(
                component(
                    ComponentId.APPROVALS, { false },
                    Rung(RungKind.RETRY, "retry") { calls += "retry"; RungOutcome.Done },
                    Rung(RungKind.RESTART, "restart") { calls += "restart"; RungOutcome.Failed("boom") },
                    Rung(RungKind.REBUILD, "rebuild") { calls += "rebuild"; RungOutcome.Done },
                    Rung(RungKind.DEGRADE, "degrade") { calls += "degrade"; RungOutcome.Done },
                    GuardianComponents.restoreNotAvailable(),
                ),
            ),
            clockNowMs = { t0 },
        )
        engine.runCycle("test")
        assertEquals(listOf("retry", "restart", "rebuild", "degrade"), calls)
        val inc = db.guardianQueries.selectOpenIncidents().executeAsList().single()
        assertEquals(
            listOf("retry", "restart(failed:boom)", "rebuild", "degrade", "restore_from_backup(n/a:manual_only:no_backup_service)", "escalate"),
            GuardianEngine.decodeTried(inc.tried),
        )
        assertEquals(GuardianEngine.STATUS_ESCALATED, inc.status)
        assertEquals(5L, inc.step)
        val card = db.vaultFlowQueries.selectActiveWarnings().executeAsList().single()
        assertEquals("guardian" to "APPROVALS", card.kind to card.scope)
        assertEquals("guardian_escalated:down", card.message_code)
        // No ladder spam while escalated; one incident per component.
        engine.runCycle("test")
        assertEquals(4, calls.size)
        assertEquals(1, db.guardianQueries.selectRecentIncidents(10).executeAsList().size)
    }

    @Test
    fun throwingCheckIsAFailureWithAContentFreeFingerprint() = runBlockingTest {
        val db = createTestDatabase()
        val engine = GuardianEngine(
            database = { db },
            components = listOf(GuardedComponent(ComponentId.SYNC, { error("secret text must not leak") }, emptyList())),
            clockNowMs = { t0 },
        )
        engine.runCycle("test")
        val inc = db.guardianQueries.selectOpenIncidents().executeAsList().single()
        assertFalse("secret" in inc.fingerprint + inc.tried + inc.component)
        val health = db.guardianQueries.selectAllHealth().executeAsList().single()
        assertEquals("threw:IllegalStateException", health.last_err)
        assertFalse("secret" in (health.metric_json ?: ""))
        assertEquals(Fingerprint.of(ComponentId.SYNC, "a", "b"), Fingerprint.of(ComponentId.SYNC, "a", "b"))
        assertNotEquals(Fingerprint.of(ComponentId.SYNC, "a", "b"), Fingerprint.of(ComponentId.SYNC, "a", "c"))
    }

    @Test
    fun workSensorHeartbeatMissIsRestartedAndAnUnwatchedServerIsOffNotBroken() = runBlockingTest {
        val db = createTestDatabase()
        var now = t0
        var lastTick: Long? = t0
        val sla = GuardianConfig().slaMs.getValue(ComponentId.WORK_SENSOR)
        val engine = GuardianEngine(
            database = { db },
            components = listOf(
                GuardianComponents.heartbeat(ComponentId.WORK_SENSOR, sla, { lastTick }, restart = { lastTick = now; true }),
                GuardianComponents.service(ComponentId.CHAT_MODEL, ServiceWatch(), healthy = { false }, restart = null, degrade = null, recover = null),
            ),
            clockNowMs = { now },
        )
        assertTrue(engine.runCycle("t").components.first { it.id == ComponentId.WORK_SENSOR }.result is CheckResult.Ok)
        now += sla + 60_000L // sensor loop stalled
        val rep = engine.runCycle("t")
        assertEquals("restart_loop", rep.components.first { it.id == ComponentId.WORK_SENSOR }.healedBy)
        assertTrue(rep.components.first { it.id == ComponentId.CHAT_MODEL }.result is CheckResult.Skipped)
        assertEquals(HealthLight.GREY, rep.components.first { it.id == ComponentId.CHAT_MODEL }.light)
        assertTrue(db.guardianQueries.selectOpenIncidents().executeAsList().isEmpty())
    }

    @Test
    fun staleHeartbeatInLocalHealthMarksTheComponentSuspect() = runBlockingTest {
        val db = createTestDatabase()
        var now = t0
        val engine = GuardianEngine(database = { db }, components = listOf(component(ComponentId.APPROVALS, { true })), clockNowMs = { now })
        engine.runCycle("t")
        now += GuardianConfig().slaMs.getValue(ComponentId.APPROVALS) + 1 // Guardian itself did not run for > SLA
        val c = engine.runCycle("t").components.single()
        assertTrue(c.suspect)
        assertEquals(HealthLight.YELLOW, c.light)
        assertFalse(engine.runCycle("t").components.single().suspect, "fresh heartbeat again")
    }

    @Test
    fun probesAndDeepChecksRunOnlyWhenDue() = runBlockingTest {
        val db = createTestDatabase()
        var now = t0
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        val engine = GuardianEngine(
            database = { db },
            components = listOf(GuardedComponent(ComponentId.PROJECTIONS, { ctx -> seen += ctx.deep to ctx.probes; CheckResult.Ok() }, emptyList())),
            clockNowMs = { now },
        )
        engine.runCycle("t")
        now += 5 * 60_000L
        engine.runCycle("t")
        now += 60 * 60_000L
        engine.runCycle("t")
        now += 7 * 24 * 60 * 60_000L
        engine.runCycle("t")
        assertEquals(listOf(true to true, false to false, false to true, true to true), seen)
    }

    @Test
    fun safeModeAfterTwoFailedStartsInARow() {
        assertFalse(SafeModeRule.shouldEnterSafeMode(0))
        assertFalse(SafeModeRule.shouldEnterSafeMode(1))
        assertTrue(SafeModeRule.shouldEnterSafeMode(2))
        assertTrue(SafeModeRule.shouldEnterSafeMode(5))
    }

    @Test
    fun guardianStateReachesTheSharedUiThroughTheRuntime() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = com.vaultflow.shared.store.VaultFlowRuntime(nodeId = "n_ui", ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined, clockNowMs = { t0 }, openDatabase = { db })
        runtime.start()
        runtime.awaitReady()
        val engine = GuardianEngine(database = { db }, components = listOf(component(ComponentId.APPROVALS, { false })), clockNowMs = { t0 }, onState = runtime::publishGuardian)
        runtime.attachGuardian(engine)
        assertTrue(runtime.uiState.value.guardian.available)
        runtime.guardianRunChecks(deep = false)
        val ui = runtime.uiState.value
        assertEquals(1, ui.guardian.incidents.size)
        assertNotNull(ui.guardian.lastRunAtMs)
        assertTrue(ui.warnings.any { it.kind == "guardian" })
        runtime.guardianRepair(ui.guardian.incidents.single().id)
        assertEquals(1, runtime.uiState.value.guardian.incidents.size, "still broken after [Fix]")
    }
}
