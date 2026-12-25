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
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
 * `--selftest` runs [DeskSelfTest] instead (always with `--profile <temp dir>`).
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
    val runtime = VaultFlowRuntime(
        nodeId = nodeId,
        ioDispatcher = Dispatchers.IO,
        clockNowMs = clock,
        openDatabase = { VaultFlowDatabase(factory.createDriver(DESK_DB_FILE, security.databaseKey())).also { dbRef[0] = it } },
        appLabel = "DESK",
        deviceAffinity = DESK_AFFINITY,
        onReminderScheduled = reminders::onScheduled,
        onReminderCancelled = reminders::onCancelled,
        brain = brainControl.wiring(external = externalActions),
        retrieval = RetrievalWiring(embedderControl.embedder, embedderControl),
        night = deskNightWiring(profileDir, brainControl, { checkNotNull(dbRef[0]) }, dbKey = security::databaseKey), // Slice 9b (NightDesk.kt)
        selfUpdate = DeskSelfUpdate.wiring(), // Slice 9c: eval-gate sandbox + hourly stage advance
        externalActions = externalActions,
    ).also {
        runtimeRef[0] = it
        it.start()
    }
    appScope.launch { brainControl.initialize() }
    appScope.launch { embedderControl.initialize() }
    // Slice 10: offline voice (whisper.cpp subprocess + Windows SAPI; <profile>/voice.json).
    val voice = DeskVoice(profileDir, runtime, appScope, clock).also { it.start() }
    val controller = DeskController(
        runtime = runtime,
        reminders = reminders,
        settingsStore = settingsStore,
        probe = JnaForegroundWindowProbe(),
        notices = notices,
        scope = appScope,
        clockNowMs = clock,
        voice = voice,
    )
    controller.start()
    val sync = DeskSyncService(
        runtime = runtime,
        nodeId = nodeId,
        settingsStore = DeskSyncSettingsStore(profileDir),
        scope = appScope,
        clockNowMs = clock,
    ).also { s -> Runtime.getRuntime().addShutdownHook(Thread { s.shutdown() }) }
    appScope.launch { sync.start() }

    security.installActivityListener()
    security.startIdleTicker(appScope)

    application {
        DeskApp(runtime, controller, notices, voice, sync, appScope, security, onQuit = {
            sync.shutdown()
            voice.shutdown()
            controller.shutdown()
            brainControl.shutdown()
            embedderControl.shutdown()
            exitApplication()
        })
    }
}
