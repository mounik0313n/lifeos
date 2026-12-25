package com.vaultflow.shared

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RemoteApplyOutcome
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.sync.DesktopTcpSyncClient
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.KeyringResponderPolicy
import com.vaultflow.shared.sync.PairingOfferBook
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.SyncKeyring
import com.vaultflow.shared.sync.SyncMessage
import com.vaultflow.shared.sync.SyncPairWire
import com.vaultflow.shared.sync.SyncPeerLocks
import com.vaultflow.shared.sync.SyncPeerTarget
import com.vaultflow.shared.sync.SyncResponderPolicy
import com.vaultflow.shared.sync.SyncSession
import com.vaultflow.shared.sync.TcpSyncPairing
import com.vaultflow.shared.sync.TcpSyncPeerConnector
import com.vaultflow.shared.sync.WarningHeldSyncResolver
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import org.kotlincrypto.random.CryptoRand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Sync / clock fixes of the 2026-12-26 code audit (#7, #8, #9, #10, #14, #15, #19). Synthetic data only. */
class SyncAuditFixesTest {
    private val now = 1_798_000_000_000L
    private val day = 24L * 60L * 60L * 1000L

    private class Node(val name: String, var clock: Long) {
        val db: VaultFlowDatabase = createTestDatabase()
        val store = EventStore(db, node = name, clockNowMs = { clock })
        val session = SyncSession(name, db, store, { clock })
    }

    private fun hex(b: ByteArray) = SyncSession.bytesToHex(b)

    private fun keyPair(): NoiseKeyPair {
        val priv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        return NoiseKeyPair(priv, platformNoiseCrypto().x25519PublicKey(priv))
    }

    private fun pin(a: Node, b: Node) {
        a.session.pinPeer(PairingQrPayload(b.name, "0".repeat(64), "0".repeat(64), ""))
        b.session.pinPeer(PairingQrPayload(a.name, "0".repeat(64), "0".repeat(64), ""))
    }

    /** One direction: [from] pushes to [to] from [to]'s cursor. */
    private suspend fun push(from: Node, to: Node) = to.session.receivePush(from.session.buildPush(to.session.createHello(from.name)))

    private suspend fun create(n: Node, id: String, body: String = "") =
        n.store.append(listOf(Command.CreateItem(Id(id), ItemSnapshot(kind = "task", title = "t $id", body = body))), Actor.USER)

    private fun lastOwnWall(n: Node): Long =
        Hlc.parse(checkNotNull(n.db.vaultFlowQueries.selectLastEventForNode(n.name).executeAsOneOrNull()).hlc).wallMs

    private fun activeWarnings(n: Node, kind: String) = n.db.syncQueries.selectActiveWarningsByKind(kind).executeAsList()

    // ---- #7 byte budget -------------------------------------------------------------------------------

    @Test
    fun pushOverTheFrameLimitIsSplitByBytesAndConvergesOverRealTcp() = runBlockingTest {
        // 10 x ~1 MB bodies = ~20 MB of hex on the wire: one 500-event batch used to exceed the 16 MiB frame forever.
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = keyPair()
        val keyB = keyPair()
        val a = Node("desk_a", now)
        val b = Node("desk_b", now)
        a.session.pinPeer(PairingQrPayload("desk_b", hex(keyB.publicKey), hex(psk), ""))
        b.session.pinPeer(PairingQrPayload("desk_a", hex(keyA.publicKey), hex(psk), ""))
        val big = "x".repeat(1_000_000)
        for (i in 0 until 10) create(a, "big-$i", big)

        val first = a.session.buildPush(SyncMessage.Hello("desk_b", null, -1L))
        assertTrue(first.events.isNotEmpty() && first.events.size < 10, "batch is cut by bytes, got ${first.events.size}")
        assertTrue(first.events.sumOf { SyncSession.estimateWireBytes(it) } <= SyncSession.MAX_BATCH_BYTES)

        val server = DesktopTcpSyncServer("desk_b", keyB, psk, b.session)
        server.start()
        try {
            val client = DesktopTcpSyncClient("desk_a", keyA, psk, a.session)
            var rounds = 0
            while (rounds < 12 && b.db.vaultFlowQueries.selectActiveItems().executeAsList().size < 10) {
                client.syncWith("127.0.0.1", server.boundPort, "desk_b")
                rounds++
            }
            assertEquals(10, b.db.vaultFlowQueries.selectActiveItems().executeAsList().size)
            assertTrue(rounds in 2..12, "needed several byte-capped rounds, took $rounds")
        } finally {
            server.close()
        }
    }

    @Test
    fun aSingleEventThatCanNeverBeFramedRaisesOneWarningInsteadOfLooping() = runBlockingTest {
        val a = Node("desk_a", now)
        create(a, "small-0")
        create(a, "huge-1", "y".repeat(20_000))
        create(a, "small-2")
        val hello = SyncMessage.Hello("desk_b", null, -1L)
        repeat(3) {
            val p = a.session.buildPush(hello, maxEventBytes = 10_000)
            // Only the event before the oversized one goes; nothing after it (the chain is gapless).
            assertEquals(listOf(0L), p.events.map { it.seq })
        }
        val w = activeWarnings(a, SyncSession.WARN_SYNC_EVENT_TOO_LARGE)
        assertEquals(1, w.size, "deduplicated")
        assertEquals("desk_a:1", w.single().scope)
        val listed = WarningHeldSyncResolver(a.db, a.store) { now }.list().map { it.kind }
        assertTrue(SyncSession.WARN_SYNC_EVENT_TOO_LARGE in listed, "visible in Sync status")
    }

    // ---- #8 / #19 clock skew --------------------------------------------------------------------------

    @Test
    fun acceptingFutureEventsNeverDragsThisNodesClockAndTheFixedPeerDoesNotQuarantineUs() = runBlockingTest {
        val phone = Node("phone01", now + 3 * day) // phone clock is 3 days fast
        val desk = Node("desk01", now)
        pin(phone, desk)
        create(phone, "from-fast-phone")
        assertTrue(push(phone, desk).quarantined)
        assertEquals(1, desk.store.acceptQuarantined("phone01").applied)

        create(desk, "desk-after-accept")
        val wall = lastOwnWall(desk)
        assertTrue(wall <= now + EventStore.MAX_REMOTE_HLC_LEAD_MS, "desk HLC must stay near now, was +${(wall - now) / 60_000} min")

        phone.clock = now + 60_000L // owner fixes the phone clock
        val ack = push(desk, phone)
        assertFalse(ack.quarantined, "the fixed phone must not quarantine the desk")
        assertEquals(0, ack.heldCount)
        assertEquals(2, phone.db.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun aSlightlyFastPeerStillDrivesTheHlcSoCausalityHolds() = runBlockingTest {
        val phone = Node("phone01", now + 10 * 60_000L) // 10 min fast: normal drift, below the lead bound
        val desk = Node("desk01", now)
        pin(phone, desk)
        create(phone, "p")
        push(phone, desk)
        create(desk, "d")
        val phoneHlc = Hlc.parse(checkNotNull(desk.db.vaultFlowQueries.selectLastEventForNode("phone01").executeAsOneOrNull()).hlc)
        val deskHlc = Hlc.parse(checkNotNull(desk.db.vaultFlowQueries.selectLastEventForNode("desk01").executeAsOneOrNull()).hlc)
        assertTrue(deskHlc > phoneHlc, "a later local event orders after what it has seen (§2.1)")
    }

    @Test
    fun retryOnAClockSkewCardClearsTheStaleHeldCopies() = runBlockingTest {
        val phone = Node("phone01", now + 3 * day)
        val desk = Node("desk01", now)
        pin(phone, desk)
        create(phone, "a")
        create(phone, "b")
        push(phone, desk)
        assertEquals(2, desk.db.guardianQueries.selectQuarantinedForNode("phone01").executeAsList().size)
        val resolver = WarningHeldSyncResolver(desk.db, desk.store) { now }
        resolver.retry(resolver.list().single { it.kind == EventStore.WARN_SKEW_QUARANTINE })
        assertTrue(desk.db.guardianQueries.selectQuarantinedForNode("phone01").executeAsList().isEmpty())
        assertTrue(activeWarnings(desk, EventStore.WARN_SKEW_QUARANTINE).isEmpty())
        // The peer re-sends (cursor never advanced). Once real time has caught up they apply normally and no
        // stale held copy is left behind (it used to linger in local_quarantine forever).
        desk.clock = now + 3 * day
        val ack = push(phone, desk)
        assertEquals(1L, ack.maxSeqApplied)
        assertFalse(ack.quarantined)
        assertTrue(desk.db.guardianQueries.selectQuarantinedForNode("phone01").executeAsList().isEmpty())
    }

    // ---- #9 / #10 gap, fork, id collision ---------------------------------------------------------------

    @Test
    fun aSeqGapRaisesAWarningAndResyncFromPeerRecovers() = runBlockingTest {
        val phone = Node("phone01", now)
        val desk = Node("desk01", now)
        pin(phone, desk)
        repeat(6) { create(phone, "p$it") }
        // Desk's cursor got ahead of what it stores (e.g. a crash between apply and cursor write elsewhere).
        val peer = checkNotNull(desk.db.vaultFlowQueries.selectSyncPeerByNode("phone01").executeAsOneOrNull())
        desk.db.vaultFlowQueries.upsertSyncPeer("phone01", peer.pubkey, null, 2L, peer.last_seen)

        val ack = push(phone, desk)
        assertEquals(2L, ack.maxSeqApplied)
        assertTrue(ack.heldCount > 0)
        val w = activeWarnings(desk, SyncSession.WARN_SYNC_GAP).single()
        assertEquals("phone01", w.scope)
        assertTrue(w.message_code.startsWith("sync_gap:expected=0:got=3"), w.message_code)

        val resolver = WarningHeldSyncResolver(desk.db, desk.store) { now }
        resolver.retry(resolver.list().single { it.kind == SyncSession.WARN_SYNC_GAP })
        assertTrue(activeWarnings(desk, SyncSession.WARN_SYNC_GAP).isEmpty())
        val healed = push(phone, desk)
        assertEquals(5L, healed.maxSeqApplied)
        assertEquals(0, healed.heldCount)
        assertEquals(6, desk.db.vaultFlowQueries.selectActiveItems().executeAsList().size)
    }

    @Test
    fun aChainForkFromARestoredPeerIsVisibleNotSilent() = runBlockingTest {
        val desk = Node("desk01", now)
        val phone = Node("phone01", now)
        pin(phone, desk)
        create(phone, "p0")
        create(phone, "p1")
        push(phone, desk)
        // The phone is restored from an older backup and writes NEW events at seq 0..2 (same node id, other chain).
        val forked = Node("phone01", now + 1_000L)
        create(forked, "f0")
        create(forked, "f1")
        create(forked, "f2")
        val forkPush = forked.session.buildPush(SyncMessage.Hello("desk01", null, 1L))
        val ack = desk.session.receivePush(forkPush)
        assertEquals(1L, ack.maxSeqApplied, "nothing past the fork is applied")
        val w = activeWarnings(desk, SyncSession.WARN_SYNC_FORK).single()
        assertEquals("phone01", w.scope)
        assertTrue(w.message_code.startsWith("sync_fork:expected=2:got=2"), w.message_code)
    }

    @Test
    fun anIdCollisionIsRejectedNotCountedAsDuplicate() = runBlockingTest {
        val phone = Node("phone01", now)
        val desk = Node("desk01", now)
        pin(phone, desk)
        create(phone, "p0")
        val rec = phone.store.readAllRawEvents().single()
        assertIs<RemoteApplyOutcome.Applied>(desk.store.applyRemote(rec))
        assertIs<RemoteApplyOutcome.Duplicate>(desk.store.applyRemote(rec))
        val collision = rec.copy(seq = 1L, hash = "f".repeat(64), prevHash = rec.hash)
        assertIs<RemoteApplyOutcome.Rejected>(desk.store.applyRemote(collision))
    }

    // ---- #14 handshake message 2 cap --------------------------------------------------------------------

    @Test
    fun dialerRefusesAHugeHandshakeMessage2WithoutAllocatingIt() = runBlockingTest {
        val rogue = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val t = Thread {
            runCatching {
                rogue.accept().use { s ->
                    val inp = DataInputStream(s.getInputStream())
                    val len = inp.readInt()
                    inp.readFully(ByteArray(len))
                    DataOutputStream(s.getOutputStream()).apply { writeInt(10 * 1024 * 1024); flush() }
                    Thread.sleep(5_000) // never sends the body: an uncapped reader would wait for 10 MiB
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val a = Node("desk_a", now)
            val key = keyPair()
            a.session.pinPeer(PairingQrPayload("desk_b", hex(keyPair().publicKey), "0".repeat(64), ""))
            val started = System.currentTimeMillis()
            val e = assertFailsWith<IllegalArgumentException> {
                DesktopTcpSyncClient("desk_a", key, ByteArray(32), a.session).syncWith("127.0.0.1", rogue.localPort, "desk_b")
            }
            assertTrue(e.message.orEmpty().contains("frame length"), e.message)
            assertTrue(System.currentTimeMillis() - started < 4_000, "fails at the header, not at a read timeout")
        } finally {
            rogue.close()
            t.interrupt()
        }
    }

    // ---- #15 one-sided pairing ------------------------------------------------------------------------

    /** Commits the pairing like the real policy, then "loses" the PAIR_OK (the socket dies before it is sent). */
    private class LosesFirstConfirmation(private val real: KeyringResponderPolicy) : SyncResponderPolicy by real {
        @Volatile var lose = true
        override fun completePairing(remoteStaticHex: String, pair: SyncPairWire): Boolean {
            val ok = real.completePairing(remoteStaticHex, pair)
            if (lose) {
                lose = false
                throw IOException("confirmation lost")
            }
            return ok
        }
    }

    @Test
    fun aLostPairingConfirmationIsRecoveredByPairingAgain() = runBlockingTest {
        val a = Node("desk_a", now)
        val b = Node("desk_b", now)
        val ringA = SyncKeyring(a.db, "desk_a") { System.currentTimeMillis() }
        val ringB = SyncKeyring(b.db, "desk_b") { System.currentTimeMillis() }
        val offers = PairingOfferBook({ System.currentTimeMillis() })
        val policy = LosesFirstConfirmation(KeyringResponderPolicy("desk_b", ringB, offers, SyncPeerLocks()))
        val server = DesktopTcpSyncServer("desk_b", ringB.staticKey(), b.session, policy, InetAddress.getLoopbackAddress(), 0)
        server.start()
        try {
            val lan = "127.0.0.1:${server.boundPort}"
            val offer1 = offers.create("desk_b", ringB.staticPublicHex(), lan)
            assertFailsWith<Exception> { TcpSyncPairing.pair("desk_a", ringA, offer1.payload, "127.0.0.1:1") }
            assertTrue(ringB.isPaired("desk_a") && !ringA.isPaired("desk_b"), "one-sided after the lost confirmation")

            // Owner simply shows a new code and pairs again: no Unpair needed.
            val offer2 = offers.create("desk_b", ringB.staticPublicHex(), lan)
            assertEquals("desk_b", TcpSyncPairing.pair("desk_a", ringA, offer2.payload, "127.0.0.1:1"))
            create(a, "after-pairing")
            val stats = TcpSyncPeerConnector(ringA, a.session).syncOnce(SyncPeerTarget("desk_b", lan))
            assertEquals(1, stats.sent)
            assertEquals(1, b.db.vaultFlowQueries.selectActiveItems().executeAsList().size)

        } finally {
            server.close()
        }
    }
}
