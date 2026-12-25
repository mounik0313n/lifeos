package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.sync.DesktopTcpSyncClient
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.SyncSession
import org.kotlincrypto.random.CryptoRand
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * End-to-end Desk <-> Desk sync over REAL localhost TCP sockets + REAL Noise XXpsk3 handshake
 * + real SQLDelight/SQLCipher databases + real SyncSession + EventStore.
 */
class DeskToDeskSyncE2ETest {
    private val now = 1_766_565_000_000L

    private fun genKeyPair(): NoiseKeyPair {
        val priv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        return NoiseKeyPair(priv, platformNoiseCrypto().x25519PublicKey(priv))
    }

    private fun hex(b: ByteArray) = SyncSession.bytesToHex(b)

    /** Simulates the one-time QR pairing: each side pins the other's node id + static key. */
    private fun pair(a: SyncSession, aNode: String, aKey: NoiseKeyPair, b: SyncSession, bNode: String, bKey: NoiseKeyPair, psk: ByteArray) {
        a.pinPeer(PairingQrPayload(bNode, hex(bKey.publicKey), hex(psk), ""))
        b.pinPeer(PairingQrPayload(aNode, hex(aKey.publicKey), hex(psk), ""))
    }

    @Test
    fun realTcpNoiseEncryptedBidirectionalSyncConverges() = runBlockingTest {
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = genKeyPair()
        val keyB = genKeyPair()

        val dbA = createTestDatabase()
        val storeA = EventStore(dbA, node = "desk_a", clockNowMs = { now })
        val sessionA = SyncSession("desk_a", dbA, storeA, { now })

        val dbB = createTestDatabase()
        val storeB = EventStore(dbB, node = "desk_b", clockNowMs = { now + 500L })
        val sessionB = SyncSession("desk_b", dbB, storeB, { now + 500L })

        val rA = CaptureHandler(storeA, clockNowMs = { now }).capture("From Desk A", source = "desk")
        val rB = CaptureHandler(storeB, clockNowMs = { now + 500L }).capture("From Desk B", source = "desk")
        pair(sessionA, "desk_a", keyA, sessionB, "desk_b", keyB, psk)

        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            val clientA = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA)
            val ack = clientA.syncWith(host = "127.0.0.1", port = serverB.boundPort, peerNode = "desk_b")
            assertEquals(1L, ack.maxSeqApplied)
            assertEquals(0, ack.heldCount)

