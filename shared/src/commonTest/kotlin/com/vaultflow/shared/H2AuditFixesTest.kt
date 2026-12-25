package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.guardian.toRawEventRecord
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.LocalClockGuard
import com.vaultflow.shared.store.RemoteApplyOutcome
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit fixes shipped with H2. Each test fails on the pre-fix code:
 * #13 refresh race (older snapshot published after a newer one), capture dead letter (a persist failure
 * threw out of submitCapture / into an unhandled launch and the capture blocked the queue), #9 local clock
 * jump poisoning the HLC, and #9 quarantined remote events with no resolve path.
 */
class H2AuditFixesTest {
    private val t0 = 1_798_000_000_000L
    private val day = 24L * 60L * 60L * 1000L

    private fun VaultFlowDatabase.activeWarningKinds(): List<String> =
        vaultFlowQueries.selectActiveWarnings().executeAsList().map { it.kind }

    // ---- #13 ----

    @Test
    fun overlappingRefreshesNeverPublishAnOlderSnapshotLast() = runBlockingTest {
        val db = createTestDatabase()
        var gateFirst = true
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = VaultFlowRuntime(
            nodeId = "n_race13",
            ioDispatcher = Dispatchers.Default,
            clockNowMs = { t0 },
            openDatabase = { db },
            refreshPublishHook = {
                if (gateFirst) {
                    gateFirst = false
                    entered.complete(Unit)
                    release.await()
                }
            },
        )
        runtime.start()
        val ready = runtime.awaitReady()
        coroutineScope {
            val a = async { runtime.refreshStateAwait() } // reads the vault BEFORE the write, then parks
            entered.await()
            val itemId = Id.uuidv7(t0)
            ready.eventStore.append(listOf(Command.CreateItem(itemId, ItemSnapshot("task", "synthetic race item"), listOf(CapSource.USER))), Actor.USER)
            val b = async { runtime.refreshStateAwait() } // reads AFTER the write
            withTimeoutOrNull(500) { b.await() } // pre-fix: B publishes now; post-fix: B waits for A
            release.complete(Unit)
            a.await()
            b.await()
            val s = runtime.uiState.value
            assertTrue((s.nowItems + s.inboxItems).any { it.id == itemId.value }, "latest refresh must win")
        }
    }

    // ---- capture dead letter ----

