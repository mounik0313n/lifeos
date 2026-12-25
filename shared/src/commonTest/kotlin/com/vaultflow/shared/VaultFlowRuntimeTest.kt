package com.vaultflow.shared

import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultFlowRuntimeTest {

    @Test
    fun nodeIdMatchesAllowedCharset() {
        val id = NodeId.generate()
        assertTrue(NodeId.isValid(id))
        assertFalse(NodeId.isValid("bad-node!"))
        assertFalse(NodeId.isValid(""))
    }

    @Test
    fun captureWhileDbOpeningIsQueuedImmediatelyAndNeverDuplicates() = runBlockingTest {
        val gate = CompletableDeferred<VaultFlowDatabase>()
        val realDb = createTestDatabase()

        val runtime = VaultFlowRuntime(
            nodeId = "n_queue01",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { 1_766_565_000_000L },
            openDatabase = { gate.await() },
        )

        runtime.start()
        assertTrue(runtime.dbState.value is DbState.Opening)

        val handle = runtime.submitCapture(raw = "Buy milk kal", source = "app")
        assertEquals(1, runtime.snapshotItems().size)
        assertEquals(handle.itemId.value, runtime.snapshotItems().single().id)

        gate.complete(realDb)
        runtime.awaitReady()
        runtime.flushPending()

        val itemsAfter = runtime.snapshotItems()
        assertEquals(1, itemsAfter.size, "Queued and persisted rows must never duplicate")
        assertEquals(handle.itemId.value, itemsAfter.single().id)
        assertEquals(0, runtime.pendingCount())
    }

    @Test
    fun undoOfQueuedCaptureRemovesItBeforePersist() = runBlockingTest {
        val gate = CompletableDeferred<VaultFlowDatabase>()
        val realDb = createTestDatabase()

        val runtime = VaultFlowRuntime(
            nodeId = "n_queue02",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { 1_766_565_000_000L },
            openDatabase = { gate.await() },
        )

        runtime.start()
        val handle = runtime.submitCapture(raw = "Temporary note", source = "app")
        assertEquals(1, runtime.snapshotItems().size)

        val undone = runtime.undoCapture(handle)
        assertTrue(undone)
        assertEquals(0, runtime.snapshotItems().size)

        gate.complete(realDb)
        runtime.awaitReady()
        runtime.flushPending()

        assertEquals(0, runtime.snapshotItems().size)
        assertEquals(0, realDb.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun undoDuringFlushWaitsForPersistAndAppendsUndo() = runBlockingTest {
        val openGate = CompletableDeferred<VaultFlowDatabase>()
        val realDb = createTestDatabase()

        val persistEntered = CompletableDeferred<Unit>()
        val allowPersistFinish = CompletableDeferred<Unit>()

        val runtime = VaultFlowRuntime(
            nodeId = "n_inflight",
            ioDispatcher = Dispatchers.Default,
            clockNowMs = { 1_766_565_000_000L },
            openDatabase = { openGate.await() },
            beforePersistHook = {
                persistEntered.complete(Unit)
                allowPersistFinish.await()
            },
        )

        runtime.start()
        val handle = runtime.submitCapture(raw = "Cancel while flushing", source = "app")
        // Open DB so flush starts and pauses inside beforePersistHook
        openGate.complete(realDb)
        persistEntered.await()

        val undoJob = coroutineScope {
            val u = async { runtime.undoCapture(handle) }
            allowPersistFinish.complete(Unit)
            u.await()
        }

        assertTrue(undoJob, "Undo during flush must succeed")
        runtime.awaitReady()
        runtime.flushPending()
        runtime.refreshStateAwait()
        assertEquals(0, realDb.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun raceStartAndSubmitCapture1000IterationsNoLossNoDup() = runBlockingTest {
        val rng = Random(20261225L)
        repeat(1000) { iter ->
            val db = createTestDatabase()
            val runtime = VaultFlowRuntime(
                nodeId = "n_race_$iter",
                ioDispatcher = Dispatchers.Unconfined,
                clockNowMs = { 1_766_565_000_000L + iter },
                openDatabase = { db },
            )
            val count = 1 + rng.nextInt(4)
            val handles = coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<com.vaultflow.shared.store.CaptureHandle>>()
                val startJob = launch { runtime.start() }
                repeat(count) { i ->
                    jobs.add(async { runtime.submitCapture(raw = "task $iter $i", source = "app") })
                }
                startJob.join()
                jobs.awaitAll()
            }
            runtime.awaitReady()
            runtime.flushPending()
            val active = db.vaultFlowQueries.selectActiveItems().executeAsList()
            val expectedIds = handles.map { it.itemId.value }.toSet()
            assertEquals(count, expectedIds.size)
            assertEquals(expectedIds, active.map { it.id }.toSet(), "Iteration $iter lost or duplicated captures")
        }
    }

    @Test
    fun failedPersistRequeuesCaptureInsteadOfDropping() = runBlockingTest {
        val gate = CompletableDeferred<VaultFlowDatabase>()
        val realDb = createTestDatabase()
        var shouldFail = true

        val runtime = VaultFlowRuntime(
            nodeId = "n_requeue",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { 1_766_565_000_000L },
            openDatabase = { gate.await() },
            beforePersistHook = {
                if (shouldFail) throw IllegalStateException("transient IO error")
            },
        )

        runtime.start()
        val handle = runtime.submitCapture(raw = "Must survive transient failure", source = "app")
        gate.complete(realDb)
        runtime.awaitReady()

        // While failing, capture must remain re-queued and NOT dropped.
        runCatching { runtime.flushPending() }
        assertEquals(1, runtime.pendingCount(), "Failed capture must be re-queued, never dropped")
        assertEquals(0, realDb.vaultFlowQueries.selectActiveItems().executeAsList().size)

        // Once transient error clears, retry persists the exact capture with no loss.
        shouldFail = false
        runtime.flushPending()
        assertEquals(0, runtime.pendingCount())
        val active = realDb.vaultFlowQueries.selectActiveItems().executeAsList()
        assertEquals(1, active.size)
        assertEquals(handle.itemId.value, active.single().id)
    }

    @Test
    fun cardsAndLocalWarningsStaySeparate() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_card01", clockNowMs = { 1_766_565_000_000L })

        db.vaultFlowQueries.insertCard("c1", "clarify", "item-1", "info", 1_000L)
        db.vaultFlowQueries.insertWarningIfAbsent("w1", "exact_alarm_fallback", "phone", "warn", "exact_alarm_denied", 2_000L)

        store.rebuildProjections()
        assertEquals(0, db.vaultFlowQueries.selectActiveCards().executeAsList().size)
        assertEquals(1, db.vaultFlowQueries.selectActiveWarnings().executeAsList().size)
    }
}
