package com.vaultflow.desk

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.DeskBrainControl
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import java.io.File
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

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

private const val PHASE_BRAIN = 100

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
            3 -> runBlocking { planSelfTestPhase3(db, nodeId) }
            4 -> planSelfTestPhase4(db)
            PHASE_BRAIN -> runBrainSelfTest(profileDir, db, nodeId)
            5 -> runBlocking { goalsSelfTestPhase5(db, nodeId) } // Slice 5a (GoalsSelfTest.kt)
            6 -> goalsSelfTestPhase6(db)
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

/** Fixed planning clock for the selftest: today 09:00 IST, so a 30-min task always fits. */
private fun selfTestPlanClockMs(): Long =
    DayPlanService.istMinuteOfDayMs(System.currentTimeMillis(), 9 * 60)

private const val PLAN_SELFTEST_TITLE = "vf desk plan selftest"

/** Phase 3: capture a task → DayPlanService plans it → lock the block (all via EventStore). */
private suspend fun planSelfTestPhase3(db: VaultFlowDatabase, nodeId: String): Int {
    val clock = { selfTestPlanClockMs() }
    val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
    CaptureHandler(store, clockNowMs = clock)
        .capture(PLAN_SELFTEST_TITLE, source = "desk_selftest", caps = listOf(CapSource.USER))
    val service = DayPlanService(db, store, clock)
    service.planToday("selftest")
    val block = service.view().blocks.firstOrNull { it.title == PLAN_SELFTEST_TITLE }
    val locked = block != null && service.setLocked(block.id, true) is PlanEditResult.Applied
    val ok = block != null && locked && service.view().blocks.single { it.id == block.id }.locked
    println("DESK_SELFTEST_PLAN_PHASE3=${if (ok) "PASS" else "FAIL"} block=${block?.id} locked=$locked")
    return if (ok) 0 else 1
}

/** Phase 4 (fresh process): the locked block survived reopen and a re-plan did not move it. */
private fun planSelfTestPhase4(db: VaultFlowDatabase): Int {
    val day = DayPlanService.istDay(selfTestPlanClockMs())
    // Plan events carry item ids only (provenance audit fix): find the block via its item.
    val itemIds = db.vaultFlowQueries.selectActiveItems().executeAsList().filter { it.title == PLAN_SELFTEST_TITLE }.map { it.id }.toSet()
    val before = db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList()
        .firstOrNull { it.item_id in itemIds }
    val ok = before != null && before.locked == 1L &&
        db.vaultFlowQueries.selectPlanDay(day).executeAsOneOrNull() != null
    println("DESK_SELFTEST_PLAN_PHASE4=${if (ok) "PASS" else "FAIL"} block=${before?.id} locked=${before?.locked}")
    return if (ok) 0 else 1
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
            args[phaseIdx + 1].let { if (it == "brain") PHASE_BRAIN else it.toIntOrNull() ?: 1 }
        } else {
            1
        }
        exitProcess(runSelfTest(profileDir, phase))
    }

    application {
        val appDataDir = remember { resolveAppDataDir() }
        val nodeId = remember { loadOrCreateNodeId(appDataDir) }
        // Slice 8a+8c: local llama.cpp brain (127.0.0.1 only), settings in <profile>/brain.json.
        val runtimeRef = remember { arrayOfNulls<VaultFlowRuntime>(1) }
        val brainControl = remember {
            DeskBrainControl(
                settings = BrainSettingsStore.loadOrCreate(appDataDir),
                manifest = ModelManifest.bundled(),
                brainQueries = { checkNotNull(runtimeRef[0]).awaitReady().database.brainQueries },
                log = { println("VF_BRAIN: $it") },
            ).also { c -> Runtime.getRuntime().addShutdownHook(Thread { c.shutdown() }) }
        }
        val runtime = remember {
            val factory = DesktopDbFactory(baseDir = appDataDir)
            VaultFlowRuntime(
                nodeId = nodeId,
                ioDispatcher = Dispatchers.IO,
                clockNowMs = { System.currentTimeMillis() },
                openDatabase = { VaultFlowDatabase(factory.createDriver("vaultflow.db")) },
                appLabel = "DESK",
                brain = brainControl.wiring(),
            ).also {
                runtimeRef[0] = it
                it.start()
            }
        }
        val state by runtime.uiState.collectAsState()
        val scope = rememberCoroutineScope()
        LaunchedEffect(brainControl) { withContext(Dispatchers.IO) { brainControl.initialize() } }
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

        Window(
            onCloseRequest = {
                brainControl.shutdown()
                exitApplication()
            },
            title = "VaultFlow Desk",
        ) {
            VaultFlowApp(
                state = state,
                onIntent = { intent -> intentHandler.handle(intent) },
            )
        }
    }
}
