package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.sync.BytePipeServer
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.KeyringResponderPolicy
import com.vaultflow.shared.sync.LocalBytePipe
import com.vaultflow.shared.sync.PairingOfferBook
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeFrameChannel
import com.vaultflow.shared.sync.PipeSyncPeerConnector
import com.vaultflow.shared.sync.PipeTarget
import com.vaultflow.shared.sync.SasCommitWire
import com.vaultflow.shared.sync.SasInitiator
import com.vaultflow.shared.sync.SasOutcome
import com.vaultflow.shared.sync.SasPairing
import com.vaultflow.shared.sync.SasPairingException
import com.vaultflow.shared.sync.SasPairingWindow
import com.vaultflow.shared.sync.SasPrompt
import com.vaultflow.shared.sync.SasResponder
import com.vaultflow.shared.sync.SasResponderHooks
import com.vaultflow.shared.sync.SasRevealWire
import com.vaultflow.shared.sync.SyncCoordinator
import com.vaultflow.shared.sync.SyncFrameChannel
import com.vaultflow.shared.sync.SyncKeyring
import com.vaultflow.shared.sync.SyncPeerLocks
import com.vaultflow.shared.sync.SyncPeerTarget
import com.vaultflow.shared.sync.SyncSession
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256

/**
 * 6-digit numeric-comparison pairing (owner decision 2026-12-26): SAS/commitment math, the Desk pairing
 * window (single use, 5 min, 3 attempts, Don't match), the two-node handshake over an in-memory pipe,
 * the REAL Desk listener through the phone's dumb byte pipe, and the full-history first sync.
 */
class SasPairingTest {
    private var now = 1_766_565_000_000L

    // ---- math -------------------------------------------------------------------------------------

    @Test
    fun sameInputsGiveSameSixDigits() {
        val h = SHA256().digest("hs".encodeToByteArray())
        val nd = ByteArray(16) { it.toByte() }
        val np = ByteArray(16) { (it * 3).toByte() }
        val a = SasPairing.format(SasPairing.sas(h, nd, np))
        assertEquals(a, SasPairing.format(SasPairing.sas(h.copyOf(), nd.copyOf(), np.copyOf())))
        assertTrue(Regex("""^\d\d\d \d\d\d$""").matches(a), a)
        assertEquals("000 042", SasPairing.format(42))
        assertTrue(SasPairing.sas(h, nd, np) in 0..999_999)
    }

    @Test
    fun manInTheMiddleHandshakeHashesGiveDifferentDigits() {
        // A MITM runs two handshakes: the phone's hash differs from the Desk's. Deterministic sample of 2000.
        val nd = ByteArray(16) { 7 }
        val np = ByteArray(16) { 9 }
        val base = SasPairing.sas(SHA256().digest("real".encodeToByteArray()), nd, np)
        val same = (0 until 2000).count { i -> SasPairing.sas(SHA256().digest("mitm-$i".encodeToByteArray()), nd, np) == base }
        assertEquals(0, same, "a different handshake hash must (overwhelmingly) give different digits")
        // Changing either nonce changes the digits too.
        assertNotEquals(base, SasPairing.sas(SHA256().digest("real".encodeToByteArray()), ByteArray(16) { 8 }, np))
    }

    @Test
    fun commitmentBindsTheNonce() {
        val nd = SasPairing.randomNonce()
        val c = SasPairing.commitment(nd)
        assertTrue(SasPairing.verifyCommitment(c, nd))
        assertFalse(SasPairing.verifyCommitment(c, SasPairing.randomNonce()))
        assertFalse(SasPairing.verifyCommitment(c.copyOf(16), nd))
    }

    // ---- window -----------------------------------------------------------------------------------

    @Test
    fun windowLocksOutAfterThreeAttempts() = runBlockingTest {
        val w = SasPairingWindow({ now })
        assertNull(w.beginAttempt(), "closed window refuses")
        w.open()
        repeat(2) {
            val a = assertNotNull(w.beginAttempt())
            assertNull(w.beginAttempt(), "one attempt at a time")
            w.finish(a, SasOutcome.FAILED)
            assertTrue(w.state.value.open)
        }
        val third = assertNotNull(w.beginAttempt())
        w.finish(third, SasOutcome.FAILED)
        assertFalse(w.state.value.open)
        assertEquals(SasOutcome.LOCKED_OUT, w.state.value.outcome)
        assertNull(w.beginAttempt())
    }

