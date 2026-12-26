package com.vaultflow.desk

import com.vaultflow.desk.security.SecuritySelfTest
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.engines.DeskSettings
import com.vaultflow.shared.engines.DeskSettingsCodec
import com.vaultflow.shared.engines.DriftNudgeEngine
import com.vaultflow.shared.engines.ForegroundSample
import com.vaultflow.shared.engines.ForegroundWindowProbe
import com.vaultflow.shared.engines.HotkeyParser
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkSensor
import com.vaultflow.shared.engines.WorkSensorRunner
import com.vaultflow.shared.engines.WorkTimelineService
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * `--selftest --profile <dir> --phase N` (always a temp profile; never the real one).
 * 1/2 capture + reopen · 3/4 plan + lock + reopen (Slice 5b) · 5/6 goals (Slice 5a, GoalsSelfTest.kt) ·
 * 7 real JNA probe + hotkey register/unregister (prints lengths/hashes only, never titles) ·
 * 8 Desk reminders + work sensor on the real file DB · 9 fresh process: persisted + missed-once ·
 * `brain` real local-model round trip (Slice 8a+8c, BrainSelfTest.kt) ·
 * `evals` Slice 9c golden + safety suites against the real local model (EvalSelfTest.kt) ·
 * `vault` real EmbeddingGemma indexing + hybrid retrieval eval + Reflex calibration (Slice 9a, VaultSelfTest.kt;
 * `--with-chat` also loads the chat model to measure VRAM side by side) ·
 * `night` real Night Mind run + backup + restore drill (Slice 9b, NightSelfTest.kt) ·
 * `ui` off-screen render of every Desk screen (light + dark, synthetic data; UiSelfTest.kt) ·
 * `voice` routing + real SAPI TTS + pinned whisper files; with files: SAPI→WAV→whisper latency/RTF + voice E2E (Slice 10) ·
 * `sync` real two-process Desk<->Desk sync over Noise/TCP on 127.0.0.1 (Slice 7b, sync/SyncSelfTest.kt) ·
 * `security` H1: dev-passphrase DB → DPAPI-wrapped raw key rekey, open timings, lock state machine (SecuritySelfTest.kt) ·
 * `guardian` H2 Guardian checks, sandbox probes, chaos + heal ladder, real 2-crash safe mode (GuardianSelfTest.kt) ·
 * `guide` next-best-action, Ask routing (EN/TE/HI), overload fix queued, morning routine card + draft (GuideSelfTest.kt) ·
 * `rules` drift → SignalBus → rules engine: nudge + card, cooldown, budget, quiet hours, OTP drop (Slice 10, RulesSelfTest.kt) ·
 * `mcp` Local MCP server (direct + relay path) and the skill map on the real encrypted file DB (mcp/McpSelfTest.kt) ·
 * `export` readable export to a temp folder: row counts, sensitive data out by default, no local_* (ExportSelfTest.kt) ·
 * (`money` phase removed 2026-12-26 with the Money screen; ledger code + OTP drop stay, see `rules`) ·
 * `onboarding` 3-minute setup → profile → planner hours / evening peak, re-run, undo, step renders (OnboardingSelfTest.kt) ·
 * `askrelay` two-process loopback: phone-like node asks → sync → Desk (fake planner) runs gates → answer + approval card back (sync/AskRelaySelfTest.kt) ·
 * `datatools` seeded test + owner-like items → scan, remove, undo; starter add (idempotent) / remove / undo (DataToolsSelfTest.kt) ·
 * `patterns` 21 synthetic days (phone signals + Desk WorkSensor) → insights, accept → habit, hide, Guide hint (PatternsSelfTest.kt) ·
 */