    @Test
    fun failedDirectCaptureIsDeadLetteredNotThrownAndRetrySucceedsOnce() = runBlockingTest {
        val db = createTestDatabase()
        var fail = true
        val runtime = VaultFlowRuntime(
            nodeId = "n_dead1",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { t0 },
            openDatabase = { db },
            beforePersistHook = { if (fail) error("synthetic disk full") },
        )
        runtime.start()
        runtime.awaitReady()
        val handle = runtime.submitCapture(raw = "synthetic buy paint", source = "app")
        assertTrue(handle.deadLettered)
        assertEquals(1, runtime.uiState.value.deadLetters.size)
        assertEquals("persist_failed:IllegalStateException", runtime.uiState.value.deadLetters.single().lastError)
        assertEquals(0, db.vaultFlowQueries.selectActiveItems().executeAsList().size)

        assertEquals(1, runtime.retryDeadLetters(), "still failing → stays dead-lettered")
        assertEquals(2, db.guardianQueries.selectDeadLetters().executeAsList().single().attempts.toInt())

        fail = false
        assertEquals(0, runtime.retryDeadLetters())
        assertEquals(1, db.vaultFlowQueries.selectActiveItems().executeAsList().size)
        assertEquals(handle.itemId.value, db.vaultFlowQueries.selectActiveItems().executeAsList().single().id)
        assertTrue(runtime.uiState.value.deadLetters.isEmpty())
        assertEquals(0, runtime.retryDeadLetters(), "idempotent: no duplicate capture")
        assertEquals(1, db.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun failedQueuedCaptureDoesNotBlockTheQueueOrEscapeAsUncaught() = runBlockingTest {
        val db = createTestDatabase()
        val gate = CompletableDeferred<VaultFlowDatabase>()
        var calls = 0
        var poison = true
        val runtime = VaultFlowRuntime(
            nodeId = "n_dead2",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { t0 },
            openDatabase = { gate.await() },
            // Call 1 is the second capture; every other call is the poisoned first capture while `poison` is on.
            beforePersistHook = { if (calls++ != 1 && poison) error("synthetic poison") },
        )
        runtime.start()
        val h1 = runtime.submitCapture(raw = "synthetic first", source = "app")
        val h2 = runtime.submitCapture(raw = "synthetic second", source = "app")
        assertTrue(h1.isQueued && h2.isQueued)
        gate.complete(db)
        runtime.awaitReady()
        runtime.flushPending() // pre-fix: rethrows here
        runtime.refreshStateAwait()
        val items = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }
        assertEquals(listOf(h2.itemId.value), items, "second capture is not stuck behind the failed one")
        assertEquals(listOf(h1.itemId.value), runtime.uiState.value.deadLetters.map { it.itemId })
        assertNull(runtime.lastUncaughtCode)
        assertEquals(1, runtime.pendingCount(), "failed queued capture is also re-queued for automatic retry")
        // Transient cause clears: the next flush lands it and clears its dead letter (no Retry tap needed).
        poison = false
        runtime.flushPending()
        runtime.refreshStateAwait()
        assertEquals(0, runtime.pendingCount())
        assertTrue(runtime.uiState.value.deadLetters.isEmpty())
        assertEquals(0, runtime.retryDeadLetters(), "nothing left; no duplicate capture")
        assertEquals(setOf(h1.itemId.value, h2.itemId.value), db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet())
    }

    // ---- #9 local clock jump ----

    @Test
    fun forwardWallClockJumpDoesNotPoisonTheHlc() = runBlockingTest {
        val db = createTestDatabase()
        var wall = t0
        var mono = 0L
        val runtime = VaultFlowRuntime(
            nodeId = "n_skew",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { wall },
            openDatabase = { db },
            monotonicMs = { mono },
        )
        runtime.start()
        runtime.awaitReady()
        runtime.submitCapture(raw = "synthetic before jump", source = "app")
        wall = t0 + 3 * day // system clock jumps 3 days ahead…
        mono = 60_000L // …while only 1 real minute passed
        runtime.submitCapture(raw = "synthetic after jump", source = "app")
        val maxWall = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().maxOf { it.hlc.substring(0, 15).toLong() }
        assertTrue(maxWall <= t0 + 60_000L, "HLC must follow the monotonic estimate, got +${(maxWall - t0) / 60_000L} min")
        assertTrue(EventStore.WARN_LOCAL_CLOCK_JUMP in db.activeWarningKinds())

        runtime.trustLocalClock() // owner says the clock is right
        assertFalse(EventStore.WARN_LOCAL_CLOCK_JUMP in db.activeWarningKinds())
        runtime.submitCapture(raw = "synthetic after trust", source = "app")
        val after = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().maxOf { it.hlc.substring(0, 15).toLong() }
        assertEquals(t0 + 3 * day, after)
    }

    @Test
    fun clockGuardRuleSmallDriftAndBackwardStepsAreNotClamped() {
        var mono = 0L
        val g = LocalClockGuard({ mono })
        assertFalse(g.read(t0, null).clamped)
        mono = 10_000L
        assertFalse(g.read(t0 + 10_000L + 30 * 60_000L, null).clamped, "NTP-sized drift within 1h tolerance")
        mono = 20_000L
        assertFalse(g.read(t0 - 5_000L, null).clamped, "backward steps are handled by Hlc.next")
        mono = 30_000L
        val r = g.read(t0 + 2 * day, null)
        assertTrue(r.clamped)
        assertTrue(r.effectiveMs < t0 + 2 * 60 * 60_000L)
    }

    // ---- #9 quarantine resolve path ----

    private suspend fun skewedPeerRecords(n: Int): List<com.vaultflow.shared.events.RawEventRecord> {
        val peerDb = createTestDatabase()
        val peer = EventStore(peerDb, node = "peer_skewed", clockNowMs = { t0 + 3 * day })
        repeat(n) { i ->
            peer.append(listOf(Command.CreateItem(Id("q-item-$i"), ItemSnapshot("task", "synthetic peer $i"), listOf(CapSource.USER))), Actor.USER)
        }
        return peerDb.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().map { it.toRawEventRecord() }
    }

    @Test
    fun quarantinedPeerCanBeAcceptedFromTheUiPath() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "n_local", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { t0 }, openDatabase = { db })
        runtime.start()
        val store = runtime.awaitReady().eventStore
        val records = skewedPeerRecords(2)
        assertIs<RemoteApplyOutcome.Quarantined>(store.applyRemote(records[0]))
        assertIs<RemoteApplyOutcome.Held>(store.applyRemote(records[1]))
        runtime.refreshStateAwait()
        assertEquals(2, runtime.uiState.value.quarantine.single().held)
        assertTrue("skew_quarantine" in db.activeWarningKinds())

        val res = runtime.acceptQuarantine("peer_skewed")
        assertEquals(2, res.applied)
        assertEquals(setOf("q-item-0", "q-item-1"), db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet())
        assertTrue(runtime.uiState.value.quarantine.isEmpty())
        assertFalse("skew_quarantine" in db.activeWarningKinds())
        assertTrue(store.verifyHashChain() is com.vaultflow.shared.events.ChainVerificationResult.Valid)
    }

    @Test
    fun quarantinedPeerCanBeDiscardedAndResentFutureEventsQuarantineAgain() = runBlockingTest {
        val db = createTestDatabase()
        val runtime = VaultFlowRuntime(nodeId = "n_local2", ioDispatcher = Dispatchers.Unconfined, clockNowMs = { t0 }, openDatabase = { db })
        runtime.start()
        val store = runtime.awaitReady().eventStore
        val records = skewedPeerRecords(1)
        store.applyRemote(records[0])
        val res = runtime.discardQuarantine("peer_skewed")
        assertEquals(1, res.dropped)
        assertTrue(db.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty())
        assertTrue(db.guardianQueries.selectQuarantinedForNode("peer_skewed").executeAsList().isEmpty())
        assertFalse("skew_quarantine" in db.activeWarningKinds())
        assertIs<RemoteApplyOutcome.Quarantined>(store.applyRemote(records[0]), "still in the future → quarantined again")
    }
}