    @Test
    fun windowExpiresAfterFiveMinutesAndIsSingleUse() = runBlockingTest {
        val w = SasPairingWindow({ now })
        w.open()
        now += SasPairing.WINDOW_MS
        assertNull(w.beginAttempt())
        assertEquals(SasOutcome.EXPIRED, w.state.value.outcome)
        w.open()
        val a = assertNotNull(w.beginAttempt())
        w.finish(a, SasOutcome.PAIRED)
        assertNull(w.beginAttempt(), "single use: closed after a successful pairing")
        w.open()
        val b = assertNotNull(w.beginAttempt())
        w.show(b, "123 456", "n_aaaaaaaaaaaa")
        w.decide(false)
        assertFalse(w.awaitDecision(b, 1_000))
    }

    // ---- two nodes over an in-memory pipe ---------------------------------------------------------

    private class MemChannel(private val inbox: Channel<ByteArray>, private val outbox: Channel<ByteArray>) : SyncFrameChannel {
        override suspend fun writeFrame(data: ByteArray) = outbox.send(data)
        override suspend fun readFrame(maxLen: Int): ByteArray = inbox.receive().also { require(it.size <= maxLen) }
    }

    private fun memPair(): Pair<SyncFrameChannel, SyncFrameChannel> {
        val ab = Channel<ByteArray>(Channel.UNLIMITED)
        val ba = Channel<ByteArray>(Channel.UNLIMITED)
        return MemChannel(ba, ab) to MemChannel(ab, ba)
    }

    private class Node(val id: String, val db: VaultFlowDatabase, val store: EventStore, val session: SyncSession, val ring: SyncKeyring)

    private fun node(clock: () -> Long = { now }): Node {
        val id = NodeId.generate()
        val db = createTestDatabase()
        val store = EventStore(db, id, clock)
        return Node(id, db, store, SyncSession(id, db, store, clock), SyncKeyring(db, id, clock))
    }

    /** Responder half over [ch] exactly as the Desk listener runs it (after the MAGIC frame). */
    private suspend fun respond(ch: SyncFrameChannel, desk: Node, window: SasPairingWindow, attempt: Long, policy: KeyringResponderPolicy): String {
        assertTrue(SasPairing.isMagic(ch.readFrame(64)))
        val t = SasPairing.handshake(ch, desk.ring.staticKey(), initiator = false)
        return SasResponder.serve(t, ch, attempt, window, desk.id, "Test-Laptop", "127.0.0.1:47811", null, policy::completePairing)
    }

    @Test
    fun twoNodesPairOverInMemoryPipeAndSeeTheSameDigits() = runBlockingTest {
        val desk = node()
        val phone = node()
        val window = SasPairingWindow({ now })
        window.open()
        val attempt = assertNotNull(window.beginAttempt())
        val policy = KeyringResponderPolicy(desk.id, desk.ring, PairingOfferBook({ now }), SyncPeerLocks())
        val (pc, dc) = memPair()
        var phoneDigits: String? = null
        coroutineScope {
            val served = async { respond(dc, desk, window, attempt, policy) }
            val deskDigits = async {
                withTimeout(5_000) {
                    while (!window.state.value.awaitingDecision) delay(5)
                    window.state.value.digits.also { window.decide(true) } // the Desk owner taps Match
                }
            }
            val paired = SasInitiator.pair(pc, phone.id, phone.ring, "127.0.0.1:47811", "") { p: SasPrompt ->
                phoneDigits = p.digits
                assertEquals("Test-Laptop", p.peerName)
                true
            }
            assertEquals(desk.id, paired)
            assertEquals(phone.id, served.await())
            assertEquals(deskDigits.await(), phoneDigits, "both screens show the same 6 digits")
        }
        assertTrue(phone.ring.isPaired(desk.id) && desk.ring.isPaired(phone.id))
        assertEquals(SasOutcome.PAIRED, window.state.value.outcome)
        val pinnedOnPhone = phone.ring.pairedPeers().single()
        assertEquals(SasPairing.hexOf(desk.ring.staticKey().publicKey), pinnedOnPhone.pubkeyHex)
        assertEquals("127.0.0.1:47811", pinnedOnPhone.lanHint)
        assertTrue(phone.ring.sessionPskForNode(desk.id)!!.contentEquals(desk.ring.sessionPskForNode(phone.id)!!), "same 32-byte session PSK pinned")
    }

