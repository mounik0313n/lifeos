package com.vaultflow.desk

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.UndoPrompt
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntent
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private fun resolveAppDataDir(): File {
    val os = System.getProperty("os.name").lowercase()
    val base = when {
        os.contains("win") -> System.getenv("APPDATA")?.let(::File)
            ?: File(System.getProperty("user.home"), ".vaultflow")
        os.contains("mac") -> File(System.getProperty("user.home"), "Library/Application Support")
        else -> System.getenv("XDG_DATA_HOME")?.let(::File)
            ?: File(System.getProperty("user.home"), ".local/share")
    }
    return File(base, "VaultFlow").apply { mkdirs() }
}

private fun loadOrCreateNodeId(appDataDir: File): String {
    val nodeFile = File(appDataDir, "node_id.txt")
    val existing = if (nodeFile.exists()) nodeFile.readText(Charsets.UTF_8).trim() else ""
    if (NodeId.isValid(existing)) return existing
    val created = NodeId.generate()
    nodeFile.writeText(created, Charsets.UTF_8)
    return created
}

fun main() = application {
    val appDataDir = remember { resolveAppDataDir() }
    val nodeId = remember { loadOrCreateNodeId(appDataDir) }
    val runtime = remember {
        val factory = DesktopDbFactory(baseDir = appDataDir)
        VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { VaultFlowDatabase(factory.createDriver("vaultflow.db")) },
            appLabel = "DESK",
        ).also { it.start() }
    }
    val state by runtime.uiState.collectAsState()
    val scope = rememberCoroutineScope()

    Window(
        onCloseRequest = ::exitApplication,
        title = "VaultFlow Desk",
    ) {
        VaultFlowApp(
            state = state,
            onIntent = { intent ->
                when (intent) {
                    is VaultFlowIntent.SelectTab -> runtime.updateUi { it.copy(selectedTab = intent.tab) }
                    is VaultFlowIntent.CaptureInputChanged -> runtime.updateUi { it.copy(captureInput = intent.text) }
                    is VaultFlowIntent.SubmitCapture -> {
                        val raw = state.captureInput.trim()
                        if (raw.isEmpty()) return@VaultFlowApp
                        val startNs = intent.submitStartNs ?: System.nanoTime()
                        runtime.updateUi { it.copy(captureInput = "") }
                        scope.launch {
                            val handle = runtime.submitCapture(
                                raw = raw,
                                source = intent.source,
                                caps = listOf(CapSource.USER),
                            )
                            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
                            println("VF_CAPTURE_LAT: SUBMIT_TO_ROW source=${intent.source} item_id=${handle.itemId.value} ms=${"%.1f".format(elapsedMs)}")
                            runtime.updateUi {
                                it.copy(
                                    undoPrompt = UndoPrompt(
                                        itemId = handle.itemId,
                                        label = raw.take(32),
                                        createdEventId = handle.createdEventId,
                                        isQueued = handle.isQueued,
                                    ),
                                )
                            }
                        }
                    }
                    is VaultFlowIntent.UndoLast -> {
                        scope.launch {
                            runtime.undoCapture(
                                com.vaultflow.shared.store.CaptureHandle(
                                    captureId = intent.prompt.itemId,
                                    itemId = intent.prompt.itemId,
                                    createdEventId = intent.prompt.createdEventId,
                                    isQueued = intent.prompt.isQueued,
                                ),
                            )
                            runtime.updateUi { it.copy(undoPrompt = null) }
                        }
                    }
                    VaultFlowIntent.DismissUndo -> runtime.updateUi { it.copy(undoPrompt = null) }
                    is VaultFlowIntent.DismissCard -> runtime.dismissCard(intent.cardId)
                }
            },
        )
    }
}
