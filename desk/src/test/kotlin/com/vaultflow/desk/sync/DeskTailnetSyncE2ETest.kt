package com.vaultflow.desk.sync

import com.vaultflow.shared.sync.BytePipeServer
import com.vaultflow.shared.sync.DialRoute
import com.vaultflow.shared.sync.LocalBytePipe
import com.vaultflow.shared.sync.PipeCodes
import com.vaultflow.shared.sync.PipeDialOrder
import com.vaultflow.shared.sync.PhoneSyncService
import com.vaultflow.shared.sync.SyncKeyring
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * Owner decision 2026-12-26 (sync over Tailscale), end to end through the REAL code paths:
 * Desk = DeskSyncService with its LAN listener (127.0.0.1) AND its Tailscale listener (a second loopback
 * address, 127.0.0.2, standing in for 100.x: the true boundary is the OS interface); phone = the shared
 * PhoneSyncService -> PipeSyncPeerConnector -> BytePipe; the "LINK" pipe below runs LINK's shared connect
 * order ([PipeDialOrder]) over real sockets. The LAN hint is dead (devices apart), so the phone must reach
 * the Desk over the tailnet hint from the pairing code, or the owner-typed laptop address.
 */
class DeskTailnetSyncE2ETest {
    private val nodes = mutableListOf<DeskSyncNode>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Dumb byte pipe like LINK's SocketPipeEngine, using the same shared dial order; records attempts. */
    private class LinkLikePipe : BytePipeServer {
        val attempts = CopyOnWriteArrayList<Pair<DialRoute, Boolean>>()
        private val streams = ConcurrentHashMap<Int, Socket>()
        private val next = AtomicInteger(1)

        override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int): Int =
            open(host, port, serviceName, connectTimeoutMs, emptyList())

        override fun open(host: String, port: Int, serviceName: String, connectTimeoutMs: Int, fallbacks: List<String>): Int {
            if (!PipeDialOrder.hasAnyTarget(host, port, fallbacks)) return PipeCodes.BAD_ARGS
            val s = PipeDialOrder.dial(
                host, port, serviceName, fallbacks, connectTimeoutMs,
                nsd = { _, _ -> emptyList() },
                connect = { c ->
                    val sock = Socket()
                    try {
                        sock.connect(InetSocketAddress(InetAddress.getByName(c.host), c.port), c.timeoutMs)
                        sock
                    } catch (_: Exception) {
                        sock.close()
                        null
                    }
                },
                onAttempt = { c, ok -> attempts += c.route to ok },
            ) ?: return PipeCodes.CONNECT_FAILED
            return next.getAndIncrement().also { streams[it] = s }
        }

        override fun send(handle: Int, bytes: ByteArray): Int {
            val s = streams[handle] ?: return PipeCodes.BAD_HANDLE
            s.getOutputStream().write(bytes)
            s.getOutputStream().flush()
            return PipeCodes.OK
        }