    @Test
    fun commitmentMismatchAbortsAndPinsNothing() = runBlockingTest {
        val phone = node()
        val evil = node()
        val (pc, dc) = memPair()
        val json = Json { encodeDefaults = true }
        coroutineScope {
            launch {
                dc.readFrame(64)
                val t = SasPairing.handshake(dc, evil.ring.staticKey(), initiator = false)
                val committed = SasPairing.randomNonce()
                SasPairing.send(t, dc, json.encodeToString(SasCommitWire(node = evil.id, name = "Evil", c = SasPairing.hexOf(SasPairing.commitment(committed)))))
                SasPairing.recv(t, dc) // phone nonce
                // Reveals a DIFFERENT nonce than it committed to (trying to steer the digits): must abort.
                SasPairing.send(t, dc, json.encodeToString(SasRevealWire(nd = SasPairing.hexOf(SasPairing.randomNonce()))))
            }
            val e = assertFailsWith<SasPairingException> {
                SasInitiator.pair(pc, phone.id, phone.ring, "127.0.0.1:47811", "") { error("digits must not be shown") }
            }
            assertEquals(SasPairingException.COMMIT_MISMATCH, e.code)
        }
        assertTrue(phone.ring.pairedPeers().isEmpty())
    }

    // ---- real Desk listener through the phone's dumb pipe ------------------------------------------

    /** LINK stand-in: opaque TCP bytes only. */
    private class SocketPipe : BytePipeServer {
        private val streams = ConcurrentHashMap<Int, Socket>()
        private val next = AtomicInteger(1)

        override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int {
            val s = Socket()
            return try {
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                next.getAndIncrement().also { streams[it] = s }
            } catch (_: Exception) {
                PipeCodes.CONNECT_FAILED
            }
        }

        override fun send(handle: Int, bytes: ByteArray): Int {
            val s = streams[handle] ?: return PipeCodes.BAD_HANDLE
            return try {
                s.getOutputStream().write(bytes)
                PipeCodes.OK
            } catch (_: Exception) {
                PipeCodes.IO
            }
        }

        override fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?> {
            val s = streams[handle] ?: return PipeCodes.BAD_HANDLE to null
            val buf = ByteArray(maxBytes)
            return try {
                s.soTimeout = timeoutMs
                val n = s.getInputStream().read(buf)
                if (n < 0) PipeCodes.EOF to null else n to buf.copyOf(n)
            } catch (_: SocketTimeoutException) {
                0 to ByteArray(0)
            } catch (_: Exception) {
                PipeCodes.IO to null
            }
        }

        override fun close(handle: Int) {
            streams.remove(handle)?.close()
        }
    }

    private class Desk(val node: Node, val window: SasPairingWindow, val server: DesktopTcpSyncServer) : AutoCloseable {
        val address get() = "127.0.0.1:${server.boundPort}"
        override fun close() = server.close()
    }

    private fun desk(n: Node, autoConfirm: Boolean): Desk {
        val window = SasPairingWindow({ System.currentTimeMillis() }, autoConfirm = autoConfirm)
        lateinit var srv: DesktopTcpSyncServer
        val policy = KeyringResponderPolicy(
            n.id, n.ring, PairingOfferBook({ now }), SyncPeerLocks(),
            sas = SasResponderHooks(window, "Test-Laptop", { "127.0.0.1:${srv.boundPort}" }, { null }),
        )
        srv = DesktopTcpSyncServer(n.id, n.ring.staticKey(), n.session, policy, InetAddress.getByName("127.0.0.1"), 0)
        srv.start()
        return Desk(n, window, srv)
    }

    private suspend fun phonePair(pipe: LocalBytePipe, phone: Node, address: String, match: Boolean = true): Result<String> = runCatching {
        val (host, port) = address.substringBefore(':') to address.substringAfter(':').toInt()
        val h = pipe.open(PipeTarget(host, port, ""), 5_000)
        try {
            SasInitiator.pair(PipeFrameChannel(pipe, h, frameTimeoutMs = 10_000, nowMs = { System.currentTimeMillis() }), phone.id, phone.ring, address, "") { match }
        } finally {
            pipe.close(h)
        }
    }

