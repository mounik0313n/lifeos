package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.datatools.DataToolsService
import com.vaultflow.shared.datatools.StarterAdd
import com.vaultflow.shared.datatools.StarterPack
import com.vaultflow.shared.datatools.TestDataDetector
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.guardian.toRawEventRecord
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.patterns.PatternsService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.DataConfirm
import com.vaultflow.shared.ui.DataToolsIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Settings → Data (owner decision 2026-12-26), synthetic data only: detector precision on owner-like texts,
 * remove + one-step undo through the real capture path → EventStore → read models, starter pack idempotency,
 * removal (signals hidden) and undo, and a two-node E2E (remove on one node, sync, removed on the other).
 */
class DataToolsTest {
    private val today = LocalDate(2027, 1, 4)
    private val t0 = IstTime.toEpochMs(LocalDateTime(today, LocalTime(10, 0)))

    private class Node(val name: String, var now: Long) {
        val db: VaultFlowDatabase = createTestDatabase()
        val store = EventStore(db, node = name, clockNowMs = { now })
        val capture = CaptureHandler(store, clockNowMs = { now })
        val tools = DataToolsService(db, store) { now }
        fun live() = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.title }.sorted()
    }

    private val ownerTexts = listOf("Call mom", "Buy milk", "test my bp", "vf test", "lat pulldown 3 sets", "test from my laptop later")

    // ---- detector (pure) ----

    @Test
    fun detectorMatchesOnlyWholeHarnessStrings() {
        for (t in listOf("vf test 6pm", "VF TEST 6PM", "  vf lat 12 today ", "vf doze restricted in 2 minutes", "SYNTHETIC sync check", "test from phone")) {
            assertTrue(TestDataDetector.isHarnessText(t), t)
        }
        for (t in ownerTexts + listOf("", "vf lat today", "vf lat 1234 today", "vf lat x today", "vf test 6pm please", "call mom vf test 6pm")) {
            assertFalse(TestDataDetector.isHarnessText(t), t)
        }
        assertTrue(TestDataDetector.isTestSource("desk_selftest"))
        assertFalse(TestDataDetector.isTestSource("app"))
        assertFalse(TestDataDetector.isTestSource("voice"))
    }

    @Test
    fun detectorUsesProvenanceThenExactText() {
        val caps = listOf(
            TestDataDetector.Capture("c1", "n", 0, "s1", "anything", "debug"),
            TestDataDetector.Capture("c2", "n", 2, "s2", "vf test kal 5 baje", "app"),
            TestDataDetector.Capture("c3", "n", 4, "s3", "test my bp", "app"),
            TestDataDetector.Capture("c4", "n", 6, null, "vf missed check in 20 seconds", "app"), // older log: no saga
        )
        val creates = listOf(
            TestDataDetector.ItemCreate("i1", "n", 1, "s1"),
            TestDataDetector.ItemCreate("i2", "n", 3, "s2"),
            TestDataDetector.ItemCreate("i3", "n", 5, "s3"),
            TestDataDetector.ItemCreate("i4", "n", 7, null),
        )
        val items = listOf(
            TestDataDetector.Item("i1", "anything", "", false),
            TestDataDetector.Item("i2", "vf test", "vf test kal 5 baje", false),
            TestDataDetector.Item("i3", "test my bp", "", false),
            TestDataDetector.Item("i4", "vf missed check", "vf missed check in 20 seconds", false),
            TestDataDetector.Item("i5", "Call mom", "", false),
            TestDataDetector.Item("i6", "vf widget done check in 3 minutes", "", true), // already deleted
        )
        val m = TestDataDetector.detect(caps, creates, items).associate { it.itemId to it.reason }
        assertEquals(mapOf("i1" to TestDataDetector.Reason.PROVENANCE, "i2" to TestDataDetector.Reason.HARNESS_TEXT, "i4" to TestDataDetector.Reason.HARNESS_TEXT), m)
    }

    // ---- remove test data + undo ----

    @Test
    fun removeTestDataTombstonesOnlyTestItemsAndUndoRestoresAll() = runBlockingTest {
        val a = Node("node_a", t0)
        for (t in ownerTexts) a.capture.capture(t, source = "app")
        a.capture.capture("vf test 6pm", source = "app") // harness text + a reminder at 18:00
        a.capture.capture("vf lat 7 today", source = "app")
        a.capture.capture("whatever the probe typed", source = "guardian_probe")
        assertEquals(1, a.db.vaultFlowQueries.selectActiveReminders().executeAsList().size)

        val scan = a.tools.scanTestData()
        assertEquals(3, scan.count)
        val r = a.tools.removeTestData()
        assertEquals(3, r.items)
        assertEquals(1, r.reminders)
        assertEquals(ownerTexts.sorted(), a.live())
        assertTrue(a.db.vaultFlowQueries.selectActiveReminders().executeAsList().isEmpty())

        val u = a.tools.undoRemoval(assertNotNull(r.sagaId))
        assertEquals(0, u.conflicts + u.refused)
        assertEquals(3, a.tools.scanTestData().count)
        assertEquals(1, a.db.vaultFlowQueries.selectActiveReminders().executeAsList().size)
    }

    // ---- starter pack ----

    @Test
    fun starterPackIsPureMarkedAndIdempotent() = runBlockingTest {
        val p1 = StarterPack.commands(today, "b1", t0)
        val p2 = StarterPack.commands(today, "b1", t0)
        assertEquals(p1, p2) // pure
        assertEquals(3, p1.counts.habits); assertEquals(2, p1.counts.goals); assertEquals(4, p1.counts.tasks); assertEquals(7, p1.counts.healthDays)

        val a = Node("node_a", t0)
        a.capture.capture("Call mom", source = "app")
        val added = assertIs<StarterAdd.Added>(a.tools.addStarter())
        assertIs<StarterAdd.AlreadyAdded>(a.tools.addStarter())
        val habits = a.db.goalsQueries.selectVisibleHabits().executeAsList()
        assertEquals(3, habits.size)
        assertTrue(habits.all { StarterPack.isStarterId(it.id) })
        // Tasks carry STARTER caps (never USER), so the planner context (USER provenance only) never sees them.
        val starterItems = a.db.vaultFlowQueries.selectActiveItems().executeAsList().filter { StarterPack.isStarterId(it.id) }
        assertEquals(4, starterItems.size)
        assertTrue(starterItems.none { CapSource.isTrustedOnly(com.vaultflow.shared.events.EventCodec.decodeCaps(it.caps)) })
        val yesterday = today.minus(DatePeriod(days = 1))
        assertEquals(6900L, HealthDailyReader(a.db).day(yesterday, t0)?.steps)
        // Patterns pause while starter rows are live.
        val patterns = PatternsService(a.db, a.store, CoachEngine(a.db, a.store, { t0 }), { t0 })
        assertTrue(patterns.report(t0).findings.isEmpty())
        assertTrue(added.counts.total > 0)

        val rm = a.tools.removeStarter()
        assertFalse(a.tools.starterActive())
        assertTrue(a.db.goalsQueries.selectVisibleHabits().executeAsList().isEmpty())
        assertTrue(a.db.goalsQueries.selectVisibleGoals().executeAsList().isEmpty())
        assertNull(HealthDailyReader(a.db).day(yesterday, t0)?.steps) // Irreversible signals hidden by StarterGate
        assertEquals(listOf("Call mom"), a.live())

        val u = a.tools.undoRemoval(assertNotNull(rm.sagaId)) // undo of the removal = redo
        assertEquals(0, u.conflicts + u.refused)
        assertTrue(a.tools.starterActive())
        assertEquals(3, a.db.goalsQueries.selectVisibleHabits().executeAsList().size)
        assertEquals(6900L, HealthDailyReader(a.db).day(yesterday, t0)?.steps)

        a.tools.removeStarter()
        assertFalse(a.tools.starterActive())
        // Re-adding after a removal uses a fresh batch (no id clash) and works again.
        a.now += 60_000L
        assertIs<StarterAdd.Added>(a.tools.addStarter())
        assertEquals(3, a.db.goalsQueries.selectVisibleHabits().executeAsList().size)
    }

    // ---- two nodes: remove on one, sync, removed on the other ----

    @Test
    fun removalOnOneNodeSyncsToTheOther() = runBlockingTest {
        val a = Node("node_a", t0)
        val b = Node("node_b", t0 + 1_000L)
        for (t in ownerTexts) a.capture.capture(t, source = "app")
        a.capture.capture("vf test in 2 minutes", source = "app")
        a.capture.capture("selftest leftovers", source = "desk_selftest")
        a.store.append(listOf(Command.CreateItem(Id("owner-direct"), ItemSnapshot("task", "Pay rent"), listOf(CapSource.USER))), Actor.USER)
        push(a, b)
        assertEquals(a.live(), b.live())
        assertEquals(2, b.tools.scanTestData().count)

        val r = b.tools.removeTestData()
        assertEquals(2, r.items)
        b.tools.addStarter()
        push(b, a)
        assertEquals((ownerTexts + "Pay rent").sorted(), a.live().filterNot { it in starterTitles(a) })
        assertEquals(0, a.tools.scanTestData().count)
        assertTrue(a.tools.starterActive())

        a.now += 5_000L
        a.tools.removeStarter()
        push(a, b)
        assertFalse(b.tools.starterActive())
        assertEquals((ownerTexts + "Pay rent").sorted(), b.live())
    }

    // ---- UI intent → runtime → service → EventStore → read model → state ----

    @Test
    fun settingsDataIntentsDriveTheRealPath() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "phone_data", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { t0 }, openDatabase = { db })
        runtime.start()
        runtime.awaitReady()
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
        runtime.submitCapture("Buy milk", source = "app")
        runtime.submitCapture("vf widget done check in 3 minutes", source = "app")
        handler.handle(DataToolsIntent.ScanTestData)?.join()
        val confirm = assertIs<DataConfirm.RemoveTest>(runtime.uiState.value.dataTools.confirm)
        assertEquals(1, confirm.count)
        handler.handle(DataToolsIntent.Confirm)?.join()
        assertNotNull(runtime.uiState.value.dataTools.undoSagaId)
        assertEquals(listOf("Buy milk"), db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.title })
        handler.handle(DataToolsIntent.Undo)?.join()
        assertEquals(2, db.vaultFlowQueries.selectActiveItems().executeAsList().size)

        handler.handle(DataToolsIntent.AskAddStarter)
        handler.handle(DataToolsIntent.Confirm)?.join()
        assertEquals(true, runtime.uiState.value.dataTools.starterActive)
        assertTrue(runtime.uiState.value.plan.blocks.any { StarterPack.isStarterId(it.itemId) }, "starter tasks/habits get planned today")
        handler.handle(DataToolsIntent.AskRemoveStarter)
        handler.handle(DataToolsIntent.Confirm)?.join()
        assertEquals(false, runtime.uiState.value.dataTools.starterActive)
        assertTrue(runtime.uiState.value.plan.blocks.none { StarterPack.isStarterId(it.itemId) })
    }

    private fun starterTitles(n: Node) =
        n.db.vaultFlowQueries.selectActiveItems().executeAsList().filter { StarterPack.isStarterId(it.id) }.map { it.title }.toSet()

    /** Delivers every event authored by [from] (the sync receive path: applyRemote; already-known = Duplicate). */
    private suspend fun push(from: Node, to: Node) {
        for (e in from.db.vaultFlowQueries.selectEventsByNodeOrderedBySeq(from.name).executeAsList()) {
            val out = to.store.applyRemote(e.toRawEventRecord())
            assertTrue(out is RemoteApplyOutcome.Applied || out is RemoteApplyOutcome.Duplicate, "$out")
        }
    }
}
