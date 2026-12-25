package com.vaultflow.desk

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.isTraySupported
import com.vaultflow.desk.security.DeskSecurity
import com.vaultflow.desk.security.LockScreen
import com.vaultflow.desk.security.SecurityPanel
import com.vaultflow.desk.sync.DeskSyncService
import com.vaultflow.desk.sync.SyncPanel
import com.vaultflow.shared.security.LockState
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.LocalSensitiveOpenGate
import com.vaultflow.shared.ui.SensitiveOpenGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab

private enum class DeskTab { APP, WORK, VOICE, SCRIPTS, SYNC, SECURITY, RULES }

/**
 * Desk UI shell: main window (shared VaultFlowApp + Desk-only Work tab), tray, hotkey command bar
 * and focus overlay. Closing the main window hides it to the tray (when a tray is available).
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
    onQuit: () -> Unit,
) {
    var mainVisible by remember { mutableStateOf(true) }
    var tab by remember { mutableStateOf(DeskTab.APP) }
    val state by runtime.uiState.collectAsState()
    val barOpen by controller.commandBarOpen.collectAsState()
    val focusState by controller.focus.state.collectAsState()
    val scope = rememberCoroutineScope()
    val intentHandler = remember(runtime, scope) {
        VaultFlowIntentHandler(
            runtime = runtime,
            scope = scope,
            nanoTime = { System.nanoTime() },
            onCaptureLatency = { source, itemId, ms ->
                println("VF_CAPTURE_LAT: SUBMIT_TO_ROW source=$source item_id=$itemId ms=${"%.1f".format(ms)}")
            },
        )
    }
    val trayAvailable = remember { isTraySupported }
    val lockState by security.lock.state.collectAsState()
    val locked = lockState !is LockState.Unlocked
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

    if (trayAvailable) {
        DeskTray(controller, notices, voice, locked = locked, onOpen = { mainVisible = true }, onQuit = onQuit)
    }

    Window(
        onCloseRequest = { if (trayAvailable) mainVisible = false else onQuit() },
        visible = mainVisible,
        title = "VaultFlow Desk",
    ) {
        LaunchedEffect(mainVisible) {
            if (mainVisible) window.toFront()
        }
        if (locked) {
            LockScreen(security.lock)
        } else Column(Modifier.fillMaxSize()) {
            MaterialTheme {
                Surface(tonalElevation = 2.dp) {
                    Row(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(onClick = { tab = DeskTab.APP }) {
                            Text("VaultFlow", fontWeight = if (tab == DeskTab.APP) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = {
                            tab = DeskTab.WORK
                            controller.refreshWork()
                        }) {
                            Text("Work", fontWeight = if (tab == DeskTab.WORK) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = { tab = DeskTab.SCRIPTS }) { // Slice 8d
                            Text("Scripts", fontWeight = if (tab == DeskTab.SCRIPTS) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = {
                            tab = DeskTab.SYNC
                            sync.refresh()
                        }) {
                            Text("Sync", fontWeight = if (tab == DeskTab.SYNC) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = { tab = DeskTab.SECURITY }) {
                            Text("Security", fontWeight = if (tab == DeskTab.SECURITY) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = {
                            tab = DeskTab.RULES
                            controller.refreshWork()
                        }) {
                            Text("Settings · Rules", fontWeight = if (tab == DeskTab.RULES) FontWeight.Bold else FontWeight.Normal)
                        }
                        TextButton(onClick = { controller.openCommandBar() }) { Text("Command bar") }
                        if (voice != null) {
                            TextButton(onClick = { tab = DeskTab.VOICE }) {
                                Text("Voice", fontWeight = if (tab == DeskTab.VOICE) FontWeight.Bold else FontWeight.Normal)
                            }
                            // Slice 10: mic on the Now/app screen. Opens the bar so the recording indicator is visible.
                            Box(Modifier.padding(start = 8.dp, top = 4.dp)) {
                                MicButton(voice, Modifier.pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                        controller.openCommandBar()
                                    }
                                })
                            }
                        }
                        TextButton(onClick = { security.lock.lockNow() }) { Text("Lock") }
                        if (state.guardian.safeMode) {
                            Text("SAFE MODE", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
            when (tab) {
                DeskTab.APP -> CompositionLocalProvider(LocalSensitiveOpenGate provides gate) {
                    VaultFlowApp(state = state, onIntent = { intentHandler.handle(it) })
                }
                DeskTab.WORK -> MaterialTheme { Surface { WorkPanel(controller) } }
                DeskTab.VOICE -> if (voice != null) VoiceTab(voice)
                DeskTab.SCRIPTS -> MaterialTheme { Surface { ScriptsPanel(controller) } }
                DeskTab.SYNC -> MaterialTheme { Surface { SyncPanel(sync, appScope) } }
                DeskTab.SECURITY -> MaterialTheme { Surface { SecurityPanel(security) } }
                DeskTab.RULES -> MaterialTheme { Surface { RulesPanel(controller) } } // Slice 10
            }
        }
    }

    if (barOpen && !locked) CommandBarWindow(controller, notices, voice)
    FocusOverlayWindow(controller.focus, focusState, redacted = locked)
}
