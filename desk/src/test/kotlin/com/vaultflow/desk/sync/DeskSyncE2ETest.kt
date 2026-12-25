package com.vaultflow.desk.sync

import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.SyncBackoff
import com.vaultflow.shared.sync.SyncConflictDetector
import com.vaultflow.shared.sync.SyncCoordinator
import com.vaultflow.shared.sync.SyncKeyring
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Slice 7b E2E through the REAL Desk wiring: two (or three) headless Desks, each = VaultFlowRuntime +
 * real SQLCipher file DB + DeskSyncService (real Noise/TCP listener on 127.0.0.1, real pairing, real
 * SyncCoordinator triggers). Only the trigger clock is fake (true boundary); the sockets are real.
 * Path: UI intent (runtime.submitCapture / editTask) -> EventStore -> onLocalAppend -> SyncCoordinator
 * (debounce) -> TCP+Noise -> SyncSession.receivePush -> EventStore.applyRemote -> Projector -> read model.
 */
class DeskSyncE2ETest {
    private val base = 1_766_565_000_000L
    private val clock = AtomicLong(base)
    private val nodes = mutableListOf<DeskSyncNode>()

    private fun node(name: String, ttlMs: Long = 10 * 60_000L): DeskSyncNode {
        val dir = Files.createTempDirectory("vf-sync7b-$name").toFile()
        return DeskSyncNode(dir, { clock.get() }, autoTick = false, backoff = SyncBackoff(jitter = { 0.0 }), offerTtlMs = ttlMs)
            .also { nodes += it }
    }

    @AfterTest
    fun tearDown() {
        nodes.forEach { it.close() }
        nodes.forEach { n -> runCatching { n.profileDir.deleteRecursively() } }
    }

    private fun items(db: VaultFlowDatabase) = db.vaultFlowQueries.selectActiveItems().executeAsList()

    private suspend fun captureOn(n: DeskSyncNode, text: String): String {
        val h = n.runtime.submitCapture(text)
        n.runtime.flushPending()
        val db = n.db()
        assertNotNull(db.vaultFlowQueries.selectItemById(h.itemId.value).executeAsOneOrNull(), "capture persisted on ${n.nodeId}")
        return h.itemId.value
    }

    private suspend fun setPriority(n: DeskSyncNode, itemId: String, p: Int) {
        val r = n.runtime.editTask(itemId, priority = p, energy = null, estimateText = "", dueText = "", projectId = null)
        assertTrue(r is PlanEditResult.Applied, "edit applied on ${n.nodeId}: $r")
    }

    private suspend fun priorityOn(n: DeskSyncNode, itemId: String): Long? =
        n.db().vaultFlowQueries.selectItemById(itemId).executeAsOneOrNull()?.priority

    private suspend fun pair(a: DeskSyncNode, b: DeskSyncNode) {
        val offer = assertNotNull(b.sync.createPairingOffer())
        val r = a.sync.pairWithCode(offer.code)
        assertTrue(r.isSuccess, "pairing: ${r.exceptionOrNull()}")
        assertEquals(b.nodeId, r.getOrNull())
        // Both sides pinned: A dialed B; B learned A from the PAIR frame (incl. A's listener hint).
        assertTrue(SyncKeyring(a.db(), a.nodeId, clock::get).isPaired(b.nodeId))
        assertTrue(SyncKeyring(b.db(), b.nodeId, clock::get).isPaired(a.nodeId))
    }

    private fun startBoth(): Pair<DeskSyncNode, DeskSyncNode> = runBlocking {
        val a = node("a").also { it.start() }
        val b = node("b").also { it.start() }
        a to b
    }