internal object DeskSelfTest {
    fun run(args: Array<String>): Int {
        if (args.indexOf("--phase").let { it >= 0 && args.getOrNull(it + 1) == "ui" }) return UiSelfTest.run(args) // UI redesign
        val profileDir = DeskProfile.resolve(args)
        val phaseIdx = args.indexOf("--phase")
        val phaseArg = if (phaseIdx >= 0 && phaseIdx + 1 < args.size) args[phaseIdx + 1] else null
        // A typo must never silently fall back to phase 1 (and print PASS).
        val phase = resolvePhase(phaseArg) ?: run {
            println("DESK_SELFTEST=FAIL unknown_phase=$phaseArg known=${KNOWN_PHASE_NAMES.joinToString(",", "[", "]")}")
            return EXIT_UNKNOWN_PHASE
        }
        if (phase == 7) return probePhase7()
        // Slice 7b: two-process LAN-sync selftest (loopback mode; sync-a / sync-b sub-profiles).
        if (phase == PHASE_SYNC) return com.vaultflow.desk.sync.SyncSelfTest.runParent(profileDir)
        if (phase == PHASE_SYNC_PEER) return com.vaultflow.desk.sync.SyncSelfTest.runPeer(profileDir)
        if (phase == PHASE_SECURITY) return SecuritySelfTest.run(profileDir, DeskProfile.defaultDir())
        if (phase == PHASE_MCP) return com.vaultflow.desk.mcp.McpSelfTest.run(profileDir) // Local MCP + skill map (2026-12-26)
        if (phase == PHASE_ASK_RELAY) return com.vaultflow.desk.sync.AskRelaySelfTest.runParent(profileDir) // Ask relay (proposed)
        if (phase == PHASE_ASK_RELAY_PEER) return com.vaultflow.desk.sync.AskRelaySelfTest.runPeer(profileDir)
        val dbFile = File(profileDir, "vaultflow.db")
        val nodeId = DeskProfile.loadOrCreateNodeId(profileDir)
        val factory = DesktopDbFactory(baseDir = profileDir)
        val driver = factory.createDriver("vaultflow.db")
        return try {
            val db = VaultFlowDatabase(driver)
            val store = EventStore(db, node = nodeId, clockNowMs = { System.currentTimeMillis() }, ioDispatcher = Dispatchers.IO)
            when (phase) {
                1 -> {
                    runBlocking {
                        CaptureHandler(store, clockNowMs = { System.currentTimeMillis() })
                            .capture("vf desk selftest tomorrow", source = "desk_selftest", caps = listOf(CapSource.USER))
                    }
                    val ok = dbFile.exists() && db.vaultFlowQueries.selectActiveItems().executeAsList().isNotEmpty()
                    println("DESK_SELFTEST_PHASE1=${pass(ok)} db=${dbFile.absolutePath}")
                    code(ok)
                }
                2 -> {
                    val items = db.vaultFlowQueries.selectActiveItems().executeAsList()
                    val found = items.any { it.title == "vf desk selftest" }
                    val events = store.readAllRawEvents()
                    val ok = dbFile.exists() && found && events.size >= 2
                    println("DESK_SELFTEST_PHASE2=${pass(ok)} items=${items.size} events=${events.size} db=${dbFile.absolutePath}")
                    code(ok)
                }
                3 -> runBlocking { planPhase3(db, nodeId) }
                4 -> planPhase4(db)
                5 -> runBlocking { goalsSelfTestPhase5(db, nodeId) } // Slice 5a (GoalsSelfTest.kt)
                6 -> goalsSelfTestPhase6(db)
                PHASE_BRAIN -> runBrainSelfTest(profileDir, db, nodeId) // Slice 8a+8c (BrainSelfTest.kt)
                PHASE_VOICE -> runVoiceSelfTest(profileDir, db, nodeId) // Slice 10 (VoiceSelfTest.kt)
                PHASE_RULES -> runRulesSelfTest(db, nodeId) // Slice 10 (RulesSelfTest.kt)
                PHASE_LIFE -> runLifeSelfTest(db, nodeId) // Life areas + Coach (LifeSelfTest.kt)
                PHASE_VAULT -> runVaultSelfTest(profileDir, db, nodeId, withChat = "--with-chat" in args) // Slice 9a (VaultSelfTest.kt)
                PHASE_NIGHT -> runNightSelfTest(profileDir, db, nodeId) // Slice 9b (NightSelfTest.kt)
                PHASE_EVALS -> runEvalSelfTest(profileDir, db, args) // Slice 9c (EvalSelfTest.kt)
                PHASE_GUARDIAN -> runGuardianSelfTest(profileDir, db, nodeId) // H2 (GuardianSelfTest.kt)
                PHASE_GUIDE -> runGuideSelfTest(db, nodeId) // GUIDE (GuideSelfTest.kt)
                PHASE_EXPORT -> runExportSelfTest(profileDir, db, nodeId) // Readable export (ExportSelfTest.kt)
                PHASE_ONBOARDING -> runBlocking { onboardingSelfTest(db, nodeId, args) } // Onboarding (OnboardingSelfTest.kt)
                PHASE_PATTERNS -> runPatternsSelfTest(db, nodeId) // Personal patterns (PatternsSelfTest.kt)
                PHASE_DATATOOLS -> runDataToolsSelfTest(db, nodeId) // Settings → Data (DataToolsSelfTest.kt)
                8 -> runBlocking { deskPhase8(profileDir, nodeId) }
                9 -> runBlocking { deskPhase9(db, nodeId) }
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

    private const val PHASE_BRAIN = 100
    private const val PHASE_VAULT = 101
    private const val PHASE_NIGHT = 102
    private const val PHASE_VOICE = 103
    private const val PHASE_EVALS = 104
    private const val PHASE_SECURITY = 105
    private const val PHASE_GUARDIAN = 106
    private const val PHASE_RULES = 107
    private const val PHASE_SYNC = 108
    private const val PHASE_SYNC_PEER = 109
    private const val PHASE_UI = 110
    private const val PHASE_LIFE = 111 // 108-110 already taken
    private const val PHASE_MCP = 112 // Local MCP + skill map (2026-12-26, mcp/McpSelfTest.kt)
    private const val PHASE_GUIDE = 113
    private const val PHASE_EXPORT = 115
    private const val PHASE_ONBOARDING = 114
    private const val PHASE_PATTERNS = 117 // Personal patterns (2026-12-26): 100-116 are taken
    private const val PHASE_ASK_RELAY = 118 // Ask relay (proposed 2026-12-26, sync/AskRelaySelfTest.kt)
    private const val PHASE_ASK_RELAY_PEER = 119 // child process of `askrelay`
    private const val PHASE_DATATOOLS = 120 // Settings → Data: test-data removal + starter pack (2026-12-26)

    /** Exit code for an unknown `--phase` name (distinct from a test FAIL = 1). */
    const val EXIT_UNKNOWN_PHASE = 2

    private val PHASES_BY_NAME = linkedMapOf(
        "brain" to PHASE_BRAIN,
        "vault" to PHASE_VAULT, // Slice 9a
        "night" to PHASE_NIGHT, // Slice 9b
        "voice" to PHASE_VOICE, // Slice 10 (VoiceSelfTest.kt)
        "evals" to PHASE_EVALS, // Slice 9c
        "security" to PHASE_SECURITY, // H1 (security/SecuritySelfTest.kt)
        "guardian" to PHASE_GUARDIAN, // H2
        "rules" to PHASE_RULES, // Slice 10 (RulesSelfTest.kt)
        "sync" to PHASE_SYNC, // Slice 7b
        "sync-peer" to PHASE_SYNC_PEER, // Slice 7b (child process of `sync`)
        "ui" to PHASE_UI, // UI redesign (UiSelfTest.kt)
        "life" to PHASE_LIFE, // Life areas + Coach (LifeSelfTest.kt)
        "mcp" to PHASE_MCP, // Local MCP + skill map (2026-12-26)
        "guide" to PHASE_GUIDE, // GUIDE (GuideSelfTest.kt)
        "export" to PHASE_EXPORT, // Readable export (ExportSelfTest.kt)
        "onboarding" to PHASE_ONBOARDING, // 3-minute setup (OnboardingSelfTest.kt)
        "patterns" to PHASE_PATTERNS, // 21 synthetic days → insights → accept / hide / guide (PatternsSelfTest.kt)
        "askrelay" to PHASE_ASK_RELAY, // phone ask → sync → Desk fake planner + gates → answer + approval back (two processes)
        "askrelay-peer" to PHASE_ASK_RELAY_PEER, // child process of `askrelay`
        "datatools" to PHASE_DATATOOLS, // remove test data + starter pack, undo (DataToolsSelfTest.kt)
    )

    /** Every accepted non-numeric `--phase` value. */
    val KNOWN_PHASE_NAMES: List<String> get() = PHASES_BY_NAME.keys.toList()

    /**
     * `--phase` value → phase number. No `--phase` → 1 (historic default). A number → that number.
     * A known name → its id. Anything else → null (caller prints FAIL and exits [EXIT_UNKNOWN_PHASE]).
     */
    fun resolvePhase(arg: String?): Int? = when {
        arg == null -> 1
        arg in PHASES_BY_NAME -> PHASES_BY_NAME.getValue(arg)
        else -> arg.toIntOrNull()
    }

    private fun pass(ok: Boolean) = if (ok) "PASS" else "FAIL"
    private fun code(ok: Boolean) = if (ok) 0 else 1

    /** Fixed planning clock: today 09:00 IST, so a 30-min task always fits. */
    private fun planClockMs(): Long = DayPlanService.istMinuteOfDayMs(System.currentTimeMillis(), 9 * 60)

    private const val PLAN_TITLE = "vf desk plan selftest"

    private suspend fun planPhase3(db: VaultFlowDatabase, nodeId: String): Int {
        val clock = { planClockMs() }
        val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
        CaptureHandler(store, clockNowMs = clock).capture(PLAN_TITLE, source = "desk_selftest", caps = listOf(CapSource.USER))
        val service = DayPlanService(db, store, clock)
        service.planToday("selftest")
        val block = service.view().blocks.firstOrNull { it.title == PLAN_TITLE }
        val locked = block != null && service.setLocked(block.id, true) is PlanEditResult.Applied
        val ok = block != null && locked && service.view().blocks.single { it.id == block.id }.locked
        println("DESK_SELFTEST_PLAN_PHASE3=${pass(ok)} block=${block?.id} locked=$locked")
        return code(ok)
    }

    private fun planPhase4(db: VaultFlowDatabase): Int {
        val day = DayPlanService.istDay(planClockMs())
        // Plan events carry item ids only (provenance audit fix): find the block via its item.
        val itemIds = db.vaultFlowQueries.selectActiveItems().executeAsList().filter { it.title == PLAN_TITLE }.map { it.id }.toSet()
        val before = db.vaultFlowQueries.selectActivePlanBlocksForDay(day).executeAsList().firstOrNull { it.item_id in itemIds }
        val ok = before != null && before.locked == 1L && db.vaultFlowQueries.selectPlanDay(day).executeAsOneOrNull() != null
        println("DESK_SELFTEST_PLAN_PHASE4=${pass(ok)} block=${before?.id} locked=${before?.locked}")
        return code(ok)
    }

    /** Real OS boundary, once: foreground window + idle via JNA, and the default hotkey. */
    private fun probePhase7(): Int {
        val sample = JnaForegroundWindowProbe().sample()
        val ok = sample != null && sample.app.isNotBlank()
        val titleHash = sample?.let { WorkBucketing.sha256Hex(it.title).take(8) } ?: "-"
        val spec = checkNotNull(HotkeyParser.parse(DeskSettings().hotkey))
        val hk = GlobalHotkey(spec) {}
        val registered = hk.start()
        hk.stop()
        // If the default combo is owned by another app, prove the mechanism with a rare combo.
        val fallback = checkNotNull(HotkeyParser.parse("Ctrl+Alt+Shift+F11"))
        val fb = if (registered) null else GlobalHotkey(fallback) {}
        val fallbackOk = fb?.start()
        fb?.stop()
        println(
            "DESK_SELFTEST_PROBE=${pass(ok)} appLen=${sample?.app?.length ?: 0} appSha8=${sample?.let { WorkBucketing.sha256Hex(it.app).take(8) } ?: "-"} " +
                "titleLen=${sample?.title?.length ?: 0} titleSha8=$titleHash idleMs=${sample?.idleMs ?: -1} " +
                "hotkey=$spec ${if (registered) "registered+released" else "UNAVAILABLE(win32Error=${hk.lastError})"}" +
                (if (fallbackOk != null) " fallback=$fallback ${if (fallbackOk) "registered+released" else "FAILED(win32Error=${fb.lastError})"}" else ""),
        )
        return code(ok)
    }

    private const val REM_TITLE = "vf desk reminder selftest"
    private const val TRAY_TITLE = "vf desk tray selftest"
    private const val MISSED_ID_FILE = "selftest-missed-reminder.txt"

    /**
     * Real Desk wiring on the file DB with a controllable clock: runtime (affinity `desk`) capture →
     * reminder row `desk` → DeskReminders arms a coroutine timer → clock jumps → fires → ReminderFired.
     * Work sensor: synthetic probe → WorkSensorRunner → signals. Leaves one past-due reminder for 9.
     */
    private suspend fun deskPhase8(profileDir: File, nodeId: String): Int {
        val clock = AtomicLong(System.currentTimeMillis())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val notices = DeskNotices()
        val reminders = DeskReminders(scope, { clock.get() }, notices, maxSleepMs = 100)
        val factory = DesktopDbFactory(baseDir = profileDir)
        val runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { clock.get() },
            openDatabase = { VaultFlowDatabase(factory.createDriver("vaultflow.db")) },
            appLabel = "DESK",
            deviceAffinity = DESK_AFFINITY,
            onReminderScheduled = reminders::onScheduled,
            onReminderCancelled = reminders::onCancelled,
            onRemindersChanged = reminders::reconcile,
        )
        try {
            runtime.start()
            val ready: DbState.Ready = runtime.awaitReady()
            reminders.start(ready) {}
            runtime.submitCapture("$REM_TITLE in 15 mins", source = "desk_selftest")
            val q = ready.database.vaultFlowQueries
            val rem = q.selectAllReminders().executeAsList().lastOrNull { r ->
                r.item_id?.let { q.selectItemById(it).executeAsOneOrNull()?.title } == REM_TITLE
            }
            val affinityOk = rem?.device_affinity == DESK_AFFINITY
            // Arming is async (callback → engine); wait until the local registry has it.
            withTimeoutOrNull(5_000) { while (rem != null && q.selectLocalAlarmById(rem.id).executeAsOneOrNull() == null) delay(20) }
            clock.addAndGet(16 * 60_000L)
            val fired = withTimeoutOrNull(40_000) {
                while (rem != null && q.selectReminderById(rem.id).executeAsOneOrNull()?.last_fired == null) delay(50)
                true
            } == true
            // The tray notice is posted right after the fire is recorded: wait for it, don't race it.
            val notice = withTimeoutOrNull(5_000) { notices.channel.receive() }
            // Audit 2026-12-26: the tray's Done · Snooze 10 min · Reschedule act on the reminder that just rang
            // (a second reminder, so the first one's fired state stays for phase 9).
            runtime.submitCapture("$TRAY_TITLE in 5 mins", source = "desk_selftest")
            val trayRem = q.selectAllReminders().executeAsList().lastOrNull { r ->
                r.item_id?.let { q.selectItemById(it).executeAsOneOrNull()?.title } == TRAY_TITLE
            }
            withTimeoutOrNull(5_000) { while (trayRem != null && q.selectLocalAlarmById(trayRem.id).executeAsOneOrNull() == null) delay(20) }
            clock.addAndGet(6 * 60_000L)
            val trayFired = trayRem != null && withTimeoutOrNull(20_000) { while (reminders.fired.value?.reminderId != trayRem.id) delay(25); true } == true
            withTimeoutOrNull(2_000) { notices.channel.receive() }
            val trayItemId = trayRem?.item_id
            val snoozeId = trayRem?.takeIf { trayFired }?.let { reminders.snooze(it.id) }
            val snoozeOk = snoozeId != null && reminders.fired.value == null &&
                q.selectReminderById(snoozeId).executeAsOneOrNull()?.fire_at == clock.get() + 10 * 60_000L &&
                withTimeoutOrNull(5_000) { while (q.selectLocalAlarmById(snoozeId).executeAsOneOrNull() == null) delay(20); true } == true
            snoozeId?.let { reminders.done(it) }
            val doneOk = snoozeId != null && q.selectReminderById(snoozeId).executeAsOneOrNull()?.cancelled == 1L &&
                trayItemId?.let { q.selectItemById(it).executeAsOneOrNull()?.status } == "done"

            // Work sensor through the real runner on the file DB (synthetic, non-personal samples).
            val sensor = WorkSensor(ready.eventStore, DeskSettingsCodec.sensorConfig(DeskSettings(privateApps = listOf("vfprivate"))))
            val runner = WorkSensorRunner(
                probe = object : ForegroundWindowProbe {
                    var i = 0
                    override fun sample(): ForegroundSample = if (i++ % 2 == 0) {
                        ForegroundSample("code.exe", "Main.kt - vfselftest - Visual Studio Code", 0)
                    } else {
                        ForegroundSample("vfprivate.exe", "vf private synthetic title", 0)
                    }
                },
                sensor = sensor,
                drift = DriftNudgeEngine(ready.database, { clock.get() }),
                clockNowMs = { clock.get() },
            )
            repeat(12) {
                runner.tick()
                clock.addAndGet(30_000)
            }
            runner.flush()
            val signals = ready.database.workQueries.selectAllSignals().executeAsList()
            val noPlainPrivate = ready.eventStore.readAllRawEvents().none { it.payloadBytes.decodeToString().contains("vf private synthetic title") }
            val view = WorkTimelineService(ready.database) { clock.get() }.today(DeskSettingsCodec.driftConfig(DeskSettings()), sensor.config.bucketMs, nowMs = clock.get())

            // Past-due desk reminder (real clock, beyond the 2-min grace), deliberately NOT armed:
            // phase 9 (real clock) must report it as missed exactly once.
            val missedId = Id.uuidv7(clock.get())
            ready.eventStore.append(
                listOf(Command.ScheduleReminder(missedId, ReminderSnapshot(itemId = null, fireAt = System.currentTimeMillis() - 10 * 60_000L, deviceAffinity = DESK_AFFINITY))),
                Actor.USER,
            )
            File(profileDir, MISSED_ID_FILE).writeText(missedId.value)

            val ok = affinityOk && fired && notice?.kind == DeskNotice.Kind.REMINDER && trayFired && snoozeOk && doneOk &&
                signals.isNotEmpty() && signals.all { it.kind == SignalRecordedPayload.KIND_WORK_ACTIVITY } &&
                noPlainPrivate && view.spans.isNotEmpty()
            println(
                "DESK_SELFTEST_DESK_PHASE8=${pass(ok)} affinity=${rem?.device_affinity} fired=$fired notice=${notice?.kind} " +
                    "tray_fired=$trayFired snooze=$snoozeOk done=$doneOk " +
                    "signals=${signals.size} spans=${view.spans.size} privatePlaintextInLog=${!noPlainPrivate}",
            )
            return code(ok)
        } finally {
            scope.cancel()
        }
    }

    /** Fresh process: signals + fired state persisted; the past-due reminder is reported once only. */
    private suspend fun deskPhase9(db: VaultFlowDatabase, nodeId: String): Int {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = EventStore(db, node = nodeId, clockNowMs = { System.currentTimeMillis() }, ioDispatcher = Dispatchers.IO)
            val ready = DbState.Ready(db, store)
            val signals = db.workQueries.selectAllSignals().executeAsList().size
            val q = db.vaultFlowQueries
            val firedPersisted = q.selectAllReminders().executeAsList().any { r ->
                r.last_fired != null && r.item_id?.let { q.selectItemById(it).executeAsOneOrNull()?.title } == REM_TITLE
            }
            val notices = DeskNotices()
            val reminders = DeskReminders(scope, { System.currentTimeMillis() }, notices)
            reminders.start(ready) {}
            val first = generateSequence { notices.channel.tryReceive().getOrNull() }.toList()
            // A second start (next app launch) must not report it again.
            val notices2 = DeskNotices()
            DeskReminders(scope, { System.currentTimeMillis() }, notices2).start(ready) {}
            val second = generateSequence { notices2.channel.tryReceive().getOrNull() }.toList()
            val missedOnce = first.count { it.title == "Missed reminder" } == 1 && second.none { it.title == "Missed reminder" }
            val ok = signals > 0 && firedPersisted && missedOnce
            println("DESK_SELFTEST_DESK_PHASE9=${pass(ok)} signals=$signals firedPersisted=$firedPersisted missedFirst=${first.size} missedSecond=${second.size}")
            return code(ok)
        } finally {
            scope.cancel()
        }
    }
}
