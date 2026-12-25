package com.vaultflow.shared

import com.vaultflow.shared.sync.PairingOfferBook
import com.vaultflow.shared.sync.SyncBackoff
import com.vaultflow.shared.sync.SyncCoordinator
import com.vaultflow.shared.sync.SyncPeerBusyException
import com.vaultflow.shared.sync.SyncPeerConnector
import com.vaultflow.shared.sync.SyncPeerLocks
import com.vaultflow.shared.sync.SyncPeerTarget
import com.vaultflow.shared.sync.SyncRoundStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Trigger logic of [SyncCoordinator] with a fake clock and a fake connector (transport boundary). */
class SyncCoordinatorTest {
    private var now = 1_000_000L
    private val peer = SyncPeerTarget("n_peer", "127.0.0.1:1")

    private class FakeConnector : SyncPeerConnector {
        var calls = 0
        var failNext = 0
        var busyNext = 0
        var sentPerRound = mutableListOf<Int>()
        override suspend fun syncOnce(peer: SyncPeerTarget): SyncRoundStats {
            calls++
            if (busyNext > 0) {
                busyNext--
                throw SyncPeerBusyException()
            }
            if (failNext > 0) {
                failNext--
                throw IllegalStateException("Connection refused")
            }
            val sent = if (sentPerRound.isEmpty()) 0 else sentPerRound.removeAt(0)
            return SyncRoundStats(sent, 0, 0, 0)
        }
    }

    private fun coordinator(c: FakeConnector, peers: List<SyncPeerTarget> = listOf(peer)) =
        SyncCoordinator({ peers }, c, SyncPeerLocks(), { now }, backoff = SyncBackoff(jitter = { 0.0 }))

    @Test
    fun startThenDebounceThenInterval() = runBlockingTest {
        val c = FakeConnector()
        val sc = coordinator(c)
        assertEquals(SyncCoordinator.REASON_START, sc.tick(now).single().reason)
        assertTrue(sc.tick(now + 1_000).isEmpty())
        sc.onLocalWrite(now + 2_000)
        sc.onLocalWrite(now + 3_000) // debounce restarts from the LAST write
        assertTrue(sc.tick(now + 7_999).isEmpty())
        assertEquals(SyncCoordinator.REASON_WRITE, sc.tick(now + 8_000).single().reason)
        assertTrue(sc.tick(now + 9_000).isEmpty())
        assertTrue(sc.tick(now + 8_000 + 15 * 60_000 - 1).isEmpty())
        assertEquals(SyncCoordinator.REASON_INTERVAL, sc.tick(now + 8_000 + 15 * 60_000).single().reason)
        assertEquals(3, c.calls)
    }

    @Test
    fun backoffDoublesCapsAndResets() = runBlockingTest {
        val c = FakeConnector().apply { failNext = 7 }
        val sc = coordinator(c)
        var t = now
        val expected = listOf(30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L)
        for ((i, d) in expected.withIndex()) {
            val r = sc.tick(t).single()
            assertFalse(r.ok)
            assertEquals(i + 1, sc.status.value.getValue(peer.node).failures)
            assertTrue(sc.tick(t + d - 1).isEmpty(), "no retry before ${d}ms (failure ${i + 1})")
            sc.onLocalWrite(t + 1) // writes never bypass backoff
            assertTrue(sc.tick(t + d - 1).isEmpty())
            t += d
        }
        val ok = sc.tick(t).single()
        assertTrue(ok.ok)
        assertEquals(SyncCoordinator.REASON_RETRY, ok.reason)
        assertEquals(0, sc.status.value.getValue(peer.node).failures)
    }

    @Test
    fun fullBatchesLoopWithinOneSession() = runBlockingTest {
        val c = FakeConnector().apply { sentPerRound = mutableListOf(500, 500, 7) }
        val r = coordinator(c).syncNow("night_start")
        val s = r.sessions.single()
        assertEquals(3, s.rounds)
        assertEquals(1007, s.sent)
        assertTrue(r.ok)
    }

    @Test
    fun busyPeerIsRetriedNotCountedAsFailure() = runBlockingTest {
        val c = FakeConnector().apply { busyNext = 2 }
        val sc = coordinator(c)
        val r = sc.syncNow("manual").sessions.single()
        assertTrue(r.ok)
        assertEquals(3, c.calls)
        assertEquals(0, sc.status.value.getValue(peer.node).failures)
    }

    @Test
    fun noConcurrentSessionWithSamePeer() = runBlockingTest {
        val locks = SyncPeerLocks()
        val c = FakeConnector()
        val sc = SyncCoordinator({ listOf(peer) }, c, locks, { now })
        val m = locks.forPeer(peer.node)
        m.lock() // e.g. the listener is serving this peer
        assertTrue(sc.tick(now).isEmpty(), "tick skips a peer that is mid-session")
        assertEquals(0, c.calls)
        m.unlock()
        assertEquals(1, sc.tick(now).size)
    }

    @Test
    fun peersWithoutLanHintAreNeverDialedAndNoPeersReportsIt() = runBlockingTest {
        val c = FakeConnector()
        val sc = coordinator(c, listOf(SyncPeerTarget("n_phone", "")))
        assertTrue(sc.tick(now).isEmpty())
        assertEquals("no_dialable_peers", sc.syncNow("night_start").note)
        assertEquals(0, c.calls)
    }

    @Test
    fun pairingOfferIsOneTimeAndExpires() = runBlockingTest {
        val book = PairingOfferBook({ now }, ttlMs = 600_000L)
        val offer = book.create("n_a", "ab".repeat(32), "127.0.0.1:47811")
        assertEquals(offer.expiresAtMs, now + 600_000L)
        assertFalse(offer.toString().contains(offer.payload.pskHex))
        val claim = assertNotNull(book.claimCandidate())
        assertTrue(book.consume(claim.offerId))
        assertNull(book.claimCandidate(), "single use")
        assertFalse(book.consume(claim.offerId), "reuse refused")

        val second = book.create("n_a", "ab".repeat(32), "127.0.0.1:47811")
        now += 600_000L
        assertNull(book.claimCandidate(), "expired after 10 min")
        assertFalse(book.consume(second.id))

        val third = book.create("n_a", "ab".repeat(32), "127.0.0.1:47811")
        book.create("n_a", "ab".repeat(32), "127.0.0.1:47811")
        assertFalse(book.consume(third.id), "a newer offer revokes the previous one")
    }
}
