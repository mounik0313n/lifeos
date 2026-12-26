package com.vaultflow.desk

import androidx.compose.ui.window.application
import com.vaultflow.desk.security.DeskSecurity
import com.vaultflow.desk.security.WindowsCredentialPrompt
import com.vaultflow.desk.security.WindowsDpapi
import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.DeskBrainControl
import com.vaultflow.shared.brain.desk.DeskEmbedderControl
import com.vaultflow.shared.brain.desk.DeskSelfUpdate
import com.vaultflow.shared.brain.desk.EmbedderSettingsStore
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ProcessExternalActions
import com.vaultflow.desk.sync.DeskSyncService
import com.vaultflow.desk.sync.DeskSyncSettingsStore
import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.embed.EmbedderState
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.guardian.ProbeRunner
import com.vaultflow.shared.guardian.ServiceWatch
import com.vaultflow.shared.guardian.WatchedBrainControl
import com.vaultflow.shared.guardian.WatchedEmbedderControl
import java.io.File
import com.vaultflow.shared.export.ExportService
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Desk composition root. Wires: shared [VaultFlowRuntime] (device affinity `desk`) →
 * [DeskReminders] (Flow D on Desk) → [DeskController] (WorkSensor + WorkSensorRunner +
 * DriftNudgeEngine + WorkTimelineService + FocusSession + DeskCommandHandler + global hotkey over
 * the JNA [JnaForegroundWindowProbe]) → [DeskApp] (main window, tray, command bar, focus overlay).
 * Slice 8a+8c: [DeskBrainControl] (local llama.cpp on 127.0.0.1 only, `<profile>/brain.json`) is
 * passed to the runtime as `brain`; the command bar's `/ask` goes through `runAgentRequest`.
 * Slice 9a: [DeskEmbedderControl] (EmbeddingGemma on a SECOND loopback llama-server, `<profile>/embedder.json`)
 * is passed as `retrieval` for semantic Vault search; without it the Vault falls back to keyword + graph.
 * H1: [DeskSecurity] opens the DB with the DPAPI-wrapped raw SQLCipher key (first start rekeys the old
 * dev-passphrase DB in place, backup-verify-delete) and owns the app lock (`--no-lock`: automation only).
 * Slice 9b: Night Mind ([deskNightWiring]: age backup + restore drill, brain session, 23:30–05:00 watcher).
 * Slice 10: [DeskVoice] (whisper.cpp STT as a pinned local subprocess, SAPI TTS via JNA COM, `voice.json`)
 * feeds voice transcripts into the same capture / `runAgentRequest` paths; hotkey hold = push-to-talk.
 * Slice 7b: [DeskSyncService] (LAN sync listener bound to ONE owner-chosen site-local IPv4 interface,
 * OFF until enabled in the Sync tab; QR / code pairing; 15 min / 5 s-after-write / syncNow triggers) is
 * attached to the runtime as its SyncTrigger; Night Mind calls `runtime.syncNow("night_start")`.
 * H2: [DeskStartGuard] (2 unfinished starts → safe mode: core only + Repair screen) and [DeskGuardian]
 * (heartbeats, invariants, sandbox probes, heal ladder; on start + every 5 min). The runtime gets a
 * sleep-inclusive monotonic clock for the audit #9 clock-jump guard.
 * `--selftest` runs [DeskSelfTest] instead (always with `--profile <temp dir>`).
 */
