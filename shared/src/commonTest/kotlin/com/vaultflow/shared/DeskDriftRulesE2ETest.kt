package com.vaultflow.shared

import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.engines.WorkTickResult
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleFiring
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ScriptedProbe : ForegroundWindowProbe {
    val queue = ArrayDeque<ForegroundSample?>()
    override fun sample(): ForegroundSample? = queue.removeFirstOrNull()
}

/**
 * Slice 10 Desk drift through the REAL path, faking only the OS probe, the clock and the tray:
 * foreground samples → WorkSensorRunner → WorkSensor → EventStore (`signal.recorded`) → Projector →
 * `signals` → DriftNudgeEngine.detect → bus-only `work.drift` on the [SignalBus] → RulesEngine
 * (condition, mute, cooldown, quiet hours, global budget) → fake tray sink + device-local nudge card.
 */
class DeskDriftRulesE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))
    private val youtube = ForegroundSample("chrome.exe", "Cats - YouTube - Google Chrome", 0)
    private val ide = ForegroundSample("Code.exe", "Main.kt - vaultdemo - Visual Studio Code", 1_000)

    private class Env(
        val db: VaultFlowDatabase,
        val runner: WorkSensorRunner,
        val probe: ScriptedProbe,
        val drift: DriftNudgeEngine,
        val rules: RulesEngine,
        val posted: MutableList<RuleNudge>,
        val firings: Channel<List<RuleFiring>>,
        val job: Job,
        val clock: LongArray,
    )

    private suspend fun env(blockStart: Long, blockEnd: Long, start: Long = blockStart): Env {
        val clock = longArrayOf(start)
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { clock[0] })
        store.append(
            listOf(
                Command.CreateItem(Id("task-1"), ItemSnapshot(kind = "task", title = "Ship rules", projectId = "proj-vf", estimateMin = 90)),
                Command.ProposePlan(
                    day = "2026-12-25",
                    trigger = "manual",
                    blocks = listOf(PlanBlockSnapshot("plan:2026-12-25:task-1", "2026-12-25", blockStart, blockEnd, "task-1", "task", "Ship rules")),
                    supersededBlockIds = emptyList(),
                    notToday = emptyList(),
                ),
            ),
            Actor.USER,
        )
        val settings = DeskSettings()
        val sensor = WorkSensor(store, DeskSettingsCodec.sensorConfig(settings))
        val drift = DriftNudgeEngine(db) { clock[0] }
        val bus = SignalBus()
        val posted = mutableListOf<RuleNudge>()
        val rules = RulesEngine(db, store, { clock[0] }, NudgeSink { posted += it }, DefaultRules.all(settings.driftThresholdMin), deviceAffinity = "desk")
        val firings = Channel<List<RuleFiring>>(Channel.UNLIMITED)
        val job = rules.attach(bus, CoroutineScope(Dispatchers.Unconfined)) { firings.trySend(it) }
        val probe = ScriptedProbe()
        val runner = WorkSensorRunner(probe, sensor, drift, { clock[0] }, driftConfig = { DeskSettingsCodec.driftConfig(settings) }, signalBus = bus)
        return Env(db, runner, probe, drift, rules, posted, firings, job, clock)
    }

    /** One 30 s tick; returns the drift rule outcome if this tick published a drift signal. */
    private suspend fun Env.tick(sample: ForegroundSample?): Pair<WorkTickResult, String?> {
        probe.queue.addLast(sample)
        val r = runner.tick()
        clock[0] += 30_000
        val outcome = r.driftSignal?.let {
            withTimeout(5_000) { firings.receive() }.single { f -> f.ruleId == DefaultRules.DESK_DRIFT }.outcome
        }
        return r to outcome
    }

    private suspend fun Env.ticks(n: Int, sample: ForegroundSample?) = (0 until n).map { tick(sample) }

    @Test
    fun driftBecomesOneBudgetedTrayNudgeAndCardThenCooldown() = runBlockingTest {
        val e = env(ist(10), ist(11, 30))
        assertTrue(e.ticks(10, ide).all { it.second == null }, "on-plan work never drifts")
        val yt = e.ticks(20, youtube)
        val outcomes = yt.mapNotNull { it.second }
        assertEquals(listOf("nudged"), outcomes, "exactly one drift signal after 10 min, and it nudged")
        val signal = yt.last().first.driftSignal!!
        assertEquals(SignalKinds.WORK_DRIFT, signal.signal.kind)
        assertEquals(listOf(CapSource("SENSOR:desk.work")), signal.caps)
        assertEquals(yt.last().first.decision.shouldNudge, false, "legacy direct nudge path is off in rules mode")

        val n = e.posted.single()
        assertEquals("Back to: Ship rules", n.title)
        assertTrue(n.text.startsWith("10 min on youtube"), n.text)
        assertEquals(listOf(n.nudgeId), e.rules.cards().map { it.nudgeId }, "device-local card for Settings → Rules")
        assertEquals(1, e.rules.nudgesToday())
        assertTrue(e.db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().none { it.type.startsWith("action") }, "a nudge writes no events")

        // 10 more minutes: detection window restarts after the nudge, the rule is still cooling down (20 min).
        val more = e.ticks(20, youtube).mapNotNull { it.second }
        assertEquals("cooldown", more.first())
        assertEquals(1, e.posted.size)
        e.ticks(30, youtube) // past the 20-min cooldown → cooldown over → second nudge
        assertEquals(2, e.posted.size)

        e.rules.dismissCard(n.nudgeId)
        assertEquals(1, e.rules.cards().size)
        e.job.cancel()
    }

    @Test
    fun budgetExhaustionSuppressesAndNothingIsPosted() = runBlockingTest {
        val e = env(ist(10), ist(11, 30))
        repeat(3) { e.db.workQueries.insertNudge("other-$it", "2026-12-25", "rule", "rule:upi_large_debit", null, ist(9, it)) }
        val outcomes = e.ticks(22, youtube).mapNotNull { it.second }
        assertTrue(outcomes.isNotEmpty() && outcomes.all { it == "suppressed:budget" }, outcomes.toString())
        assertTrue(e.posted.isEmpty())
        assertTrue(e.rules.cards().isEmpty())
        assertEquals(3, e.rules.nudgesToday())
        e.job.cancel()
    }

    @Test
    fun quietHoursSuppress() = runBlockingTest {
        val e = env(ist(22, 35), ist(23, 30))
        val outcomes = e.ticks(22, youtube).mapNotNull { it.second }
        assertTrue(outcomes.isNotEmpty() && outcomes.all { it == "suppressed:quiet" }, outcomes.toString())
        assertTrue(e.posted.isEmpty())
        assertEquals(0, e.rules.nudgesToday())
        e.job.cancel()
    }

    @Test
    fun stopSuggestingTheRuleOrTheAppSilencesDrift() = runBlockingTest {
        val e = env(ist(10), ist(11, 30))
        e.rules.mute(DefaultRules.DESK_DRIFT)
        assertEquals("muted", e.ticks(21, youtube).mapNotNull { it.second }.first())
        assertTrue(e.posted.isEmpty())
        e.rules.unmute(DefaultRules.DESK_DRIFT)
        e.drift.mute("youtube")
        val after = e.ticks(25, youtube)
        assertTrue(after.all { it.first.driftSignal == null }, "a muted app key never reaches the bus")
        assertNull(e.posted.firstOrNull())
        e.job.cancel()
    }
}
