package com.vaultflow.desk

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberWindowState
import com.vaultflow.desk.security.DeskSecurity
import com.vaultflow.desk.security.LockScreen
import com.vaultflow.desk.security.SecurityPanel
import com.vaultflow.desk.sync.DeskSyncService
import com.vaultflow.desk.sync.SyncPanel
import com.vaultflow.desk.sync.syncDestination
import com.vaultflow.shared.export.ExportService
import com.vaultflow.shared.money.MoneyController
import com.vaultflow.shared.money.MoneyService
import com.vaultflow.shared.money.moneyDestination
import com.vaultflow.shared.security.LockState
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.LocalSensitiveOpenGate
import com.vaultflow.shared.ui.SensitiveOpenGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.vaultflow.shared.ui.ExtraDestination
import com.vaultflow.shared.life.CompanionDashboardFeeds
import com.vaultflow.shared.ui.dashboardDestination
import com.vaultflow.shared.ui.lifeDestination
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.health.HealthController
import com.vaultflow.shared.health.HealthPanel
import com.vaultflow.shared.health.healthDestination
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.NavItem
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfTheme

internal const val DESK_VOICE_ID = "desk-voice"
internal const val DESK_SECURITY_ID = "desk-security"
internal const val DESK_RULES_ID = "desk-rules"

/**
 * Desk UI shell: main window (shared VaultFlowApp with the sidebar, plus Desk-only Work, Scripts, Sync,
 * Rules, Security and Voice destinations), tray, hotkey command bar and focus overlay. Closing the main
 * window hides it to the tray (when a tray is available). The top-bar search entry and Ctrl+K open the
 * command bar.
 * H1: while [DeskSecurity.lock] is locked the main window composes ONLY [LockScreen], the command bar is not
 * shown (the hotkey brings up the lock screen instead), the focus overlay and tray hide titles.
 */
