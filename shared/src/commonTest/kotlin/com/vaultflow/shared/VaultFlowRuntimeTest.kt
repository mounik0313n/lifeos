package com.vaultflow.shared

import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultFlowRuntimeTest {

    @Test
    fun nodeIdMatchesAllowedCharset() {
        val id = NodeId.generate()
        assertTrue(NodeId.isValid(id), "Generated nodeId '$id' must match [a-zA-Z0-9_]+")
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
        // Visible immediately in optimistic pending list before DB opens
        assertEquals(1, runtime.snapshotItems().size)
        assertEquals(handle.itemId.value, runtime.snapshotItems().single().id)

        // Now release DB open and flush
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
    fun cardsAndLocalWarningsStaySeparate() = runBlockingTest {
        val db = createTestDatabase()
        val store = EventStore(db, node = "n_card01", clockNowMs = { 1_766_565_000_000L })

        db.vaultFlowQueries.insertCard(
            id = "c1",
            kind = "clarify",
            ref = "item-1",
            severity = "info",
            created_at = 1_000L,
        )
        db.vaultFlowQueries.insertWarningIfAbsent(
            id = "w1",
            kind = "exact_alarm_fallback",
            scope = "phone",
            severity = "warn",
            message_code = "exact_alarm_denied",
            created_at = 2_000L,
        )

        store.rebuildProjections()
        // rebuildProjections clears synced cards but keeps local_warnings
        assertEquals(0, db.vaultFlowQueries.selectActiveCards().executeAsList().size)
        assertEquals(1, db.vaultFlowQueries.selectActiveWarnings().executeAsList().size)
        assertEquals(Id("item-1").value, "item-1")
    }
}
