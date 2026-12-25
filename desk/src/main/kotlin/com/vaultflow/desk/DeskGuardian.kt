package com.vaultflow.desk

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.vaultflow.shared.guardian.CheckResult
import com.vaultflow.shared.guardian.ComponentId
import com.vaultflow.shared.guardian.GuardedComponent
import com.vaultflow.shared.guardian.GuardianComponents
import com.vaultflow.shared.guardian.GuardianConfig
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.ProbeOutcome
import com.vaultflow.shared.guardian.ProbeRunner
import com.vaultflow.shared.guardian.Rung
import com.vaultflow.shared.guardian.RungKind
import com.vaultflow.shared.guardian.RungOutcome
import com.vaultflow.shared.guardian.SafeModeRule
import com.vaultflow.shared.guardian.DesktopSandbox
import com.vaultflow.shared.guardian.ServiceWatch
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import java.io.File

/**
 * H2 safe-mode start counter (`<profile>/guardian-starts.txt`): incremented before anything else at start,
 * reset to 0 after a clean start. 2 unfinished starts in a row → the next start is safe mode (core only:
 * capture, reminders, view + Repair screen) until the owner presses "Start normally next launch".
 */
internal class DeskStartGuard(profileDir: File, private val threshold: Int = GuardianConfig().safeModeAfterFailedStarts) {
    private val file = File(profileDir, FILE_NAME)

    private fun read(): Int = runCatching { file.readText(Charsets.UTF_8).trim().toInt() }.getOrDefault(0)

    private fun write(n: Int) {
        runCatching { file.writeText("$n", Charsets.UTF_8) }
    }

    /** Call first thing at start. Returns true when this start must be safe mode. */
    fun beginStart(): Boolean {
        val failedBefore = read()
        write(failedBefore + 1)
        return SafeModeRule.shouldEnterSafeMode(failedBefore, threshold)
    }

    fun markCleanStart() = write(0)

    fun failedStarts(): Int = read()

    companion object {
        const val FILE_NAME = "guardian-starts.txt"
    }
}

/** A loopback model server as Guardian sees it on Desk. */
internal class DeskServiceHooks(
    val watch: ServiceWatch,
    val healthy: suspend () -> Boolean,
    val restart: suspend () -> Boolean,
    val degrade: suspend () -> Unit,
    val recover: suspend () -> Unit,
    val roundTrip: (suspend () -> ProbeOutcome)? = null,
)

/** Desk Guardian composition: shared core components + Desk scheduler, work sensor, chat model, embedder. */
internal object DeskGuardian {
    /** Sleep-inclusive monotonic clock for the audit #9 clock-jump guard. */
    fun monotonicMs(): () -> Long =
        if (Platform.isWindows()) {
            { Kernel32.INSTANCE.GetTickCount64() }
        } else {
            { System.nanoTime() / 1_000_000L }
        }

    fun build(
        runtime: VaultFlowRuntime,
        reminders: DeskReminders,
        sensorLastTickMs: () -> Long?,
        restartSensor: (suspend () -> Boolean)?,
        clock: () -> Long,
        safeMode: Boolean,
        chat: DeskServiceHooks?,
        embed: DeskServiceHooks?,
        config: GuardianConfig = GuardianConfig(),
        onSandboxCopied: ((VaultFlowDatabase) -> Unit)? = null,
    ): GuardianEngine {
        val sandbox = DesktopSandbox.factory()
        val probes = ProbeRunner(sandbox, clock, chatProbe = chat?.roundTrip, onSandboxCopied = onSandboxCopied)
        val ports = runtime.guardianPorts()
        val components = buildList {
            addAll(GuardianComponents.core(ports, config, sandbox, probes, rearmReminders = { reminders.rearmAll() }))
            add(deskScheduler(runtime, reminders, clock))
            add(
                GuardianComponents.heartbeat(
                    ComponentId.WORK_SENSOR,
                    config.slaMs.getValue(ComponentId.WORK_SENSOR),
                    lastBeatMs = sensorLastTickMs,
                    restart = restartSensor,
                ),
            )
            chat?.let { add(GuardianComponents.service(ComponentId.CHAT_MODEL, it.watch, it.healthy, it.restart, it.degrade, it.recover)) }
            embed?.let { add(GuardianComponents.service(ComponentId.EMBEDDER, it.watch, it.healthy, it.restart, it.degrade, it.recover)) }
        }
        return GuardianEngine(
            database = { runtime.awaitReady().database },
            components = components,
            clockNowMs = clock,
            config = config,
            probes = probes,
            safeMode = safeMode,
            onState = runtime::publishGuardian,
        )
    }

    /** Every alarm the registry says is armed must have a live in-process timer. */
    private fun deskScheduler(runtime: VaultFlowRuntime, reminders: DeskReminders, clock: () -> Long): GuardedComponent = GuardedComponent(
        id = ComponentId.DESK_SCHEDULER,
        check = {
            val timers = reminders.scheduler?.armed?.value
            if (timers == null) {
                CheckResult.Skipped("not_started")
            } else {
                val db = runtime.awaitReady().database
                val now = clock()
                val registered = db.vaultFlowQueries.selectAllLocalAlarms().executeAsList()
                    .filter { it.os_registered == 1L }
                    .map { it.reminder_id }
                val missing = registered.count { it !in timers }
                if (missing == 0) {
                    CheckResult.Ok(mapOf("timers" to "${timers.size}", "nextInMin" to "${timers.values.minOrNull()?.let { (it - now) / 60_000L } ?: "-"}"))
                } else {
                    CheckResult.Fail("timer_missing", "coroutine_scheduler", mapOf("missing" to "$missing"))
                }
            }
        },
        playbook = listOf(
            GuardianComponents.retry(),
            Rung(RungKind.RESTART, "rearm_all") {
                reminders.rearmAll()
                RungOutcome.Done
            },
        ),
    )
}
