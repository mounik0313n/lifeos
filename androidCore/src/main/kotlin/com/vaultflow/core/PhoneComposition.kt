package com.vaultflow.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.SignalBus
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.guardian.GuardianComponents
import com.vaultflow.shared.guardian.GuardianConfig
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.GuardianReport
import com.vaultflow.shared.guardian.SafeModeRule
import com.vaultflow.shared.life.CoachRules
import com.vaultflow.shared.life.LifeHub
import com.vaultflow.shared.rules.DefaultRules
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge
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
    lateinit var connectors: ConnectorService
        private set
    lateinit var rules: RulesEngine
        private set

    /** Life areas + Coach (null until the DB is ready; medication reminders arm here: affinity "phone"). */
    @Volatile var life: LifeHub? = null
        private set

    val guardian: GuardianEngine = run {
        val config = GuardianConfig()
        val core = GuardianComponents.core(
            runtime.guardianPorts(), config, sandbox = null, probes = null,
            rearmReminders = { reminders.rearmAll(clock()) }, // §7 re-arm playbook rung
            syncWired = true,
        )
        GuardianEngine({ runtime.awaitReady().database }, core, clock, config, safeMode = safeMode, onState = runtime::publishGuardian)
    }

    suspend fun start() {
        val ready = runtime.awaitReady()
        runtime.attachGuardian(guardian, onLeaveSafeMode = { PhoneStartGuard(app).markCleanStart() })
        connectors = ConnectorService(ready.database, ready.eventStore, clock, listOf(AndroidDeviceConnector(app)), bus)
        rules = RulesEngine(ready.database, ready.eventStore, clock, AndroidNudgeSink(app), DefaultRules.ALL + CoachRules.ALL, deviceAffinity = "phone", onStateChanged = { runtime.refreshState() })
        life = LifeHub(
            ready.database, ready.eventStore, clock, "phone",
            onReminderScheduled = { id, at -> scope.launch { reminders.armSingle(id, at, alarmClock = true) } },
            onReminderCancelled = { id -> scope.launch { reminders.disarm(id) } },
        )
        if (!safeMode) {
            rules.attach(bus, scope)
            scope.launch { runCatching { sync.start() } }
        }
        GuardianWorker.schedule(app)
        PhoneStartGuard(app).markCleanStart()
    }

    /** One periodic cycle (GuardianWorker, every 15 min): Guardian checks + heal, rules time tick, device pull, coach tick. */
    suspend fun periodic(trigger: String): GuardianReport {
        val report = guardian.runCycle(trigger)
        if (!safeMode) {
            runCatching { connectors.pullAll() }
            runCatching { rules.onTimeTick() }
            runCatching { life?.tick(rules) } // coach: missed-dose / evening / weekly cards + budgeted nudges
            runCatching { runtime.guideTick(AndroidNudgeSink(app)) } // GUIDE routines (DEVICE-PENDING)
        }
        return report
    }
}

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

/** Rules nudges → a low-importance notification (global budget/quiet hours/cooldown enforced in shared). */
class AndroidNudgeSink(private val context: Context) : NudgeSink {
    override fun post(nudge: RuleNudge) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nudges", NotificationManager.IMPORTANCE_DEFAULT))
        val id = nudge.nudgeId.hashCode()
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(nudge.title)
            .setContentText(nudge.text)
            .setAutoCancel(true)
            // §10 "Stop suggesting this" → RulesEngine.mute(ruleId) via the non-exported NudgeActionReceiver.
            .addAction(0, context.getString(R.string.nudge_stop_suggesting), NudgeActionReceiver.stopIntent(context, nudge.ruleId, id))
            .build()
        runCatching { nm.notify(id, n) }
        Log.i("VF_RULES", "NUDGE rule=${nudge.ruleId}") // id only, never the text
    }

    private companion object {
        const val CHANNEL = "vf_nudges"
    }
}