fun main(args: Array<String>) {
    if ("--selftest" in args) exitProcess(DeskSelfTest.run(args))
    // Owner decision 2026-12-26: Local MCP server over stdio (refused unless enabled in Desk -> Local MCP). Never takes
    // the single-instance path: it locks the profile per call, or relays to the running Desk (mcp/DeskMcp.kt).
    if (com.vaultflow.desk.mcp.DeskMcp.FLAG in args) exitProcess(com.vaultflow.desk.mcp.DeskMcp.run(args, DeskProfile.resolve(args)))

    val jvmUpMs = processUptimeMs() // java.base only (the packaged runtime has no java.management)
    val profileDir = DeskProfile.resolve(args)
    SingleInstance.acquireOrExit(profileDir) { exitProcess(it) } // QA-05: one Desk process per profile; before the H2 start guard so a second launch never counts as a failed start
    // ---- H2 guardian: safe-mode start counter (before anything that could crash) ----
    val startGuard = DeskStartGuard(profileDir)
    val safeMode = startGuard.beginStart()
    if (GUARDIAN_CRASH_FLAG in args) error("forced start crash (selftest)") // H2 selftest: a real crashed start
    if (GUARDIAN_MODE_FLAG in args) {
        println("VF_GUARDIAN_MODE=${if (safeMode) "safe" else "normal"}")
        exitProcess(0)
    }
    if (safeMode) println("VF_GUARDIAN: safe mode (failed starts in a row)")
    // ---- end H2 ----
    val nodeId = DeskProfile.loadOrCreateNodeId(profileDir)
    val clock = { System.currentTimeMillis() }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val notices = DeskNotices()
    val reminders = DeskReminders(appScope, clock, notices)
    val factory = DesktopDbFactory(baseDir = profileDir)
    val security = DeskSecurity(
        profileDir = profileDir,
        noLockFlag = "--no-lock" in args || !WindowsDpapi.available,
        prompt = if (WindowsDpapi.available) WindowsCredentialPrompt() else DeskSecurity.NoPrompt,
    )
    val runtimeRef = arrayOfNulls<VaultFlowRuntime>(1)
    val dbRef = arrayOfNulls<VaultFlowDatabase>(1) // Slice 9b: backup service reads the opened DB
    // Slice 8d: EXTERNAL-local allowlist = ONLY the owner's Desk settings (Scripts tab); ships empty.
    val settingsStore = DeskSettingsStore(profileDir)
    val externalActions = ProcessExternalActions { settingsStore.load().settings.scripts }
    val brainControl = DeskBrainControl(
        settings = BrainSettingsStore.loadOrCreate(profileDir),
        manifest = ModelManifest.bundled(),
        brainQueries = { checkNotNull(runtimeRef[0]).awaitReady().database.brainQueries },
        log = { println("VF_BRAIN: $it") },
    ).also { c -> Runtime.getRuntime().addShutdownHook(Thread { c.shutdown() }) }
    val embedderControl = DeskEmbedderControl(
        settings = EmbedderSettingsStore.loadOrCreate(profileDir),
        manifest = ModelManifest.bundled(),
        brainQueries = { checkNotNull(runtimeRef[0]).awaitReady().database.brainQueries },
    ).also { c -> Runtime.getRuntime().addShutdownHook(Thread { c.shutdown() }) }
    val chatWatch = ServiceWatch(onOwnerStart = { runtimeRef[0]?.setBrainDegraded(false) })
    val embedWatch = ServiceWatch(onOwnerStart = { runtimeRef[0]?.setSemanticDegraded(false) })
    val runtime = VaultFlowRuntime(
        nodeId = nodeId,
        ioDispatcher = Dispatchers.IO,
        clockNowMs = clock,
        openDatabase = { VaultFlowDatabase(factory.createDriver(DESK_DB_FILE, security.databaseKey())).also { dbRef[0] = it } },
        appLabel = "DESK",
        engineLog = { line -> if (!line.endsWith("state=OK")) println("VF_APP $line") }, // codes only; OK lines stay quiet
        deviceAffinity = DESK_AFFINITY,
        onReminderScheduled = reminders::onScheduled,
        onReminderCancelled = reminders::onCancelled,
        onRemindersChanged = reminders::reconcile, // audit #4: re-arm after undo / approval / sync
        // H2 safe mode: core only (no brain, no semantic retrieval, no Night Mind).
        brain = if (safeMode) null else brainControl.wiring(external = externalActions).let { BrainWiring(it.planner, it.reader, WatchedBrainControl(brainControl, chatWatch), it.skill) },
        retrieval = if (safeMode) null else RetrievalWiring(embedderControl.embedder, WatchedEmbedderControl(embedderControl, embedWatch)),
        night = if (safeMode) null else deskNightWiring(profileDir, brainControl, { checkNotNull(dbRef[0]) }, dbKey = security::databaseKey), // Slice 9b (NightDesk.kt)
        selfUpdate = if (safeMode) null else DeskSelfUpdate.wiring(), // Slice 9c: eval-gate sandbox + hourly stage advance; H2 safe mode: off
        externalActions = externalActions,
        monotonicMs = DeskGuardian.monotonicMs(), // audit #9
    ).also {
        runtimeRef[0] = it
        it.start()
        it.startAskRelay() // Ask relay (proposed): answer phone asks after each sync + every minute (no-op in safe mode)
    }
    // Local MCP relay (2026-12-26): answers `--mcp` processes while Desk holds the profile lock (DPAPI files, no socket).
    com.vaultflow.desk.mcp.McpRelay.Server(
        profileDir = profileDir,
        enabled = { com.vaultflow.desk.mcp.McpSettingsStore(profileDir).load().enabled },
        ready = runtime::awaitReady,
        clock = clock,
        onHandled = { runtime.refreshState() },
    ).start(appScope)
    // Skill map + guide (2026-12-26): shared Skills screen; the local model may only re-phrase USER-only facts.
    val skills = com.vaultflow.shared.ui.SkillsController(
        scope = appScope,
        ready = runtime::awaitReady,
        clockNowMs = clock,
        phraser = if (safeMode) null else brainControl.executor,
        onChanged = { runtime.refreshState() },
    )
    if (!safeMode) {
        appScope.launch { brainControl.initialize() }
        appScope.launch { embedderControl.initialize() }
    }
    // Slice 10: offline voice (whisper.cpp subprocess + Windows SAPI; <profile>/voice.json). H2 safe mode: off.
    val voice = if (safeMode) null else DeskVoice(profileDir, runtime, appScope, clock, lockState = security.lock.state).also { it.start() } // H1: no voice while locked
    val controller = DeskController(
        runtime = runtime,
        reminders = reminders,
        settingsStore = settingsStore,
        probe = JnaForegroundWindowProbe(),
        notices = notices,
        scope = appScope,
        clockNowMs = clock,
        voice = voice,
        safeMode = safeMode,
    )
    controller.start()
    val sync = DeskSyncService(
        runtime = runtime,
        nodeId = nodeId,
        settingsStore = DeskSyncSettingsStore(profileDir),
        scope = appScope,
        clockNowMs = clock,
        // 6-digit pairing: announce _vaultflow._tcp on the bound LAN interface while "Pair a phone" is open.
        announcer = { ip, port -> com.vaultflow.desk.sync.MdnsAnnouncer.start(ip, port, nodeId, com.vaultflow.desk.sync.DeskSyncService.defaultDeskName()) },
    ).also { s -> Runtime.getRuntime().addShutdownHook(Thread { s.shutdown() }) }
    appScope.launch { sync.start() }

    security.installActivityListener()
    security.startIdleTicker(appScope)
    // ---- H2 guardian ----
    val guardian = DeskGuardian.build(
        runtime = runtime,
        reminders = reminders,
        sensorLastTickMs = { controller.lastTickAtMs },
        restartSensor = { controller.restartSensor() },
        clock = clock,
        safeMode = safeMode,
        chat = if (safeMode) null else DeskServiceHooks(
            watch = chatWatch,
            healthy = { brainControl.idleUnloaded || brainControl.executor.health() }, // wave 2: idle unload is on purpose
            restart = { brainControl.start().server == ServerStatus.READY },
            degrade = { runtime.setBrainDegraded(true) },
            recover = { runtime.setBrainDegraded(false) },
            roundTrip = { ProbeRunner.llmRoundTrip(brainControl.executor) { chatWatch.wanted && brainControl.executor.health() } },
        ),
        embed = if (safeMode) null else DeskServiceHooks(
            watch = embedWatch,
            healthy = { embedderControl.embedder.health() },
            restart = { embedderControl.start().state == EmbedderState.READY },
            degrade = { runtime.setSemanticDegraded(true) },
            recover = { runtime.setSemanticDegraded(false) },
        ),
    )
    runtime.attachGuardian(guardian, onLeaveSafeMode = { startGuard.markCleanStart() })
    guardian.start(appScope)
    appScope.launch {
        // Clean start = DB open + reminders armed + first Guardian cycle done. Safe mode stays until the owner leaves it.
        runtime.awaitOpened() // laptop-bugfixes: also after a failed open + Retry
        val first = guardian.state.first { it.lastRunAtMs != null }
        println("VF_GUARDIAN: first_cycle ms=${first.lastDurationMs} components=${first.components.size} open_incidents=${first.incidents.size} safe_mode=$safeMode")
        if (!safeMode) startGuard.markCleanStart()
    }
    // ---- end H2 ----

    println("VF_STARTUP jvm_ms=$jvmUpMs init_ms=${processUptimeMs()}")
    application {
        DeskApp(runtime, controller, notices, voice, sync, appScope, security, profileDir, skills, export = ExportService.forProfile(profileDir, File(profileDir, DESK_DB_FILE), security::databaseKey), onQuit = {
            sync.shutdown()
            voice?.shutdown()
            controller.shutdown()
            brainControl.shutdown()
            embedderControl.shutdown()
            exitApplication()
        })
    }
}

/** H2 selftest flags: a start that crashes right after the counter, and one that only reports the mode. */
internal const val GUARDIAN_CRASH_FLAG = "--guardian-crash-start"
internal const val GUARDIAN_MODE_FLAG = "--guardian-print-mode"

/** Milliseconds since this process started (ProcessHandle is in java.base), or -1 if the OS does not say. */
internal fun processUptimeMs(): Long =
    ProcessHandle.current().info().startInstant().map { System.currentTimeMillis() - it.toEpochMilli() }.orElse(-1L)