            val itemsA = dbA.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet()
            val itemsB = dbB.vaultFlowQueries.selectActiveItems().executeAsList().map { it.id }.toSet()
            assertEquals(setOf(rA.itemId.value, rB.itemId.value), itemsA)
            assertEquals(itemsA, itemsB)
        } finally {
            serverB.close()
        }
    }

    @Test
    fun pinnedKeyMismatchRefused() = runBlockingTest {
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = genKeyPair()
        val keyB = genKeyPair()
        val wrongKey = genKeyPair()

        val dbA = createTestDatabase()
        val dbB = createTestDatabase()
        val sessionA = SyncSession("desk_a", dbA, EventStore(dbA, "desk_a", { now }), { now })
        val sessionB = SyncSession("desk_b", dbB, EventStore(dbB, "desk_b", { now }), { now })
        // A pinned the WRONG key for desk_b (e.g. a MITM's key): the real desk_b must be refused.
        sessionA.pinPeer(PairingQrPayload("desk_b", hex(wrongKey.publicKey), hex(psk), ""))
        sessionB.pinPeer(PairingQrPayload("desk_a", hex(keyA.publicKey), hex(psk), ""))

        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            val clientA = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA)
            assertFailsWith<SecurityException> {
                clientA.syncWith("127.0.0.1", serverB.boundPort, "desk_b")
            }
        } finally {
            serverB.close()
        }
    }

    @Test
    fun moreThanOneBatchConvergesAcrossSessions() = runBlockingTest {
        // Audit #1: the client used to say HELLO as "pending", so the peer resent seq 0..499 forever.
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = genKeyPair()
        val keyB = genKeyPair()
        // Both directions carry more than one batch: A (client) -> B and B (server) -> A.
        val dbA = createTestDatabase()
        val storeA = EventStore(dbA, node = "desk_a", clockNowMs = { now })
        val sessionA = SyncSession("desk_a", dbA, storeA, { now })
        val dbB = createTestDatabase()
        val storeB = EventStore(dbB, node = "desk_b", clockNowMs = { now })
        val sessionB = SyncSession("desk_b", dbB, storeB, { now })
        pair(sessionA, "desk_a", keyA, sessionB, "desk_b", keyB, psk)
        val total = 1200
        for (batch in 0 until total / 100) {
            storeB.append(
                (0 until 100).map { i ->
                    val n = batch * 100 + i
                    Command.CreateItem(Id("srv-$n"), ItemSnapshot(kind = "task", title = "server $n"))
                },
                Actor.USER,
            )
            storeA.append(
                (0 until 100).map { i ->
                    val n = batch * 100 + i
                    Command.CreateItem(Id("bulk-$n"), ItemSnapshot(kind = "task", title = "bulk $n"))
                },
                Actor.USER,
            )
        }
        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            val clientA = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA)
            val seqs = mutableListOf<Long>()
            val onA = mutableListOf<Int>()
            repeat(4) {
                seqs += clientA.syncWith("127.0.0.1", serverB.boundPort, "desk_b").maxSeqApplied
                onA += dbA.vaultFlowQueries.selectActiveItems().executeAsList().size
            }
            assertEquals(listOf(499L, 999L, total - 1L, total - 1L), seqs, "A->B must advance one batch per session")
            assertEquals(listOf(total + 500, total + 1000, 2 * total, 2 * total), onA, "B->A must advance one batch per session")
            assertEquals(2 * total, dbB.vaultFlowQueries.selectActiveItems().executeAsList().size)
        } finally {
            serverB.close()
        }
    }

    @Test
    fun unpairedPeerWithPskIsRefusedAndWritesNothing() = runBlockingTest {
        // Audit #2: the PSK alone must not be enough; the server pins static keys per node.
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyB = genKeyPair()
        val keyEvil = genKeyPair()
        val dbB = createTestDatabase()
        val sessionB = SyncSession("desk_b", dbB, EventStore(dbB, "desk_b", { now }), { now })
        val dbEvil = createTestDatabase()
        val storeEvil = EventStore(dbEvil, "desk_a", { now })
        val sessionEvil = SyncSession("desk_a", dbEvil, storeEvil, { now })
        CaptureHandler(storeEvil, clockNowMs = { now }).capture("injected", source = "desk")
        // Attacker knows B's key and the PSK and claims to be desk_a, but B paired desk_a with a different key.
        sessionEvil.pinPeer(PairingQrPayload("desk_b", hex(keyB.publicKey), hex(psk), ""))
        sessionB.pinPeer(PairingQrPayload("desk_a", hex(genKeyPair().publicKey), hex(psk), ""))
        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            assertFails { DesktopTcpSyncClient("desk_a", keyEvil, psk, sessionEvil).syncWith("127.0.0.1", serverB.boundPort, "desk_b") }
            assertTrue(dbB.vaultFlowQueries.selectActiveItems().executeAsList().isEmpty(), "Refused peer must write nothing")
        } finally {
            serverB.close()
        }
    }

    @Test
    fun silentClientDoesNotBlockOtherSyncs() = runBlockingTest {
        // Audit #18: one connected-but-silent socket used to block the single accept loop forever.
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val keyA = genKeyPair()
        val keyB = genKeyPair()
        val dbA = createTestDatabase()
        val storeA = EventStore(dbA, "desk_a", { now })
        val sessionA = SyncSession("desk_a", dbA, storeA, { now })
        val dbB = createTestDatabase()
        val sessionB = SyncSession("desk_b", dbB, EventStore(dbB, "desk_b", { now }), { now })
        pair(sessionA, "desk_a", keyA, sessionB, "desk_b", keyB, psk)
        CaptureHandler(storeA, clockNowMs = { now }).capture("still syncs", source = "desk")
        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            Socket("127.0.0.1", serverB.boundPort).use {
                val ack = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA).syncWith("127.0.0.1", serverB.boundPort, "desk_b")
                assertEquals(1L, ack.maxSeqApplied)
            }
        } finally {
            serverB.close()
        }
    }

    @Test
    fun pairingQrPayloadRoundTrips() {
        val key = genKeyPair()
        val psk = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val orig = PairingQrPayload("desk_main", SyncSession.bytesToHex(key.publicKey), SyncSession.bytesToHex(psk), "192.168.1.10:44123")
        val decoded = PairingQrPayload.decode(orig.encode())
        assertEquals(orig, decoded)
        assertTrue(decoded.pubkeyHex.length == 64)
    }
}
