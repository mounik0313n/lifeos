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
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeFrameChannel
import com.vaultflow.shared.sync.PipeSyncPeerConnector
import com.vaultflow.shared.sync.PipeTarget
import com.vaultflow.shared.sync.SyncInitiator
import com.vaultflow.shared.sync.SyncKeyring
import com.vaultflow.shared.sync.SyncPeerLocks
import com.vaultflow.shared.sync.SyncPeerTarget
import com.vaultflow.shared.sync.SyncSession
import java.io.ByteArrayOutputStream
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
import kotlin.test.assertTrue

/**
 * CONTRACT (§9, phone completion): the PHONE side (PipeSyncPeerConnector / SyncInitiator.pair over
 * PipeFrameChannel over a BytePipe) against the REAL Desk responder (DesktopTcpSyncServer +
 * KeyringResponderPolicy + PairingOfferBook) over loopback TCP. The test pipe server stands in for LINK's
 * SocketPipeEngine (true boundary: network socket) and returns deliberately tiny chunks so frame
 * reassembly is exercised. It also records every byte LINK would see: no plaintext, no PSK.
 */
class PhoneDeskPipeSyncContractTest {
    private var now = 1_766_565_000_000L

    /** Dumb TCP pipe like LINK's SocketPipeEngine: opaque bytes, records what passes through. */
    private class RecordingSocketPipe(private val maxChunk: Int) : BytePipeServer {
        val seen = ByteArrayOutputStream()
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
            synchronized(seen) { seen.write(bytes) }
            s.getOutputStream().write(bytes)
            s.getOutputStream().flush()
            return PipeCodes.OK
        }

        override fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?> {
            val s = streams[handle] ?: return PipeCodes.BAD_HANDLE to null
            val buf = ByteArray(minOf(maxBytes, maxChunk))
            return try {
                s.soTimeout = timeoutMs
                val n = s.getInputStream().read(buf)
                if (n < 0) PipeCodes.EOF to null else n to buf.copyOf(n).also { synchronized(seen) { seen.write(it) } }
            } catch (_: SocketTimeoutException) {
                0 to ByteArray(0)
            }
        }

        override fun close(handle: Int) {
            streams.remove(handle)?.close()
        }
    }

    private class Node(val id: String, val db: VaultFlowDatabase, val store: EventStore, val session: SyncSession, val ring: SyncKeyring)

    private fun node(clock: () -> Long): Node {
        val id = NodeId.generate()
        val db = createTestDatabase()
        val store = EventStore(db, id, clock)
        return Node(id, db, store, SyncSession(id, db, store, clock), SyncKeyring(db, id, clock))
    }

    private fun items(db: VaultFlowDatabase) = db.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet()

    @Test
    fun phonePairsAndSyncsWithRealDeskResponderThroughDumbPipe() = runBlockingTest {
        val desk = node { now }
        val phone = node { now + 300 }
        val offers = PairingOfferBook({ now })
        val policy = KeyringResponderPolicy(desk.id, desk.ring, offers, SyncPeerLocks())
        val server = DesktopTcpSyncServer(desk.id, desk.ring.staticKey(), desk.session, policy, InetAddress.getByName("127.0.0.1"), 0)
        server.start()
        val pipeServer = RecordingSocketPipe(maxChunk = 7)
        val pipe = LocalBytePipe(pipeServer)
        try {
            val offer = offers.create(desk.id, desk.ring.staticPublicHex(), "127.0.0.1:${server.boundPort}")
            // Phone pairs exactly as PhoneSyncService does: decode the scanned code, dial via the pipe.
            val payload = PairingQrPayload.decode(offer.code)
            val h = pipe.open(PipeTarget("127.0.0.1", server.boundPort, desk.id), 5_000)
            val paired = SyncInitiator.pair(PipeFrameChannel(pipe, h, nowMs = { System.currentTimeMillis() }), phone.id, phone.ring, payload, myLanHint = "")
            pipe.close(h)
            assertEquals(desk.id, paired)
            assertTrue(phone.ring.isPaired(desk.id))
            assertTrue(desk.ring.isPaired(phone.id), "Desk pinned the phone")
            assertEquals("", desk.ring.pairedPeers().single().lanHint, "phone never listens: Desk never dials it")

            // Pairing code is single use.
            val h2 = pipe.open(PipeTarget("127.0.0.1", server.boundPort, desk.id), 5_000)
            val third = node { now }
            assertFailsWith<Exception> {
                SyncInitiator.pair(PipeFrameChannel(pipe, h2, frameTimeoutMs = 5_000, nowMs = { System.currentTimeMillis() }), third.id, third.ring, payload, "")
            }
            pipe.close(h2)

            val secretTitle = "SYNTHETIC-phone-capture-7f3a"
            val rPhone = CaptureHandler(phone.store, clockNowMs = { now + 300 }).capture(secretTitle, source = "widget")
            val rDesk = CaptureHandler(desk.store, clockNowMs = { now }).capture("SYNTHETIC-desk-capture", source = "desk")

            val connector = PipeSyncPeerConnector(pipe, phone.ring, phone.session) { System.currentTimeMillis() }
            val stats = connector.syncOnce(SyncPeerTarget(desk.id, payload.lanHint))
            assertTrue(stats.sent >= 1 && stats.received >= 1, "both directions moved events: $stats")
            assertEquals(setOf(rPhone.itemId.value, rDesk.itemId.value), items(phone.db))
            assertEquals(items(phone.db), items(desk.db))

            // Second round: idempotent, cursors advanced.
            val again = connector.syncOnce(SyncPeerTarget(desk.id, payload.lanHint))
            assertEquals(0, again.received)
            assertEquals(0, again.sent)

            // LINK saw only ciphertext: no capture text, no session/one-time PSK, no node-local plaintext JSON.
            val wire = String(pipeServer.seen.toByteArray(), Charsets.ISO_8859_1)
            assertFalse(wire.contains(secretTitle), "plaintext capture leaked through the pipe")
            assertFalse(wire.contains("SYNTHETIC-desk-capture"), "plaintext desk capture leaked through the pipe")
            assertFalse(wire.contains(payload.pskHex), "one-time PSK leaked through the pipe")
            assertFalse(wire.contains("\"fromNode\""), "protocol JSON leaked through the pipe")
        } finally {
            server.close()
        }
    }

    @Test
    fun unpairedPhoneIsRefusedByDesk() = runBlockingTest {
        val desk = node { now }
        val phone = node { now }
        val policy = KeyringResponderPolicy(desk.id, desk.ring, PairingOfferBook({ now }), SyncPeerLocks())
        val server = DesktopTcpSyncServer(desk.id, desk.ring.staticKey(), desk.session, policy, InetAddress.getByName("127.0.0.1"), 0)
        server.start()
        try {
            // Phone believes it is paired (forged pin + random PSK) but the Desk has no offer and no pin.
            phone.ring.storePairedPeer(desk.id, desk.ring.staticPublicHex(), SyncKeyring.randomPsk(), "127.0.0.1:${server.boundPort}")
            val connector = PipeSyncPeerConnector(LocalBytePipe(RecordingSocketPipe(64 * 1024)), phone.ring, phone.session) { System.currentTimeMillis() }
            assertFailsWith<Exception> { connector.syncOnce(SyncPeerTarget(desk.id, "127.0.0.1:${server.boundPort}")) }
            assertTrue(items(desk.db).isEmpty())
        } finally {
            server.close()
        }
    }
}
