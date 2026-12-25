package com.vaultflow.desk

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.CaptureHandle
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.UndoPrompt
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntent
import java.io.File
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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

private fun runSelfTest(profileDir: File, phase: Int): Int {
    profileDir.mkdirs()
    val dbFile = File(profileDir, "vaultflow.db")
    val nodeId = loadOrCreateNodeId(profileDir)
    val factory = DesktopDbFactory(baseDir = profileDir)
    val driver = factory.createDriver("vaultflow.db")
    return try {
        val db = VaultFlowDatabase(driver)
        val store = EventStore(
            database = db,
            node = nodeId,
            clockNowMs = { System.currentTimeMillis() },
            ioDispatcher = Dispatchers.IO,
        )
        when (phase) {
            1 -> {
                runBlocking {
                    CaptureHandler(store, clockNowMs = { System.currentTimeMillis() })
                        .capture("vf desk selftest tomorrow", source = "desk_selftest", caps = listOf(CapSource.USER))
                }
                val ok = dbFile.exists() && db.vaultFlowQueries.selectActiveItems().executeAsList().isNotEmpty()
                println("DESK_SELFTEST_PHASE1=${if (ok) "PASS" else "FAIL"} db=${dbFile.absolutePath}")
                if (ok) 0 else 1
            }
            2 -> {
                val items = db.vaultFlowQueries.selectActiveItems().executeAsList()
                val found = items.any { it.title == "vf desk selftest" }
                val events = store.readAllRawEvents()
                val ok = dbFile.exists() && found && events.size >= 2
                println("DESK_SELFTEST_PHASE2=${if (ok) "PASS" else "FAIL"} items=${items.size} events=${events.size} db=${dbFile.absolutePath}")
                if (ok) 0 else 1
            }
            else -> {
                println("DESK_SELFTEST=FAIL unknown phase=$phase")
                1
            }
        }
    } catch (t: Throwable) {
        println("DESK_SELFTEST=FAIL ${t::class.simpleName}: ${t.message}")
        1
    } finally {
        runCatching { driver.close() }
    }
}

fun main(args: Array<String>) {
    if ("--selftest" in args) {
        val profileIdx = args.indexOf("--profile")
        val profileDir = if (profileIdx >= 0 && profileIdx + 1 < args.size) {
            File(args[profileIdx + 1])
        } else {
            resolveAppDataDir()
        }
        val phaseIdx = args.indexOf("--phase")
        val phase = if (phaseIdx >= 0 && phaseIdx + 1 < args.size) {
            args[phaseIdx + 1].toIntOrNull() ?: 1
        } else {
            1
        }
        exitProcess(runSelfTest(profileDir, phase))
    }

    application {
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
                                    CaptureHandle(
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
}
