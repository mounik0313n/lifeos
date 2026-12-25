package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.sync.DesktopTcpSyncClient
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.SyncSession
import org.kotlincrypto.random.CryptoRand
import kotlin.test.Test
import kotlin.test.assertEquals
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

        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            val clientA = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA)
            val ack = clientA.syncWith(
                host = "127.0.0.1",
                port = serverB.boundPort,
                expectedPeerPubHex = SyncSession.bytesToHex(keyB.publicKey),
            )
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

        val serverB = DesktopTcpSyncServer("desk_b", keyB, psk, sessionB)
        serverB.start()
        try {
            val clientA = DesktopTcpSyncClient("desk_a", keyA, psk, sessionA)
            assertFailsWith<SecurityException> {
                clientA.syncWith("127.0.0.1", serverB.boundPort, SyncSession.bytesToHex(wrongKey.publicKey))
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