    private fun events(db: VaultFlowDatabase) = db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size

    private fun readModel(db: VaultFlowDatabase) = db.vaultFlowQueries.selectActiveItems().executeAsList()
        .map { listOf(it.id, it.title, it.status, it.priority, it.due_at, it.updated_at) }.sortedBy { it[0].toString() }

    @Test
    fun newlyPairedPhoneAndDeskExchangeTheFullHistoryBothWays() = runBlockingTest {
        val phone = node { now + 300 }
        val deskNode = node()
        val phoneCaptures = CaptureHandler(phone.store, clockNowMs = { now + 300 })
        while (events(phone.db) < 99) phoneCaptures.capture("SYNTHETIC phone history ${events(phone.db)}", source = "widget")
        val deskCaptures = CaptureHandler(deskNode.store, clockNowMs = { now })
        while (events(deskNode.db) < 3) deskCaptures.capture("SYNTHETIC desk ${events(deskNode.db)}", source = "desk")
        val ePhone = events(phone.db)
        val eDesk = events(deskNode.db)
        desk(deskNode, autoConfirm = true).use { d ->
            d.window.open()
            val pipe = LocalBytePipe(SocketPipe())
            val r = phonePair(pipe, phone, d.address)
            assertTrue(r.isSuccess, "pairing: ${r.exceptionOrNull()}")
            assertTrue(deskNode.ring.isPaired(phone.id))
            // First sync exactly as the phone runs it (coordinator -> pipe connector -> real listener).
            val coord = SyncCoordinator(
                peers = { phone.ring.pairedPeers().map { SyncPeerTarget(it.node, it.lanHint, it.routes.fallbacks()) } },
                connector = PipeSyncPeerConnector(pipe, phone.ring, phone.session) { System.currentTimeMillis() },
                locks = SyncPeerLocks(),
                clockNowMs = { now },
            )
            val rep = coord.syncNow("paired")
            assertTrue(rep.ok, "sync: ${rep.sessions.map { it.error }}")
            assertEquals(ePhone, rep.sessions.sumOf { it.sent }, "the phone sent ALL its history, not only new events")
            assertEquals(eDesk, rep.sessions.sumOf { it.received })
            assertEquals(ePhone + eDesk, events(phone.db))
            assertEquals(ePhone + eDesk, events(deskNode.db))
            assertEquals(readModel(phone.db), readModel(deskNode.db), "identical read models")
            val again = coord.syncNow("again")
            assertEquals(0, again.sessions.sumOf { it.sent + it.received })
        }
    }

    @Test
    fun dontMatchOnEitherSideAbortsAndPinsNothing() = runBlockingTest {
        val phone = node()
        val deskNode = node()
        desk(deskNode, autoConfirm = false).use { d ->
            val pipe = LocalBytePipe(SocketPipe())
            // Window closed: refused before any handshake.
            assertEquals(SasPairingException.WINDOW_CLOSED, (phonePair(pipe, phone, d.address).exceptionOrNull() as SasPairingException).code)

            // Desk owner taps Don't match.
            d.window.open()
            coroutineScope {
                // Own thread: the phone side blocks this test thread in socket reads (like LINK's binder calls).
                launch(Dispatchers.Default) {
                    withTimeout(5_000) { while (!d.window.state.value.awaitingDecision) delay(5) }
                    d.window.decide(false)
                }
                val e = phonePair(pipe, phone, d.address).exceptionOrNull() as SasPairingException
                assertEquals(SasPairingException.REJECTED_BY_PEER, e.code)
            }
            assertFalse(d.window.state.value.open)
            assertEquals(SasOutcome.MISMATCH_HERE, d.window.state.value.outcome)

            // Phone owner taps Don't match.
            d.window.open()
            val e2 = phonePair(pipe, phone, d.address, match = false).exceptionOrNull() as SasPairingException
            assertEquals(SasPairingException.REJECTED_HERE, e2.code)
            withTimeout(5_000) { while (d.window.state.value.open) delay(5) }
            assertEquals(SasOutcome.MISMATCH_PEER, d.window.state.value.outcome)
        }
        assertTrue(phone.ring.pairedPeers().isEmpty())
        assertTrue(deskNode.ring.pairedPeers().isEmpty())
    }
}
