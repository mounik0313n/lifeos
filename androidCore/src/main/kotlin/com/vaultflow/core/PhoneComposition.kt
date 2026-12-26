package com.vaultflow.core

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.guardian.EngineStarter
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.guardian.GuardianComponents
import com.vaultflow.shared.guardian.GuardianConfig
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.GuardianReport
import com.vaultflow.shared.guardian.SafeModeRule
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.sync.PhoneSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Phone composition root for the post-5a services (sync over LINK §9, connectors → SignalBus → rules
 * §10, Guardian §14). Built once the runtime and ReminderEngine are ready. In Guardian safe mode only
 * the core (capture, reminders, view, Guardian + Repair) runs: no sync, connectors or rules.
 */
class PhoneComposition(
    private val app: Context,
    val runtime: VaultFlowRuntime,
    nodeId: String,
    private val reminders: ReminderEngine,
    private val scope: CoroutineScope,
    val safeMode: Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val pipes = LinkPipeConnection(app)
    val sync = PhoneSyncService(runtime, nodeId, pipes, scope, clock)
    val bus = SignalBus()

    /** Robustness audit 2026-12-26: each engine starts on its own; `VF_APP ENGINE id=<id> state=<..> reason=<Class>`. */
    val engines = EngineStarter { Log.i("VF_APP", it) }

    @Volatile var connectors: ConnectorService? = null
        private set

    /** Null when the rules engine failed to start (see [engines]); callers must handle it. */
    @Volatile var rules: RulesEngine? = null
        private set

    /** Life areas + Coach (null until the DB is ready, or when it failed to start; medication reminders arm here: affinity "phone"). */
    @Volatile var life: LifeHub? = null
        private set

    val guardian: GuardianEngine = run {
        // Device pass 2026-12-26: the phone cycle is a 15-min WorkManager job that Doze often defers, so a 15-min SLA
        // flagged every part "Slow · not responding lately" after any gap. Stale = 3 missed periods on the phone.
        val config = GuardianConfig().let { d -> d.copy(slaMs = d.slaMs.mapValues { (_, v) -> maxOf(v, PHONE_MIN_SLA_MS) }) }
        val core = GuardianComponents.core(
            runtime.guardianPorts(), config, sandbox = null, probes = null,
            rearmReminders = { reminders.rearmAll(clock()) }, // §7 re-arm playbook rung
            syncWired = true,
        )
        GuardianEngine({ runtime.awaitReady().database }, core, clock, config, safeMode = safeMode, onState = runtime::publishGuardian)
    }

    /** DB and reminders are already up (the caller awaited them): from here on every engine is optional. */
    suspend fun start() {
        val ready = runtime.awaitReady()
        engines.start("guardian") { runtime.attachGuardian(guardian, onLeaveSafeMode = { PhoneStartGuard(app).markCleanStart() }) }
        connectors = engines.start("connectors") { ConnectorService(ready.database, ready.eventStore, clock, listOf(AndroidDeviceConnector(app)), bus, recordPayments = false) }
        rules = engines.start("rules") {
            RulesEngine(ready.database, ready.eventStore, clock, AndroidNudgeSink(app), DefaultRules.ALL + CoachRules.ALL, deviceAffinity = "phone", onStateChanged = { runtime.refreshState() })
        }
        life = engines.start("life") {
            LifeHub(
                ready.database, ready.eventStore, clock, "phone",
                onReminderScheduled = { id, at -> scope.launch { reminders.armSingle(id, at, alarmClock = true) } },
                onReminderCancelled = { id -> scope.launch { reminders.disarm(id) } },
            )
        }
        if (safeMode) {
            engines.skip("rules_attach", "safe_mode")
            engines.skip("sync", "safe_mode")
        } else {
            rules?.let { r -> engines.start("rules_attach") { r.attach(bus, scope) } }
            scope.launch { engines.startSuspend("sync") { sync.start() } }
        }
        engines.start("guardian_schedule") { GuardianWorker.schedule(app) }
        engines.start("night_review_schedule") { NightReviewWorker.schedule(app) } // overnight day review on its own
        if (!safeMode) engines.start("rule_alarm") { rearmRuleAlarm() } // time rules on time (also re-armed on boot via app start)
        // markCleanStart runs in VaultFlowApplication once the DB + reminders are OK, even if an engine here failed:
        // otherwise one engine bug would put the phone into safe mode on the next start.
    }

    /** One periodic cycle (GuardianWorker, every 15 min): Guardian checks + heal, rules time tick, device pull, coach tick. */
    suspend fun periodic(trigger: String): GuardianReport {
        val report = guardian.runCycle(trigger)
        if (!safeMode) {
            runCatching { connectors?.pullAll() }
            runCatching { ruleTimeTick() }
            runCatching { life?.tick(rules) } // coach: missed-dose / evening / weekly cards + budgeted nudges
            runCatching { runtime.guideTick(AndroidNudgeSink(app)) } // GUIDE routines (DEVICE-PENDING)
        }
        return report
    }

    /** Time rules: evaluate now, then arm the wake-up for the next time rule ([RuleTimeAlarm]). */
    suspend fun ruleTimeTick() {
        if (safeMode) return
        runCatching { rules?.onTimeTick() }
        rearmRuleAlarm()
    }

    fun rearmRuleAlarm() = RuleTimeAlarm.arm(app, rules?.let { runCatching { it.nextTimeTriggerAt() }.getOrNull() })
}

private const val PHONE_MIN_SLA_MS = 45L * 60_000L

/** H2 safe-mode start counter (device-local prefs): 2 unfinished starts in a row → safe mode. */
class PhoneStartGuard(context: Context) {
    private val prefs = context.getSharedPreferences("vaultflow_guardian", Context.MODE_PRIVATE)

    fun beginStart(threshold: Int = GuardianConfig().safeModeAfterFailedStarts): Boolean {
        val failedBefore = prefs.getInt(KEY, 0)
        prefs.edit(commit = true) { putInt(KEY, failedBefore + 1) }
        return SafeModeRule.shouldEnterSafeMode(failedBefore, threshold)
    }

    fun markCleanStart() = prefs.edit { putInt(KEY, 0) }

    fun failedStarts(): Int = prefs.getInt(KEY, 0)

    private companion object {
        const val KEY = "unfinished_starts"
    }
}
