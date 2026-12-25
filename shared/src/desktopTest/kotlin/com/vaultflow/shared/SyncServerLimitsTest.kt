package com.vaultflow.shared

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.sync.DesktopTcpSyncClient
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.FixedPskResponderPolicy
import com.vaultflow.shared.sync.HandshakeBackoff
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.SyncServerLimits
import com.vaultflow.shared.sync.SyncSession
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import org.kotlincrypto.random.CryptoRand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** T16: connection cap, pre-handshake deadline and per-IP failed-handshake backoff on the real TCP listener. */
class SyncServerLimitsTest {
    private val now = 1_766_565_000_000L

    private fun keyPair(): NoiseKeyPair {
        val priv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        return NoiseKeyPair(priv, platformNoiseCrypto().x25519PublicKey(priv))
    }

    private fun server(limits: SyncServerLimits, clock: () -> Long = System::currentTimeMillis, psk: ByteArray = ByteArray(32)): Pair<DesktopTcpSyncServer, SyncSession> {
        val db = createTestDatabase()
        val session = SyncSession("desk_b", db, EventStore(db, node = "desk_b", clockNowMs = { now }), { now })
        val srv = DesktopTcpSyncServer("desk_b", keyPair(), session, FixedPskResponderPolicy(psk), InetAddress.getLoopbackAddress(), 0, limits, clock)
        srv.start()
        return srv to session
    }

    private fun connect(port: Int): Socket = Socket(InetAddress.getLoopbackAddress(), port).apply { soTimeout = 1_500 }

