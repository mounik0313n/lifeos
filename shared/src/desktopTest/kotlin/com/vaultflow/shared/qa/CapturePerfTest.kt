package com.vaultflow.shared.qa

import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * QA perf regression (docs/plans/desk-ux-fix.md §3): capture latency must not grow with the vault.
 * Same loop as `DeskQaHarness perf` (1000 synthetic captures on a real encrypted file DB).
 * Runs only with `VF_QA_PERF=1` (≈30 s); the bound is loose (60 ms) so a loaded CI box does not flake,
 * the printed `QA_PERF` line is the number to compare against the 30 ms p50 target.
 */
class CapturePerfTest {
    @Test
    fun captureLatencyStaysFlatAt1000Items() = runBlocking {
        if (System.getenv("VF_QA_PERF") != "1") return@runBlocking
        val dir = Files.createTempDirectory("vf-qa-perf").toFile()
        val factory = DesktopDbFactory(baseDir = dir)
        val rt = VaultFlowRuntime(
            nodeId = "qadesk",
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { VaultFlowDatabase(factory.createDriver("vaultflow.db")) },
            appLabel = "DESK",
            deviceAffinity = "desk",
        )
        rt.start()
        rt.awaitReady()
        val lat = mutableListOf<Double>()
        val topics = listOf("plumber", "invoice", "gym", "landlord", "sync module")
        repeat(1000) { i ->
            val t = System.nanoTime()
            rt.submitCapture("qa task $i about ${topics[i % 5]} ${if (i % 7 == 0) "kal 5 baje" else ""}", source = "qa")
            lat += (System.nanoTime() - t) / 1e6
            if (i == 99 || i == 499 || i == 999) {
                val w = lat.takeLast(100).sorted()
                println("QA_PERF capture n=${i + 1} last100_p50_ms=${"%.1f".format(w[50])} last100_p95_ms=${"%.1f".format(w[95])}")
            }
        }
        val tr = System.nanoTime()
        rt.refreshStateAwait()
        val s = rt.uiState.value
        println("QA_PERF refreshState ms=${"%.1f".format((System.nanoTime() - tr) / 1e6)} now=${s.nowItems.size} more=${s.nowMoreCount} inbox=${s.inboxItems.size}")
        val last = lat.takeLast(100).sorted()
        assertTrue(last[50] < 60.0, "capture p50 at 1000 items = ${last[50]} ms")
        assertTrue(s.nowItems.size <= com.vaultflow.shared.store.NowRanking.CAP)
        assertTrue(s.inboxItems.size == 1000)
    }
}