@Composable
internal fun ApplicationScope.DeskApp(
    runtime: VaultFlowRuntime,
    controller: DeskController,
    notices: DeskNotices,
    voice: DeskVoice?,
    sync: DeskSyncService,
    appScope: CoroutineScope,
    security: DeskSecurity,
    profileDir: java.io.File,
    skills: com.vaultflow.shared.ui.SkillsController,
    export: ExportService? = null,
    onQuit: () -> Unit,
) {
    var mainVisible by remember { mutableStateOf(true) }
    val state by runtime.uiState.collectAsState()
    val barOpen by controller.commandBarOpen.collectAsState()
    val focusState by controller.focus.state.collectAsState()
    val scope = rememberCoroutineScope()
    // Health profile + companion (shared screen; quick logs from the capture bar become vitals).
    val health = remember(runtime, appScope) { HealthController(runtime, appScope, { System.currentTimeMillis() }, DESK_AFFINITY) }
    val intentHandler = remember(runtime, scope) {
        VaultFlowIntentHandler(
            runtime = runtime,
            scope = scope,
            healthQuickLog = health::quickLogFromCapture,
            nanoTime = { System.nanoTime() },
            onCaptureLatency = { source, itemId, ms ->
                println("VF_CAPTURE_LAT: SUBMIT_TO_ROW source=$source item_id=$itemId ms=${"%.1f".format(ms)}")
            },
            lifeRoute = { controller.life }, // Life areas: "gym 45 min" in the capture box logs instead of creating a task
        )
    }
    val trayAvailable = remember { isTraySupported }
    val lockState by security.lock.state.collectAsState()
    val locked = lockState !is LockState.Unlocked
    val lockEnabled by security.lock.requireUnlock.collectAsState()
    val gate = remember(security, scope) {
        SensitiveOpenGate { sensitivity, onGranted ->
            scope.launch { if (security.lock.authorizeSensitive(sensitivity)) onGranted() }
        }
    }
    LaunchedEffect(barOpen, locked) {
        if (barOpen && locked) {
            controller.closeCommandBar()
            mainVisible = true
        }
    }
    // H2: safe mode opens on the Repair (Health) screen.
    LaunchedEffect(state.guardian.safeMode) {
        if (state.guardian.safeMode) intentHandler.handle(VaultFlowIntent.SelectTab(VaultFlowTab.HEALTH))
    }
    // Onboarding: 3-minute setup on first run (skippable; Settings → Run setup again). Not in safe mode.
    val onboarding = remember(runtime, controller, sync) { if (state.guardian.safeMode) null else deskOnboarding(runtime, controller, sync, appScope) }
    val windowState = rememberWindowState(size = DpSize(1280.dp, 820.dp))

    if (trayAvailable) {
        DeskTray(controller, notices, voice, locked = locked, onOpen = { mainVisible = true }, onQuit = onQuit)
    }

    val workLifeRef = remember { java.util.concurrent.atomic.AtomicReference<com.vaultflow.shared.guide.WorkLifeScoreSource?>(null) }
    LaunchedEffect(runtime) { workLifeRef.set(runCatching { runtime.workLifeSource() }.getOrNull()) }
    LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; println("VF_STARTUP first_frame_ms=${processUptimeMs()}") }
    val extras = remember(controller, voice, sync, security, skills, health) {
        buildList {
            // Wave 2 dashboard (shared) + health / money / work-life tiles (final audit 2026-12-26: feeds were never passed).
            add(dashboardDestination(LifeUiPreview.DESK_DASH_ID, "Desk", DESK_LIFE_ID, feeds = { controller.life?.let { CompanionDashboardFeeds.all(it) { workLifeRef.get() } }.orEmpty() }) { controller.life })
            add(lifeDestination(DESK_LIFE_ID, "Desk") { controller.life }) // Life areas + Coach (shared LifeScreenHost)
            add(workDestination { WorkPanel(controller) })
            add(healthDestination { HealthPanel(health) }) // Health profile + companion
            add(scriptsDestination { ScriptsPanel(controller) }) // Slice 8d
            add(syncDestination { SyncPanel(sync, appScope) }) // Slice 7b
            add(takeoutDestination(TakeoutDeskModel(runtime, appScope, java.io.File(controller.state.value.settingsPath).absoluteFile.parentFile, notices))) // Offline Google bridge
            add(com.vaultflow.shared.ui.skillsDestination(skills)) // Skill map + guide (2026-12-26)
            add(com.vaultflow.desk.mcp.mcpDestination { com.vaultflow.desk.mcp.McpPanel(profileDir) }) // Local MCP (2026-12-26)
            add(moneyDestination(MoneyController(runtime, { System.currentTimeMillis() }) { db, store -> MoneyService(db, store) })) // Money view
            add(
                ExtraDestination(
                    nav = NavItem(DESK_RULES_ID, "Rules", VfIcons.Flag, group = "Desk"),
                    title = "Rules",
                    subtitle = "When something happens, do something; every action goes through the gates",
                ) {
                    LaunchedEffect(Unit) { controller.refreshWork() }
                    RulesPanel(controller)
                }, // Slice 10 rules engine
            )
            add(
                ExtraDestination(
                    nav = NavItem(DESK_SECURITY_ID, "Security", VfIcons.Shield, group = "Desk"),
                    title = "Security",
                    subtitle = "App lock, sensitive re-auth and the encrypted database key",
                ) { SecurityPanel(security) }, // H1
            )
            if (export != null) add(exportDestination(export, security)) // Readable export
            if (voice != null) {
                add(
                    ExtraDestination(
                        nav = NavItem(DESK_VOICE_ID, "Voice", VfIcons.Mic, group = "Desk"),
                        title = "Voice",
                        subtitle = "Offline speech: whisper.cpp in, Windows SAPI out",
                    ) { VoicePanel(voice) },
                )
            }
            // Short sidebar: Life + More hub pages list everything above (ids unchanged).
            addAll(DeskNav.hubs(map { it.nav.id }.toSet() + DeskNav.alwaysPresent))
        }
    }

    // Today strip on Now: the same WidgetSnapshot the phone widgets render (plan + life read models + WorkSensor focus).
    val todaySummary by androidx.compose.runtime.produceState<com.vaultflow.shared.ui.widget.WidgetSnapshot?>(null, state.nowItems, state.plan, state.goals.habits) {
        while (true) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val now = System.currentTimeMillis()
                    val life = controller.life?.let { com.vaultflow.shared.life.WidgetLifeReader.read(it, now) }
                    com.vaultflow.shared.ui.widget.WidgetSnapshotBuilder.build(runtime.uiState.value, life, now)
                }.getOrNull()
            }
            kotlinx.coroutines.delay(30_000L)
        }
    }

    Window(
        onCloseRequest = { if (trayAvailable) mainVisible = false else onQuit() },
        visible = mainVisible,
        state = windowState,
        title = "VaultFlow",
    ) {
        LaunchedEffect(mainVisible) {
            if (mainVisible) window.toFront()
        }
        if (locked) {
            VfTheme(deskThemeMode(controller)) { LockScreen(security.lock) }
        } else CompositionLocalProvider(LocalSensitiveOpenGate provides gate) {
            VaultFlowApp(
                state = state,
                onIntent = { intentHandler.handle(it) },
                clockNowMs = { System.currentTimeMillis() },
                extraDestinations = extras,
                onCommandEntry = { controller.openCommandBar() },
                initialTheme = remember { deskThemeMode(controller) },
                onThemeChange = { controller.saveTheme(it.name.lowercase()) },
                initialLabs = remember { controller.labs() },
                onLabsChange = { controller.saveLabs(it) }, // desk-settings.json, not an event
                todaySummary = todaySummary,
                onboarding = onboarding,
                sidebar = DeskNav.layout,
                topBarActions = {
                    if (state.guardian.safeMode) VfChip("Safe mode", tone = Tone.DANGER, icon = VfIcons.Shield) // H2
                    if (voice != null) {
                        // Slice 10: mic on the main window. Opens the bar so the recording indicator is visible.
                        MicButton(voice, Modifier.pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                controller.openCommandBar()
                            }
                        })
                    }
                    if (lockEnabled) VfButton("Lock", { security.lock.lockNow() }, kind = ButtonKind.GHOST, icon = VfIcons.Lock, compact = true) // H1; app lock is opt-in (OFF by default)
                },
            )
        }
    }

    if (barOpen && !locked) CommandBarWindow(controller, notices, voice)
    FocusOverlayWindow(controller.focus, focusState, redacted = locked)
}

/** Saved Settings theme (desk-settings.json); dark for new profiles. */
internal fun deskThemeMode(controller: DeskController): ThemeMode =
    runCatching { ThemeMode.valueOf(controller.theme().uppercase()) }.getOrDefault(ThemeMode.DARK)
