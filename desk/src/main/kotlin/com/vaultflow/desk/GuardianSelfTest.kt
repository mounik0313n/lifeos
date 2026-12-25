package com.vaultflow.desk

import com.sun.net.httpserver.HttpServer
import com.vaultflow.shared.brain.desk.LlamaCppEmbedder
import com.vaultflow.shared.brain.desk.LlamaCppExecutor
import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.guardian.CheckResult
import com.vaultflow.shared.guardian.ComponentId
import com.vaultflow.shared.guardian.GuardianEngine
import com.vaultflow.shared.guardian.GuardianReport
import com.vaultflow.shared.guardian.ProbeRunner
import com.vaultflow.shared.guardian.ServiceWatch
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --phase guardian --profile <temp dir>` (H2). Real Desk path on the temp profile's file DB:
 * runtime → DeskReminders (coroutine timers) → DeskGuardian (core + Desk components, in-memory sandboxes)
 * → heal ladder. The only fakes are loopback HTTP servers standing in for llama-server / the embedder (so
 * the GPU is never touched) and a scripted work-sensor heartbeat. Then a REAL safe-mode check: two child
 * JVMs crash right after the start counter, the third start reports safe mode. Synthetic data; prints
 * ids, codes and timings only.
 */
fun runGuardianSelfTest(profileDir: File, db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    // The loopback fakes need jdk.httpserver. The packaged exe's jlink image leaves that module out on purpose
    // (no HTTP server code shipped to users), so there the selftest says so and skips instead of crashing.
    if (!loopbackFakesAvailable()) {
        println("DESK_SELFTEST_GUARDIAN=SKIP reason=jdk.httpserver_not_in_runtime (test-only loopback fakes; the packaged exe omits it). Run it with :desk:run --args=\"--selftest --phase guardian --profile <temp dir>\"")
        return@runBlocking 0
    }
    val results = linkedMapOf<String, Boolean>()
    fun record(name: String, ok: Boolean, detail: String) {
        results[name] = ok
        println("DESK_SELFTEST_GUARDIAN_$name=${if (ok) "PASS" else "FAIL"} $detail")
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var chatSrv = LoopbackFake.chat()
    val embedSrv = LoopbackFake.embedder()
    try {
        val clock = { System.currentTimeMillis() }
        var failPersist = false
        val runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = clock,
            openDatabase = { db },
            appLabel = "DESK",
            deviceAffinity = DESK_AFFINITY,
            monotonicMs = DeskGuardian.monotonicMs(),
            beforePersistHook = { if (failPersist) error("selftest_forced_persist_failure") },
        )
        runtime.start()
        val ready = runtime.awaitReady()
        val reminders = DeskReminders(scope, clock, DeskNotices())
        reminders.start(ready) { runtime.refreshState() }
        var sensorTick: Long? = clock()
        val chatWatch = ServiceWatch()
        val embedWatch = ServiceWatch()
        var chatUrl = chatSrv.url
        var restartChat = true
        val guardian = DeskGuardian.build(
            runtime = runtime,
            reminders = reminders,
            sensorLastTickMs = { sensorTick },
            restartSensor = { sensorTick = clock(); true },
            clock = clock,
            safeMode = false,
            chat = DeskServiceHooks(
                watch = chatWatch,
                healthy = { LlamaCppExecutor(chatUrl, "fake@llama.cpp").health(3_000) },
                restart = {
                    if (restartChat) {
                        chatSrv = LoopbackFake.chat()
                        chatUrl = chatSrv.url
                    }
                    restartChat
                },
                degrade = { runtime.setBrainDegraded(true) },
                recover = { runtime.setBrainDegraded(false) },
                roundTrip = { ProbeRunner.llmRoundTrip(LlamaCppExecutor(chatUrl, "fake@llama.cpp")) { LlamaCppExecutor(chatUrl, "x").health(3_000) } },
            ),
            embed = DeskServiceHooks(
                watch = embedWatch,
                healthy = { LlamaCppEmbedder(embedSrv.url, "fake@256").health(3_000) },
                restart = { false },
                degrade = { runtime.setSemanticDegraded(true) },
                recover = { runtime.setSemanticDegraded(false) },
            ),
        )
        runtime.attachGuardian(guardian)

        for (t in listOf("guardian selftest call the plumber in 30 mins", "guardian selftest buy paint", "guardian selftest dentist appointment")) {
            runtime.submitCapture(raw = t, source = "desk_selftest")
        }
        reminders.rearmAll()
        val liveBefore = eventsFingerprint(db)

        // 1. Clean start: every check + deep sandbox rebuild + all probes.
        val start = guardian.runCycle("selftest_start", deep = true, probesNow = true)
        printReport(start)
        record(
            "START",
            start.components.none { it.result is CheckResult.Fail } && start.probes.all { it.status.name == "PASS" } && start.openIncidents == 0,
            "ms=${start.durationMs} probes=${start.probes.joinToString(",") { "${it.name}:${it.status}:${it.ms}ms" }}",
        )
        record("SANDBOX_ONLY", eventsFingerprint(db) == liveBefore, "live events unchanged by probes + deep rebuild")
        val steady = guardian.runCycle("selftest_loop", deep = false, probesNow = false)
        record("LOOP", steady.components.none { it.result is CheckResult.Fail }, "ms=${steady.durationMs} (5-min loop cost, no probes)")

        // 2. Chaos: kill the chat server; the ladder restarts it.
        chatSrv.close()
        var rep = guardian.runCycle("chaos_llama_kill", probesNow = false)
        record("LLAMA_RESTART", healedBy(rep, ComponentId.CHAT_MODEL) == "restart_server", "tried=${tried(db, ComponentId.CHAT_MODEL)} ms=${rep.durationMs}")

        // 3. Chaos: kill it again with restart impossible → degrade (offline mode) + escalate; heal when it returns.
        restartChat = false
        chatSrv.close()
        rep = guardian.runCycle("chaos_llama_dead", probesNow = false)
        val inc = db.guardianQueries.selectOpenIncidentForComponent(ComponentId.CHAT_MODEL.name).executeAsOneOrNull()
        val card = db.vaultFlowQueries.selectActiveWarnings().executeAsList().any { it.kind == GuardianEngine.WARN_GUARDIAN && it.scope == ComponentId.CHAT_MODEL.name }
        val offline = runtime.runAgentRequest("guardian selftest ask").plannerUnavailable
        record("LLAMA_DEGRADE", inc?.status == GuardianEngine.STATUS_ESCALATED && card && offline, "status=${inc?.status} card=$card offline_mode=$offline tried=${tried(db, ComponentId.CHAT_MODEL)}")
        chatSrv = LoopbackFake.chat()
        chatUrl = chatSrv.url
        rep = guardian.runCycle("chaos_llama_back", probesNow = false)
        val cardGone = db.vaultFlowQueries.selectActiveWarnings().executeAsList().none { it.kind == GuardianEngine.WARN_GUARDIAN }
        record("LLAMA_BACK", rep.components.first { it.id == ComponentId.CHAT_MODEL }.result is CheckResult.Ok && cardGone, "incident closed, card resolved")

        // 4. Chaos: embedder endpoint fails → keyword-only degrade + escalate; heals when it returns.
        embedSrv.healthCode = 503
        guardian.runCycle("chaos_embedder_fail", probesNow = false)
        val embInc = db.guardianQueries.selectOpenIncidentForComponent(ComponentId.EMBEDDER.name).executeAsOneOrNull()
        embedSrv.healthCode = 200
        rep = guardian.runCycle("chaos_embedder_back", probesNow = false)
        record("EMBEDDER", embInc?.status == GuardianEngine.STATUS_ESCALATED && rep.components.first { it.id == ComponentId.EMBEDDER }.result is CheckResult.Ok, "tried=${embInc?.let { GuardianEngine.decodeTried(it.tried) }}")

        // 5. Chaos: drop the FTS index → invariant fails → rebuild.
        db.vaultFlowQueries.deleteAllItemsFts()
        rep = guardian.runCycle("chaos_fts_drop", probesNow = false)
        record("FTS_REBUILD", healedBy(rep, ComponentId.PROJECTIONS) == "rebuild_derived", "fts=${db.guardianQueries.countFtsRows().executeAsOne()} items=${db.guardianQueries.countIndexableItems().executeAsOne()} ms=${rep.durationMs}")

        // 6. Chaos: lose an alarm registration and its timer → re-arm.
        val alarm = db.vaultFlowQueries.selectAllLocalAlarms().executeAsList().firstOrNull()
        if (alarm != null) {
            db.vaultFlowQueries.deleteLocalAlarmById(alarm.reminder_id)
            reminders.scheduler?.cancelAlarm(alarm.reminder_id, alarm.request_code.toInt())
        }
        rep = guardian.runCycle("chaos_alarm_lost", probesNow = false)
        val rearmed = alarm != null && reminders.scheduler?.armed?.value?.containsKey(alarm.reminder_id) == true
        record("ALARM_REARM", rearmed && healedBy(rep, ComponentId.REMINDERS) == "rearm_all", "reminder=${alarm?.reminder_id}")

        // 7. Chaos: a failed capture is dead-lettered (no crash), Guardian retries it.
        failPersist = true
        val dl = runtime.submitCapture(raw = "guardian selftest dead letter", source = "desk_selftest")
        failPersist = false
        rep = guardian.runCycle("chaos_dead_letter", probesNow = false)
        record("DEAD_LETTER", dl.deadLettered && healedBy(rep, ComponentId.CAPTURE_QUEUE) == "retry_dead_letters", "uncaught=${runtime.lastUncaughtCode}")

        // 8. Chaos: work sensor loop stalls → restart.
        sensorTick = clock() - 10 * 60_000L
        rep = guardian.runCycle("chaos_sensor_stall", probesNow = false)
        record("SENSOR_RESTART", healedBy(rep, ComponentId.WORK_SENSOR) == "restart_loop", "")

        // 9. Chaos: corrupt the sandbox copy during the deep check → detected, live untouched.
        val corruptGuardian = DeskGuardian.build(
            runtime, reminders, { sensorTick }, null, clock, safeMode = false, chat = null, embed = null,
            onSandboxCopied = ::corruptSandbox,
        )
        val liveBeforeCorrupt = eventsFingerprint(db)
        rep = corruptGuardian.runCycle("chaos_sandbox_corrupt", deep = true, probesNow = false)
        val p = rep.components.first { it.id == ComponentId.PROJECTIONS }.result
        val chainOk = ready.eventStore.verifyHashChain() is ChainVerificationResult.Valid
        record("SANDBOX_CORRUPT", p is CheckResult.Fail && p.errClass == "sandbox_corrupt" && eventsFingerprint(db) == liveBeforeCorrupt && chainOk, "live_chain_valid=$chainOk")
        corruptGuardian.repair(db.guardianQueries.selectOpenIncidentForComponent(ComponentId.PROJECTIONS.name).executeAsOne().id)
        guardian.runCycle("after_chaos", deep = true, probesNow = true).also { printReport(it) }

        // 10. Real safe mode: two crashed child starts → third start is safe mode → reset → normal.
        record("SAFE_MODE", safeModeDrill(File(profileDir, "safemode-profile")), "2 forced crashes then safe; clean reset then normal")
    } catch (t: Throwable) {
        println("DESK_SELFTEST_GUARDIAN=FAIL ${t::class.simpleName}")
        return@runBlocking 1
    } finally {
        runCatching { chatSrv.close() }
        runCatching { embedSrv.close() }
        scope.cancel()
    }
    val ok = results.values.all { it }
    println("DESK_SELFTEST_GUARDIAN=${if (ok) "PASS" else "FAIL"} checks=${results.size} failed=${results.filterValues { !it }.keys}")
    if (ok) 0 else 1
}

/** Plants a forged event (bad hash, broken chain) in the in-memory sandbox copy; the live DB is a different file. */
private fun corruptSandbox(sb: VaultFlowDatabase) {
    val first = sb.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().firstOrNull() ?: return
    sb.vaultFlowQueries.insertEvent(
        id = "selftest-forged-${first.id}", hlc = first.hlc, node = first.node, seq = first.seq + 1_000_000, v = first.v, type = first.type,
        entity = first.entity, entity_id = first.entity_id, payload = first.payload, actor = first.actor, caps = first.caps,
        undo_of = first.undo_of, saga_id = first.saga_id, hash = "forged", prev_hash = "forged",
    )
}

private fun healedBy(rep: GuardianReport, id: ComponentId): String? = rep.components.firstOrNull { it.id == id }?.healedBy

private fun tried(db: VaultFlowDatabase, id: ComponentId): List<String> =
    db.guardianQueries.selectRecentIncidents(50).executeAsList().firstOrNull { it.component == id.name }?.let { GuardianEngine.decodeTried(it.tried) }.orEmpty()

private fun eventsFingerprint(db: VaultFlowDatabase): String =
    db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().joinToString(",") { it.id + ":" + it.hash }.hashCode().toString()

private fun printReport(rep: GuardianReport) {
    println("GUARDIAN_CYCLE trigger=${rep.trigger} ms=${rep.durationMs} deep=${rep.deep} open_incidents=${rep.openIncidents}")
    for (c in rep.components) {
        val r = c.result
        val detail = when (r) {
            is CheckResult.Ok -> r.metrics.entries.joinToString(" ") { "${it.key}=${it.value}" }
            is CheckResult.Fail -> r.errClass
            is CheckResult.Skipped -> "skipped:${r.reason}"
        }
        println("GUARDIAN_COMPONENT ${c.id} light=${c.light} $detail")
    }
}

/** Spawns this same Desk binary with the H2 start flags (no window, no DB). */
private fun safeModeDrill(profile: File): Boolean {
    profile.deleteRecursively()
    profile.mkdirs()
    val java = ProcessHandle.current().info().command().orElse("java")
    val cp = System.getProperty("java.class.path")
    fun start(flag: String): Pair<Int, String> {
        val p = ProcessBuilder(java, "-cp", cp, "com.vaultflow.desk.MainKt", "--profile", profile.absolutePath, flag)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroyForcibly()
        return p.exitValue() to out
    }
    val c1 = start(GUARDIAN_CRASH_FLAG).first
    val c2 = start(GUARDIAN_CRASH_FLAG).first
    val third = start(GUARDIAN_MODE_FLAG).second
    DeskStartGuard(profile).markCleanStart() // owner: "Start normally next launch"
    val fourth = start(GUARDIAN_MODE_FLAG).second
    println("GUARDIAN_SAFE_MODE crash_exit=$c1,$c2 third=${third.lines().firstOrNull { it.startsWith("VF_GUARDIAN_MODE") }} after_reset=${fourth.lines().firstOrNull { it.startsWith("VF_GUARDIAN_MODE") }}")
    profile.deleteRecursively()
    return c1 != 0 && c2 != 0 && "VF_GUARDIAN_MODE=safe" in third && "VF_GUARDIAN_MODE=normal" in fourth
}

/** True when `com.sun.net.httpserver` (module jdk.httpserver) is in this runtime; checked before [LoopbackFake] loads. */
private fun loopbackFakesAvailable(): Boolean = ModuleLayer.boot().findModule("jdk.httpserver").isPresent ||
    runCatching { Class.forName("com.sun.net.httpserver.HttpServer", false, ClassLoader.getSystemClassLoader()) }.isSuccess

/** Loopback-only stand-ins for llama-server (`/health`, `/completion`) and the embedder (`/health`). */
private class LoopbackFake private constructor(chat: Boolean) : AutoCloseable {
    @Volatile var healthCode = 200
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)

    init {
        server.createContext("/health") { ex ->
            val b = """{"status":"ok"}""".toByteArray()
            ex.sendResponseHeaders(healthCode, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        if (chat) {
            server.createContext("/completion") { ex ->
                ex.requestBody.readBytes()
                val b = """{"content":"OK","tokens_predicted":1,"tokens_evaluated":8,"timings":{"predicted_per_second":50.0}}""".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
        }
        server.start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)

    companion object {
        fun chat() = LoopbackFake(chat = true)
        fun embedder() = LoopbackFake(chat = false)
    }
}