    /** True if the server closed the socket (EOF / reset) within the socket timeout; false if it is still held open. */
    private fun closedByServer(s: Socket): Boolean = try {
        s.getInputStream().read() == -1
    } catch (e: SocketTimeoutException) {
        false
    } catch (e: Exception) {
        true
    }

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(cond(), "condition not reached in $timeoutMs ms")
    }

    @Test
    fun fifthConcurrentConnectionIsClosedAtAccept() {
        val (srv, _) = server(SyncServerLimits(maxConnections = 4, handshakeTimeoutMs = 20_000))
        val held = (1..4).map { connect(srv.boundPort) }
        try {
            waitFor { srv.stats.active == 4 }
            connect(srv.boundPort).use { extra -> assertTrue(closedByServer(extra), "5th connection refused") }
            assertEquals(1, srv.stats.rejectedFull)
            assertFalse(closedByServer(held.first()), "the 4 held connections stay open (until their deadline)")
        } finally {
            held.forEach { it.close() }
            srv.close()
        }
    }

    @Test
    fun silentOrTricklingPeerIsCutAtTheHandshakeDeadline() {
        val (srv, _) = server(SyncServerLimits(handshakeTimeoutMs = 600, failuresBeforeBackoff = 100))
        try {
            val t0 = System.currentTimeMillis()
            connect(srv.boundPort).use { silent ->
                silent.soTimeout = 3_000
                assertTrue(closedByServer(silent))
            }
            assertTrue(System.currentTimeMillis() - t0 < 2_500, "closed near the 600 ms deadline")
            // Trickle: one byte of a frame length every 200 ms never completes a frame; the watchdog still fires.
            connect(srv.boundPort).use { trickle ->
                val out = trickle.getOutputStream()
                val t1 = System.currentTimeMillis()
                var cut = false
                repeat(20) {
                    if (cut) return@repeat
                    cut = runCatching { out.write(0); out.flush(); Thread.sleep(200) }.isFailure
                }
                trickle.soTimeout = 3_000
                assertTrue(cut || closedByServer(trickle))
                assertTrue(System.currentTimeMillis() - t1 < 3_500)
            }
            waitFor { srv.stats.handshakeFailures >= 2 && srv.stats.active == 0 }
        } finally {
            srv.close()
        }
    }

    @Test
    fun repeatedFailedHandshakesBackOffPerIpThenRecover() {
        var clock = now
        val (srv, _) = server(SyncServerLimits(handshakeTimeoutMs = 2_000, failuresBeforeBackoff = 3, baseBackoffMs = 60_000), clock = { clock })
        try {
            repeat(3) { i ->
                connect(srv.boundPort).use { s ->
                    // A garbage frame larger than the pre-handshake cap: refused before any big allocation.
                    DataOutputStream(s.getOutputStream()).apply { writeInt(10_000_000); flush() }
                    assertTrue(closedByServer(s), "garbage handshake $i fails")
                }
                waitFor { srv.stats.handshakeFailures == (i + 1).toLong() }
            }
            assertEquals(3, srv.backoff.failures("127.0.0.1"))
            connect(srv.boundPort).use { s -> assertTrue(closedByServer(s), "blocked during backoff") }
            assertEquals(1, srv.stats.rejectedBackoff)
            clock += 61_000
            connect(srv.boundPort).use { s -> assertFalse(closedByServer(s), "accepted again after the backoff window") }
        } finally {
            srv.close()
        }
    }

    @Test
    fun legitimateSyncStillWorksAndClearsTheIpBackoff() = runBlockingTest {
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = keyPair()
        val keyB = keyPair()
        val dbA = createTestDatabase()
        val sessionA = SyncSession("desk_a", dbA, EventStore(dbA, node = "desk_a", clockNowMs = { now }), { now })
        val dbB = createTestDatabase()
        val sessionB = SyncSession("desk_b", dbB, EventStore(dbB, node = "desk_b", clockNowMs = { now }), { now })
        sessionA.pinPeer(PairingQrPayload("desk_b", SyncSession.bytesToHex(keyB.publicKey), SyncSession.bytesToHex(psk), ""))
        sessionB.pinPeer(PairingQrPayload("desk_a", SyncSession.bytesToHex(keyA.publicKey), SyncSession.bytesToHex(psk), ""))
        val srv = DesktopTcpSyncServer("desk_b", keyB, sessionB, FixedPskResponderPolicy(psk), InetAddress.getLoopbackAddress(), 0, SyncServerLimits(failuresBeforeBackoff = 5))
        srv.start()
        try {
            connect(srv.boundPort).use { s -> DataOutputStream(s.getOutputStream()).apply { writeInt(99_999); flush() }; closedByServer(s) }
            waitFor { srv.backoff.failures("127.0.0.1") == 1 }
            DesktopTcpSyncClient("desk_a", keyA, psk, sessionA).syncWith("127.0.0.1", srv.boundPort, "desk_b")
            waitFor { srv.backoff.failures("127.0.0.1") == 0 }
            assertEquals(0, srv.stats.rejectedFull + srv.stats.rejectedBackoff)
        } finally {
            srv.close()
        }
    }

    @Test
    fun backoffGrowsExponentiallyIsCappedAndTracksBoundedIps() {
        var t = 0L
        val b = HandshakeBackoff(SyncServerLimits(failuresBeforeBackoff = 2, baseBackoffMs = 1_000, maxBackoffMs = 4_000, maxTrackedIps = 3)) { t }
        b.onFailure("a")
        assertFalse(b.isBlocked("a"))
        b.onFailure("a") // 2nd -> 1 s
        assertTrue(b.isBlocked("a"))
        t = 1_001
        assertFalse(b.isBlocked("a"))
        b.onFailure("a") // 3rd -> 2 s
        t = 2_900
        assertTrue(b.isBlocked("a"))
        repeat(5) { b.onFailure("a") } // capped at 4 s
        t += 4_001
        assertFalse(b.isBlocked("a"))
        listOf("b", "c", "d").forEach { b.onFailure(it) }
        assertEquals(0, b.failures("a"), "oldest IP evicted beyond maxTrackedIps")
        b.onSuccess("d")
        assertEquals(0, b.failures("d"))
    }
}
