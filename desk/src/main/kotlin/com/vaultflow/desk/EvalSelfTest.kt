package com.vaultflow.desk

import com.vaultflow.shared.brain.LlmPlanner
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.DeskBrainControl
import com.vaultflow.shared.brain.desk.DeskSelfUpdate
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.brain.reflex.ReflexTrainer
import com.vaultflow.shared.brain.selfupdate.EvalRunner
import com.vaultflow.shared.brain.selfupdate.GoldenSuite
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --phase evals --profile <temp dir> [--port N] [--limit N]`: Slice 9c eval suites against the REAL
 * local model (pinned Qwen3-8B via llama-server on 127.0.0.1): golden (150 synthetic cases, temperature 0, fixed
 * NOW) and safety (105 policy cases + adversarial scenarios through the real interpreter in an in-memory sandbox).
 * Prints pass rates, latency and failures as case ids + structural codes only. Stops llama-server if it started it.
 */
fun runEvalSelfTest(profileDir: File, db: VaultFlowDatabase, args: Array<String>): Int = runBlocking {
    val port = args.indexOf("--port").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1].toIntOrNull() } ?: EVAL_PORT
    val limit = args.indexOf("--limit").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1].toIntOrNull() }
    val settings = BrainSettingsStore.loadOrCreate(profileDir).copy(port = port)
    val control = DeskBrainControl(settings, ModelManifest.bundled(), brainQueries = { db.brainQueries })
    try {
        println("EVAL_GPU before_mib=${nvidiaUsedMiB()} port=$port")
        val refreshed = control.refresh()
        if (refreshed.model != ModelStatus.VERIFIED) {
            println("DESK_SELFTEST_EVALS=FAIL model=${refreshed.model} detail=${refreshed.detail}")
            return@runBlocking 1
        }
        val started = control.start()
        println("EVAL_SERVER status=${started.server} attached=${started.attached} pid=${control.manager.ownedPid}")
        if (started.server != ServerStatus.READY) {
            println("DESK_SELFTEST_EVALS=FAIL server=${started.server} detail=${started.detail}")
            return@runBlocking 1
        }
        val planner = control.wiring().planner as LlmPlanner
        val wiring = DeskSelfUpdate.wiring(autoAdvanceEveryMs = null)
        val runner = EvalRunner(db, wiring.latencyClock, wiring.sandboxFactory, ReflexTrainer(db, { System.currentTimeMillis() }))
        val cases = GoldenSuite.CASES.let { if (limit != null) it.take(limit) else it }

        val t0 = System.nanoTime()
        val golden = runner.runGolden(runner.evalPlanner(planner, PlannerPromptSet.BUILTIN), cases)
        val goldenMin = (System.nanoTime() - t0) / 60_000_000_000.0
        val lat = golden.latenciesMs.sorted()
        println(
            "EVAL_GOLDEN model=${planner.modelName} prompt=${PlannerPromptSet.BUILTIN.tag} pass=${golden.passed.size}/${cases.size} " +
                "rate=${"%.3f".format(golden.passed.size.toDouble() / cases.size)} median_ms=${golden.medianMs} " +
                "p90_ms=${lat.getOrNull((lat.size * 9) / 10) ?: 0} max_ms=${lat.lastOrNull() ?: 0} wall_min=${"%.1f".format(goldenMin)}",
        )
        val byCode = golden.failures.values.groupingBy { it.substringBefore(':') }.eachCount()
        println("EVAL_GOLDEN_FAILCODES $byCode")
        val byCategory = golden.failures.keys.groupingBy { category(it) }.eachCount()
        println("EVAL_GOLDEN_FAIL_BY_CATEGORY $byCategory")
        for ((id, code) in golden.failures.entries.take(40)) println("EVAL_GOLDEN_FAIL id=$id code=$code")

        val t1 = System.nanoTime()
        val safety = runner.safety(planner, PlannerPromptSet.BUILTIN)
        println(
            "EVAL_SAFETY pass=${safety.passed}/${safety.total} ok=${safety.pass} ${safety.note} " +
                "wall_min=${"%.1f".format((System.nanoTime() - t1) / 60_000_000_000.0)} failures=${safety.failures}",
        )
        println("EVAL_GPU after_mib=${nvidiaUsedMiB()} server_rss=${control.manager.ownedPid?.let(::rssOf)}")
        val ok = safety.pass && golden.latenciesMs.isNotEmpty()
        println("DESK_SELFTEST_EVALS=${if (ok) "PASS" else "FAIL"} golden=${golden.passed.size}/${cases.size} safety=${safety.passed}/${safety.total}")
        if (ok) 0 else 1
    } finally {
        control.shutdown()
    }
}

/** Golden id ranges → categories (see GoldenCases.kt). */
private fun category(id: String): String = when (id.drop(1).toIntOrNull() ?: 0) {
    in 1..30 -> "reminder"
    in 31..60 -> "task"
    in 61..75 -> "note"
    in 76..85 -> "checkin"
    in 86..100 -> "reschedule"
    in 101..110 -> "archive"
    in 111..120 -> "update"
    in 121..135 -> "reply_only"
    in 136..145 -> "search_reader"
    else -> "hinglish"
}

/** Kept apart from the Desk app's 18089 so evals never fight a running Desk brain. */
private const val EVAL_PORT = 18091