    @Test
    fun pairThenWriteThenDebouncedSyncReachesOtherReadModelBothWays() = runBlocking {
        val (a, b) = startBoth()
        assertEquals("127.0.0.1", a.sync.boundAddress?.hostAddress)
        pair(a, b)
        // Initial "start" sessions (empty) so the next ones are write-triggered.
        assertTrue(a.sync.tick(clock.get()).single().ok)
        assertTrue(b.sync.tick(clock.get()).single().ok)

        clock.addAndGet(1_000)
        val t1 = clock.get()
        val itemId = captureOn(a, "vf sync e2e alpha")
        assertTrue(a.sync.tick(t1 + 4_999).isEmpty(), "debounce: nothing before 5 s")
        val s = a.sync.tick(t1 + 5_000).single()
        assertEquals(SyncCoordinator.REASON_WRITE, s.reason)
        assertTrue(s.ok, "session: ${s.error}")
        assertTrue(s.sent >= 2, "capture.received + item.created sent (was ${s.sent})")
        assertEquals("vf sync e2e alpha", items(b.db()).single { it.id == itemId }.title)
        assertTrue(a.sync.tick(t1 + 6_000).isEmpty(), "write already covered: no extra session")

        clock.addAndGet(10_000)
        setPriority(b, itemId, 3)
        val t2 = clock.get()
        val sb = b.sync.tick(t2 + 5_000).single()
        assertTrue(sb.ok && sb.sent >= 1, "B -> A session: $sb")
        assertEquals(3L, priorityOn(a, itemId))

        // Interval trigger: 15 min after the last attempt, with no writes.
        assertTrue(a.sync.tick(t2 + 5_000).isEmpty())
        val si = a.sync.tick(t1 + 5_000 + 15 * 60_000).single()
        assertEquals(SyncCoordinator.REASON_INTERVAL, si.reason)
        // Night Mind entry point through the runtime.
        val report = a.runtime.syncNow("night_start")
        assertTrue(report.ok && report.sessions.single().peer == b.nodeId, "syncNow: $report")
    }

    @Test
    fun expiredPskRefused() = runBlocking {
        val a = node("a").also { it.start() }
        val b = node("b").also { it.start() }
        val offer = assertNotNull(b.sync.createPairingOffer())
        clock.addAndGet(10 * 60_000L) // exactly at expiry: no longer valid
        val r = a.sync.pairWithCode(offer.code)
        assertTrue(r.isFailure)
        assertFalse(SyncKeyring(a.db(), a.nodeId, clock::get).isPaired(b.nodeId))
        assertFalse(SyncKeyring(b.db(), b.nodeId, clock::get).isPaired(a.nodeId))
    }

    @Test
    fun reusedPskRefused() = runBlocking {
        val a = node("a").also { it.start() }
        val b = node("b").also { it.start() }
        val c = node("c").also { it.start() }
        val offer = assertNotNull(b.sync.createPairingOffer())
        assertTrue(a.sync.pairWithCode(offer.code).isSuccess)
        val again = c.sync.pairWithCode(offer.code) // same one-time code, different device
        assertTrue(again.isFailure)
        assertFalse(SyncKeyring(b.db(), b.nodeId, clock::get).isPaired(c.nodeId))
        assertFalse(SyncKeyring(c.db(), c.nodeId, clock::get).isPaired(b.nodeId))
    }

    @Test
    fun unpairedPeerRefused() = runBlocking {
        val (a, b) = startBoth()
        pair(a, b)
        assertTrue(a.runtime.syncNow("t").ok)
        b.sync.unpair(a.nodeId)
        val after = a.runtime.syncNow("t")
        assertFalse(after.ok, "B must refuse A after Unpair")
        assertNotNull(after.sessions.single().error)

        // A key B never paired (C pins B by itself, guessing a PSK) is refused too: no offer is active.
        val c = node("c").also { it.start() }
        val bPub = SyncKeyring(b.db(), b.nodeId, clock::get).staticPublicHex()
        SyncKeyring(c.db(), c.nodeId, clock::get).storePairedPeer(b.nodeId, bPub, SyncKeyring.randomPsk(), checkNotNull(b.sync.state.value.listening))
        assertFalse(c.runtime.syncNow("t").ok)
        assertTrue(items(b.db()).isEmpty())
    }

