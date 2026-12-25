package com.vaultflow.desk

import androidx.compose.ui.window.application
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Desk composition root. Wires: shared [VaultFlowRuntime] (device affinity `desk`) →
 * [DeskReminders] (Flow D on Desk) → [DeskController] (WorkSensor + WorkSensorRunner +
 * DriftNudgeEngine + WorkTimelineService + FocusSession + DeskCommandHandler + global hotkey over
 * the JNA [JnaForegroundWindowProbe]) → [DeskApp] (main window, tray, command bar, focus overlay).
 * `--selftest` runs [DeskSelfTest] instead (always with `--profile <temp dir>`).
 * Desk opens no network listener or outbound connection in this slice.
 */
fun main(args: Array<String>) {
    if ("--selftest" in args) exitProcess(DeskSelfTest.run(args))

    val profileDir = DeskProfile.resolve(args)
    val nodeId = DeskProfile.loadOrCreateNodeId(profileDir)
    val clock = { System.currentTimeMillis() }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val notices = DeskNotices()
    val reminders = DeskReminders(appScope, clock, notices)
    val factory = DesktopDbFactory(baseDir = profileDir)
    val runtime = VaultFlowRuntime(
        nodeId = nodeId,
        ioDispatcher = Dispatchers.IO,
        clockNowMs = clock,
        openDatabase = { VaultFlowDatabase(factory.createDriver("vaultflow.db")) },
        appLabel = "DESK",
        deviceAffinity = DESK_AFFINITY,
        onReminderScheduled = reminders::onScheduled,
        onReminderCancelled = reminders::onCancelled,
    ).also { it.start() }
    val controller = DeskController(
        runtime = runtime,
        reminders = reminders,
        settingsStore = DeskSettingsStore(profileDir),
        probe = JnaForegroundWindowProbe(),
        notices = notices,
        scope = appScope,
        clockNowMs = clock,
    )
    controller.start()

    application {
        DeskApp(runtime, controller, notices, onQuit = {
            controller.shutdown()
            exitApplication()
        })
    }
}
