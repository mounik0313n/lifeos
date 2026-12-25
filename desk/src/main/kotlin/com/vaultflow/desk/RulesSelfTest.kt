package com.vaultflow.desk

import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.connectors.UpiNotificationParser
import com.vaultflow.shared.connectors.UpiParseResult
import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleFiring
import com.vaultflow.shared.rules.RuleNudge
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private class QueueProbe : ForegroundWindowProbe {
    val queue = ArrayDeque<ForegroundSample?>()
    override fun sample(): ForegroundSample? = queue.removeFirstOrNull()
}

/**
 * `--selftest --phase rules` (Slice 10): on the real file DB of a temp profile, synthetic foreground
 * samples drive the real WorkSensor → `signal.recorded` → drift detection → SignalBus → RulesEngine,
 * on a fixed synthetic day (2026-12-26 IST). Checks: one tray nudge + card at 10 min, cooldown, budget
 * exhaustion → suppressed, quiet hours → suppressed, UPI parser drops OTP. Prints outcomes only.
 */
internal fun runRulesSelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    fun ist(h: Int, m: Int = 0) = java.time.LocalDateTime.of(2026, 12, 26, h, m).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant().toEpochMilli()
    val clock = longArrayOf(ist(10))
    val store = EventStore(db, node = nodeId, clockNowMs = { clock[0] }, ioDispatcher = Dispatchers.IO)
    store.append(
        listOf(
            Command.CreateItem(Id("rules-selftest-task"), ItemSnapshot(kind = "task", title = "Selftest focus", projectId = "proj-selftest", estimateMin = 60)),
            Command.CreateItem(Id("rules-selftest-late"), ItemSnapshot(kind = "task", title = "Late focus", projectId = "proj-selftest", estimateMin = 60)),
            Command.ProposePlan(
                "2026-12-26", "manual",
                listOf(
                    PlanBlockSnapshot("plan:2026-12-26:rules-selftest-task", "2026-12-26", ist(10), ist(11), "rules-selftest-task", "task", "Selftest focus"),
                    PlanBlockSnapshot("plan:2026-12-26:rules-selftest-late", "2026-12-26", ist(22, 40), ist(23, 30), "rules-selftest-late", "task", "Late focus"),
                ),
                emptyList(), emptyList(),
            ),
        ),
        Actor.USER,
    )
    val settings = DeskSettings()
    val probe = QueueProbe()
    val bus = SignalBus()
    val posted = CopyOnWriteArrayList<RuleNudge>()
    val engine = RulesEngine(db, store, { clock[0] }, NudgeSink { posted += it }, DefaultRules.all(settings.driftThresholdMin), deviceAffinity = DESK_AFFINITY)
    val firings = Channel<List<RuleFiring>>(Channel.UNLIMITED)
    val job = engine.attach(bus, CoroutineScope(Dispatchers.Unconfined)) { firings.trySend(it) }
    val runner = WorkSensorRunner(
        probe = probe,
        sensor = WorkSensor(store, DeskSettingsCodec.sensorConfig(settings)),
        drift = DriftNudgeEngine(db) { clock[0] },
        clockNowMs = { clock[0] },
        driftConfig = { DeskSettingsCodec.driftConfig(settings) },
        signalBus = bus,
    )
    suspend fun run(n: Int): List<String> = (0 until n).mapNotNull {
        probe.queue.addLast(ForegroundSample("chrome.exe", "Clip - YouTube - Google Chrome", 0))
        val r = runner.tick()
        clock[0] += 30_000
        r.driftSignal?.let { withTimeout(5_000) { firings.receive() }.single { f -> f.ruleId == DefaultRules.DESK_DRIFT }.outcome }
    }
    val first = run(20)
    val nudgeOk = first == listOf("nudged") && posted.size == 1 && engine.cards().size == 1
    val cooldownOk = run(20).firstOrNull() == "cooldown" && posted.size == 1
    repeat(3) { db.workQueries.insertNudge("rules-selftest-fill-$it", "2026-12-26", "rule", "rule:selftest", null, clock[0]) }
    val budget = run(40)
    val budgetOk = budget.isNotEmpty() && budget.all { it == "suppressed:budget" || it == "cooldown" } &&
        "suppressed:budget" in budget && posted.size == 1
    clock[0] = ist(22, 45)
    val quiet = run(22)
    val quietOk = quiet.isNotEmpty() && quiet.all { it == "suppressed:quiet" } && posted.size == 1
    val otp = UpiNotificationParser.parse(RawNotification("com.google.android.apps.messaging", "AD-DEMO", "918273 is your OTP for Rs 500 at DEMOSHOP", clock[0], "st"))
    val otpOk = otp == UpiParseResult.DroppedSensitive
    job.cancel()
    val ok = nudgeOk && cooldownOk && budgetOk && quietOk && otpOk
    println(
        "DESK_SELFTEST_RULES=${if (ok) "PASS" else "FAIL"} nudge=$nudgeOk cooldown=$cooldownOk budget=$budgetOk quiet=$quietOk " +
            "otp_dropped=$otpOk rules=${engine.rules.size} posted=${posted.size} nudges_today=${engine.nudgesToday(ist(23))}",
    )
    if (ok) 0 else 1
}