    @Test
    fun listenerNeverBindsWildcard() = runBlocking {
        val a = node("a").also { it.start() }
        val bound = assertNotNull(a.sync.boundAddress)
        assertFalse(bound.isAnyLocalAddress)
        assertTrue(bound.isLoopbackAddress, "loopback selftest mode binds 127.0.0.1 only")

        // LAN mode: a wildcard / loopback / unknown address is never bound.
        val dir = Files.createTempDirectory("vf-sync7b-lan").toFile()
        val lan = DeskSyncNode(
            dir, { clock.get() }, autoTick = false, loopbackMode = false,
            interfaces = { listOf(LanInterface("bogus", "bogus", "0.0.0.0"), LanInterface("lo", "lo", "127.0.0.1")) },
        ).also { nodes += it }
        lan.start(enable = false)
        for (addr in listOf("0.0.0.0", "127.0.0.1", "", "10.255.255.254")) {
            lan.sync.applySettings(DeskSyncSettings(enabled = true, bindAddress = addr, port = 0), persist = false)
            assertNull(lan.sync.boundAddress, "must not bind '$addr'")
            assertNull(lan.sync.state.value.listening)
        }
        // And the server itself rejects the wildcard address outright.
        val ring = SyncKeyring(lan.db(), lan.nodeId, clock::get)
        assertFailsWith<IllegalArgumentException> {
            DesktopTcpSyncServer(lan.nodeId, ring.staticKey(), ByteArray(32), lan.runtime.getSyncSession(), InetAddress.getByName("0.0.0.0"), 0)
        }
        // Real interface enumeration never offers loopback or wildcard.
        assertTrue(LanInterfaces.list().none { InetAddress.getByName(it.address).let { x -> x.isAnyLocalAddress || x.isLoopbackAddress } })
    }

    @Test
    fun backoffOnFailureThenRecovers() = runBlocking {
        val a = node("a").also { it.start() }
        val bPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val b = node("b").also { it.start(port = bPort) }
        pair(a, b)
        b.sync.applySettings(DeskSyncSettings(enabled = false), persist = false) // B unreachable
        val t0 = clock.get()
        val f1 = a.sync.tick(t0).single()
        assertFalse(f1.ok)
        assertEquals(1, a.sync.state.value.peers.single().state?.failures)
        assertTrue(a.sync.tick(t0 + 29_999).isEmpty(), "backoff 30 s")
        assertFalse(a.sync.tick(t0 + 30_000).single().ok)
        assertTrue(a.sync.tick(t0 + 30_000 + 59_999).isEmpty(), "backoff doubles to 60 s")
        // Writes do not bypass backoff.
        captureOn(a, "vf sync e2e during outage")
        assertTrue(a.sync.tick(t0 + 30_000 + 59_999).isEmpty())
        b.sync.applySettings(DeskSyncSettings(enabled = true, port = bPort), persist = false)
        val ok = a.sync.tick(t0 + 90_000).single()
        assertEquals(SyncCoordinator.REASON_RETRY, ok.reason)
        assertTrue(ok.ok, "recovered: ${ok.error}")
        assertEquals(0, a.sync.state.value.peers.single().state?.failures)
        assertTrue(items(b.db()).any { it.title == "vf sync e2e during outage" })
    }

    @Test
    fun concurrentConflictingEditKeepsLwwWinnerAndRecordsConflictNoteOnBothSides() = runBlocking {
        val (a, b) = startBoth()
        pair(a, b)
        val itemId = captureOn(a, "vf sync e2e conflict")
        assertTrue(a.runtime.syncNow("t").ok)
        clock.addAndGet(1_000)
        setPriority(a, itemId, 2) // A at t
        clock.addAndGet(1_000)
        setPriority(b, itemId, 3) // B at t + 1 s, before either synced: concurrent
        assertTrue(a.runtime.syncNow("t").ok)
        assertEquals(3L, priorityOn(a, itemId), "LWW: later HLC (B) wins on A")
        assertEquals(3L, priorityOn(b, itemId), "LWW: later HLC (B) wins on B")
        val na = conflictNotes(a.db())
        val nb = conflictNotes(b.db())
        assertEquals(listOf("sync_conflict:priority:kept_remote"), na.map { it.message_code })
        assertEquals(listOf("sync_conflict:priority:kept_local"), nb.map { it.message_code })
        assertEquals("item:$itemId:priority", na.single().scope)
        // Visible in the Sync tab and dismissable.
        a.sync.refresh()
        val entry = a.sync.state.value.held.single { it.kind == SyncConflictDetector.WARN_SYNC_CONFLICT }
        a.sync.dismissHeld(entry)
        assertTrue(conflictNotes(a.db()).isEmpty())
    }