        override fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): Pair<Int, ByteArray?> {
            val s = streams[handle] ?: return PipeCodes.BAD_HANDLE to null
            val buf = ByteArray(maxBytes)
            return try {
                s.soTimeout = timeoutMs.coerceAtLeast(1)
                val n = s.getInputStream().read(buf)
                if (n < 0) PipeCodes.EOF to null else n to buf.copyOf(n)
            } catch (_: SocketTimeoutException) {
                0 to ByteArray(0)
            }
        }

        override fun close(handle: Int) {
            streams.remove(handle)?.close()
        }
    }

    private fun node(name: String, tailnet: (() -> String?)? = null, loopback: Boolean = true, interfaces: () -> List<LanInterface> = { emptyList() }): DeskSyncNode {
        val dir = Files.createTempDirectory("vf-tailnet-$name").toFile()
        return DeskSyncNode(dir, autoTick = false, tailnet = tailnet, loopbackMode = loopback, interfaces = interfaces).also { nodes += it }
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        nodes.forEach { it.close() }
        nodes.forEach { n -> runCatching { n.profileDir.deleteRecursively() } }
    }

    private fun deadLoopbackPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private suspend fun phone(pipe: LinkLikePipe): Pair<DeskSyncNode, PhoneSyncService> {
        val p = node("phone")
        p.runtime.start()
        p.runtime.awaitReady()
        val svc = PhoneSyncService(p.runtime, p.nodeId, LocalBytePipe(pipe), scope, { System.currentTimeMillis() }, autoTick = false)
        svc.start()
        return p to svc
    }

    private suspend fun itemIds(n: DeskSyncNode) = n.db().vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet()

    @Test
    fun phonePairsAndSyncsOverTheTailnetHintWhenTheLanIsDead() = runBlocking {
        val desk = node("desk", tailnet = { "127.0.0.2" })
        desk.start()
        val st = desk.sync.state.value
        val ts = assertNotNull(st.tailnet, "Tailscale listener bound: ${st.listenerStatus}")
        assertTrue(ts.startsWith("127.0.0.2:"), ts)
        assertEquals("127.0.0.2", desk.sync.tailnetBoundAddress?.hostAddress)
        assertFalse(desk.sync.tailnetBoundAddress!!.isAnyLocalAddress, "never the wildcard")
        assertEquals(st.listening!!.substringAfter(':'), ts.substringAfter(':'), "same port on LAN and Tailscale")
        assertTrue(st.listenerStatus.contains("Tailscale"), st.listenerStatus)

        val offer = assertNotNull(desk.sync.createPairingOffer())
        assertEquals(ts, offer.payload.tsHint, "pairing code carries ts_hint")
        // Devices apart: the LAN hint in the code no longer answers.
        val apartCode = offer.payload.copy(lanHint = "127.0.0.1:${deadLoopbackPort()}").encode()

        val pipe = LinkLikePipe()
        val (phoneNode, phone) = phone(pipe)
        val paired = phone.pairWithCode(apartCode)
        assertTrue(paired.isSuccess, "pairing over the tailnet: ${paired.exceptionOrNull()}")
        assertEquals(listOf(DialRoute.LAN_HINT to false, DialRoute.MANUAL to true), pipe.attempts.toList(), "LAN first, then the ts hint")
        val peer = phone.state.value.peers.single()
        assertEquals(ts, peer.tailnetHint)
        assertFalse(peer.needsLaptopAddress, "code had ts_hint: no laptop-address field")

        val fromPhone = phoneNode.runtime.submitCapture("SYNTHETIC tailnet phone capture").itemId.value
        phoneNode.runtime.flushPending()
        val fromDesk = desk.runtime.submitCapture("SYNTHETIC tailnet desk capture").itemId.value
        desk.runtime.flushPending()
        pipe.attempts.clear()
        val report = phone.syncNow("test_tailnet")
        assertTrue(report.ok, "sync over the tailnet: $report")
        assertEquals(DialRoute.MANUAL to true, pipe.attempts.last(), "reached the Desk on its Tailscale listener")
        assertTrue(fromPhone in itemIds(desk), "phone -> Desk over Tailscale")
        assertTrue(fromDesk in itemIds(phoneNode), "Desk -> phone over Tailscale")
        assertEquals(itemIds(desk), itemIds(phoneNode))
    }

    @Test
    fun oldCodeWithoutTsHintUsesTheOwnerTypedLaptopAddress() = runBlocking {
        val desk = node("desk-old", tailnet = { "127.0.0.2" })
        desk.start()
        val offer = assertNotNull(desk.sync.createPairingOffer())
        val oldCode = offer.payload.copy(tsHint = null).encode()
        assertFalse(oldCode.contains("tsHint"))

        val pipe = LinkLikePipe()
        val (phoneNode, phone) = phone(pipe)
        assertTrue(phone.pairWithCode(oldCode).isSuccess, "old code pairs over the LAN")
        val peer = phone.state.value.peers.single()
        assertTrue(peer.needsLaptopAddress, "no ts_hint: the pairing screen shows the laptop-address field")
        assertFalse(phone.setLaptopAddress(peer.node, "8.8.8.8"), "public addresses are refused")
        assertTrue(phone.setLaptopAddress(peer.node, "127.0.0.2"), "typed address (loopback stands in for 100.x)")
        assertEquals("127.0.0.2:${desk.sync.state.value.listening!!.substringAfter(':')}", phone.state.value.peers.single().manualAddress)

        // Apart: the stored LAN hint goes dead; the typed address must survive re-storing the peer.
        val ring = SyncKeyring(phoneNode.db(), phoneNode.nodeId) { System.currentTimeMillis() }
        val psk = assertNotNull(ring.sessionPskForNode(desk.nodeId))
        ring.storePairedPeer(desk.nodeId, ring.pairedPeers().single().pubkeyHex, psk, "127.0.0.1:${deadLoopbackPort()}")
        assertNotNull(ring.pairedPeers().single().manualAddress)

        val id = phoneNode.runtime.submitCapture("SYNTHETIC manual address capture").itemId.value
        phoneNode.runtime.flushPending()
        pipe.attempts.clear()
        val report = phone.syncNow("test_manual")
        assertTrue(report.ok, "sync over the typed address: $report")
        assertEquals(listOf(DialRoute.LAN_HINT to false, DialRoute.MANUAL to true), pipe.attempts.toList())
        assertTrue(id in itemIds(desk))
    }

    @Test
    fun noTailscaleListenerWhenOffOrNotATailnetAddress() = runBlocking {
        // Turned off in settings: LAN only, code without ts_hint.
        val off = node("desk-off", tailnet = { "127.0.0.2" })
        off.start(enable = false)
        off.sync.applySettings(DeskSyncSettings(enabled = true, bindAddress = "", port = 0, tailscale = false))
        assertNull(off.sync.state.value.tailnet)
        assertNull(off.sync.tailnetBoundAddress)
        assertNull(assertNotNull(off.sync.createPairingOffer()).payload.tsHint)

        // Real mode: a public "Tailscale" address and no LAN interface -> nothing is bound at all.
        val real = node("desk-real", tailnet = { "8.8.8.8" }, loopback = false)
        real.start(enable = false)
        real.sync.applySettings(DeskSyncSettings(enabled = true, bindAddress = "", port = 0))
        assertNull(real.sync.state.value.listening)
        assertNull(real.sync.boundAddress)
        // Real mode refuses loopback as a tailnet stand-in too.
        val loop = node("desk-loop", tailnet = { "127.0.0.2" }, loopback = false)
        loop.start(enable = false)
        loop.sync.applySettings(DeskSyncSettings(enabled = true, bindAddress = "", port = 0))
        assertNull(loop.sync.boundAddress)
    }
}
