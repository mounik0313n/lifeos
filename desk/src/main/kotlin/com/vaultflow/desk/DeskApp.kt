package com.vaultflow.desk

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.isTraySupported
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntentHandler

private enum class DeskTab { APP, WORK }

/**
 * Desk UI shell: main window (shared VaultFlowApp + Desk-only Work tab), tray, hotkey command bar
 * and focus overlay. Closing the main window hides it to the tray (when a tray is available).
 */
@Composable
internal fun ApplicationScope.DeskApp(
    runtime: VaultFlowRuntime,
    controller: DeskController,
    notices: DeskNotices,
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

    if (trayAvailable) {
        DeskTray(controller, notices, onOpen = { mainVisible = true }, onQuit = onQuit)
    }

    Window(
        onCloseRequest = { if (trayAvailable) mainVisible = false else onQuit() },
        visible = mainVisible,
        title = "VaultFlow Desk",
    ) {
        LaunchedEffect(mainVisible) {
            if (mainVisible) window.toFront()
        }
        Column(Modifier.fillMaxSize()) {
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
                        TextButton(onClick = { controller.openCommandBar() }) { Text("Command bar") }
                    }
                }
            }
            when (tab) {
                DeskTab.APP -> VaultFlowApp(state = state, onIntent = { intentHandler.handle(it) })
                DeskTab.WORK -> MaterialTheme { Surface { WorkPanel(controller) } }
            }
        }
    }

    if (barOpen) CommandBarWindow(controller, notices)
    FocusOverlayWindow(controller.focus, focusState)
}