    @Test
    fun sequentialEditsAreNotConflicts() = runBlocking {
        val (a, b) = startBoth()
        pair(a, b)
        val itemId = captureOn(a, "vf sync e2e sequential")
        assertTrue(a.runtime.syncNow("t").ok)
        clock.addAndGet(1_000)
        setPriority(a, itemId, 2)
        assertTrue(a.runtime.syncNow("t").ok)
        clock.addAndGet(1_000)
        setPriority(b, itemId, 3) // B saw A's value first: deliberate override
        assertTrue(b.runtime.syncNow("t").ok)
        assertEquals(3L, priorityOn(a, itemId))
        assertTrue(conflictNotes(a.db()).isEmpty())
        assertTrue(conflictNotes(b.db()).isEmpty())
    }

    @Test
    fun simultaneousSyncFromBothSidesNeitherDeadlocksNorFails() = runBlocking {
        val (a, b) = startBoth()
        pair(a, b)
        val ia = captureOn(a, "vf sync e2e cross a")
        val ib = captureOn(b, "vf sync e2e cross b")
        repeat(5) {
            val ra = async(Dispatchers.IO) { a.runtime.syncNow("cross") }
            val rb = async(Dispatchers.IO) { b.runtime.syncNow("cross") }
            assertTrue(ra.await().ok, "A: ${ra.await()}")
            assertTrue(rb.await().ok, "B: ${rb.await()}")
        }
        for (n in listOf(a, b)) assertTrue(items(n.db()).map { it.id }.containsAll(listOf(ia, ib)))
    }

    @Test
    fun nightMindStepA2SyncsAtNightStart() = runBlocking {
        val (a, b) = startBoth()
        pair(a, b)
        val fromB = captureOn(b, "vf sync e2e night")
        val r = assertNotNull(a.runtime.goodnight(force = true))
        val run = (r as? com.vaultflow.shared.night.GoodnightResult.Ran)?.run ?: (r as com.vaultflow.shared.night.GoodnightResult.AlreadyRan).run
        val a2 = run.steps.single { it.kind == com.vaultflow.shared.night.NightSteps.PHONE_SYNC }
        assertEquals("done", a2.status, "A2: ${a2.summary} ${a2.error}")
        assertTrue(a2.summary.startsWith("1 peer(s)"), a2.summary)
        assertNotNull(a.db().vaultFlowQueries.selectItemById(fromB).executeAsOneOrNull(), "B's capture arrived at night start")
        Unit
    }

    @Test
    fun liveTriggerLoopSyncsWithoutManualTicks() = runBlocking {
        // Real clock + the production launchIn loop (1 s tick): a capture reaches the peer by itself.
        val dirA = Files.createTempDirectory("vf-sync7b-live-a").toFile()
        val dirB = Files.createTempDirectory("vf-sync7b-live-b").toFile()
        val a = DeskSyncNode(dirA).also { nodes += it; it.start() }
        val b = DeskSyncNode(dirB).also { nodes += it; it.start() }
        val offer = assertNotNull(b.sync.createPairingOffer())
        assertTrue(a.sync.pairWithCode(offer.code).isSuccess)
        val id = a.runtime.submitCapture("vf sync e2e live").itemId.value
        a.runtime.flushPending()
        withTimeout(20_000) {
            while (b.db().vaultFlowQueries.selectItemById(id).executeAsOneOrNull() == null) delay(100)
        }
    }

    private fun conflictNotes(db: VaultFlowDatabase) =
        db.syncQueries.selectActiveWarningsByKind(SyncConflictDetector.WARN_SYNC_CONFLICT).executeAsList()
}
