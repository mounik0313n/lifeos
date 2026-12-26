package com.vaultflow.desk

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.datatools.StarterAdd
import com.vaultflow.shared.datatools.StarterPack
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --profile <TEMP> --phase datatools` (Settings â†’ Data, 2026-12-26). Synthetic data only:
 * seeds harness-style test captures next to owner-like ones, then drives the real runtime â†’ DataToolsService â†’
 * EventStore â†’ read models: scan (count), remove (tombstones + reminder cancel), one-step undo, remove again;
 * starter add (idempotent), steps visible, remove (habits gone, steps hidden), undo, remove again.
 * Prints counts and PASS/FAIL only, never titles.
 */
internal fun runDataToolsSelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    val runtime = VaultFlowRuntime(nodeId = nodeId, ioDispatcher = Dispatchers.IO, clockNowMs = { System.currentTimeMillis() }, openDatabase = { db }, appLabel = "DESK-SELFTEST")
    runtime.start()
    runtime.awaitReady()
    val checks = linkedMapOf<String, Boolean>()
    val owner = listOf("Call mom", "Buy milk", "test my bp", "vf test")
    for (t in owner) runtime.submitCapture(t, source = "app")
    runtime.submitCapture("vf test 6pm", source = "app") // harness text (phone-test.ps1), with a reminder
    runtime.submitCapture("vf lat 3 today", source = "app")
    runtime.submitCapture("anything at all", source = "desk_selftest") // provenance
    val tools = runtime.dataTools()
    fun liveTitles() = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.title }

    val scan = tools.scanTestData()
    checks["scan_count"] = scan.count == 3
    val removed = tools.removeTestData()
    checks["removed_items"] = removed.items == 3
    checks["owner_kept"] = liveTitles().containsAll(owner) && liveTitles().size == owner.size
    val undo = tools.undoRemoval(checkNotNull(removed.sagaId))
    checks["undo_restores"] = undo.undone == removed.total && tools.scanTestData().count == 3
    checks["remove_again"] = tools.removeTestData().items == 3 && tools.scanTestData().count == 0

    val added = tools.addStarter()
    checks["starter_added"] = added is StarterAdd.Added
    checks["starter_idempotent"] = tools.addStarter() is StarterAdd.AlreadyAdded
    fun starterHabits() = db.goalsQueries.selectVisibleHabits().executeAsList().count { StarterPack.isStarterId(it.id) }
    fun steps() = HealthDailyReader(db).trend(System.currentTimeMillis(), 7)?.avgSteps // 7 days ending yesterday
    checks["starter_visible"] = starterHabits() == 3 && steps() != null
    val rs = tools.removeStarter()
    checks["starter_removed"] = !tools.starterActive() && starterHabits() == 0 && steps() == null && liveTitles().size == owner.size
    val ru = tools.undoRemoval(checkNotNull(rs.sagaId))
    checks["starter_undo"] = ru.conflicts + ru.refused == 0 && tools.starterActive() && steps() != null
    checks["starter_remove_again"] = tools.removeStarter().sagaId != null && !tools.starterActive()

    val pass = checks.values.all { it }
    println("DESK_SELFTEST_DATATOOLS=${if (pass) "PASS" else "FAIL"} scan=${scan.count} " + checks.entries.joinToString(" ") { "${it.key}=${if (it.value) "ok" else "FAIL"}" })
    if (pass) 0 else 1
}
