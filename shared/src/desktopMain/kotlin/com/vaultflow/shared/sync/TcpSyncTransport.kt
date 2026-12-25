package com.vaultflow.shared.sync

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.NoiseXXpsk3Handshake
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.sync.SyncSession.Companion.toDomain
import com.vaultflow.shared.sync.SyncSession.Companion.toWire
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.kotlincrypto.random.CryptoRand

private val syncJson = Json { ignoreUnknownKeys = true }

/**
 * Real LAN/loopback TCP sync server encrypted with `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`.
 */
class DesktopTcpSyncServer(
    private val localNode: String,
    private val staticKey: NoiseKeyPair,
    private val psk: ByteArray,
    private val session: SyncSession,
    bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    port: Int = 0,
) : AutoCloseable {
    private val serverSocket = ServerSocket(port, 8, bindAddress)
    val boundPort: Int get() = serverSocket.localPort
    @Volatile private var running = true
    private var acceptThread: Thread? = null

    fun start() {
        acceptThread = Thread({
            while (running) {
                try {
                    serverSocket.accept().use { socket -> handleClient(socket) }
                } catch (_: Throwable) {
                    if (!running) break
                }
            }
        }, "vf-sync-server").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        val inp = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
        val crypto = platformNoiseCrypto()
        val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val resp = NoiseXXpsk3Handshake(
            crypto = crypto,
            initiator = false,
            prologue = "vf-sync-v1".encodeToByteArray(),
            localStatic = staticKey,
            localEphemeral = NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)),
            psk = psk,
        )
        val m0 = readFrame(inp)
        resp.readMessage(m0)
        writeFrame(out, resp.writeMessage(ByteArray(0)))
        val m2 = readFrame(inp)
        resp.readMessage(m2)
        val transport = resp.split()
        val peerPubHex = SyncSession.bytesToHex(transport.remoteStaticPublicKey)

        // Exchange HELLO -> PUSH -> ACK over encrypted Noise transport
        val peerHello = syncJson.decodeFromString<SyncHelloWire>(
            transport.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString(),
        )
        val myHello = session.createHello(peerHello.node)
        writeFrame(
            out,
            transport.sendCipher.encryptWithAd(
                ByteArray(0),
                syncJson.encodeToString(SyncHelloWire(myHello.node, myHello.lastAckHlc, myHello.lastAckSeq)).encodeToByteArray(),
            ),
        )

        val incomingPush = syncJson.decodeFromString<SyncPushWire>(
            transport.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString(),
        ).toDomain()
        val ack = runBlocking { session.receivePush(incomingPush, peerPubkey = peerPubHex) }
        writeFrame(
            out,
            transport.sendCipher.encryptWithAd(
                ByteArray(0),
                syncJson.encodeToString(SyncAckWire(ack.fromNode, ack.forNode, ack.maxHlcApplied, ack.maxSeqApplied, ack.heldCount, ack.quarantined)).encodeToByteArray(),
            ),
        )

        val replyPush = session.buildPush(SyncMessage.Hello(peerHello.node, peerHello.lastAckHlc, peerHello.lastAckSeq))
        writeFrame(
            out,
            transport.sendCipher.encryptWithAd(
                ByteArray(0),
                syncJson.encodeToString(replyPush.toWire()).encodeToByteArray(),
            ),
        )
        readFrame(inp) // final ack frame
    }

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
    }
}

class DesktopTcpSyncClient(
    private val localNode: String,
    private val staticKey: NoiseKeyPair,
    private val psk: ByteArray,
    private val session: SyncSession,
) {
    suspend fun syncWith(host: String, port: Int, expectedPeerPubHex: String? = null): SyncMessage.Ack {
        Socket(host, port).use { socket ->
            val inp = DataInputStream(socket.getInputStream())
            val out = DataOutputStream(socket.getOutputStream())
            val crypto = platformNoiseCrypto()
            val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
            val init = NoiseXXpsk3Handshake(
                crypto = crypto,
                initiator = true,
                prologue = "vf-sync-v1".encodeToByteArray(),
                localStatic = staticKey,
                localEphemeral = NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)),
                psk = psk,
            )
            writeFrame(out, init.writeMessage(ByteArray(0)))
            init.readMessage(readFrame(inp))
            writeFrame(out, init.writeMessage(ByteArray(0)))
            val transport = init.split()
            val peerPubHex = SyncSession.bytesToHex(transport.remoteStaticPublicKey)
            if (expectedPeerPubHex != null && !peerPubHex.equals(expectedPeerPubHex, ignoreCase = true)) {
                throw SecurityException("Pinned peer public key mismatch!")
            }

            val myHello = session.createHello("pending")
            writeFrame(
                out,
                transport.sendCipher.encryptWithAd(
                    ByteArray(0),
                    syncJson.encodeToString(SyncHelloWire(myHello.node, myHello.lastAckHlc, myHello.lastAckSeq)).encodeToByteArray(),
                ),
            )
            val peerHello = syncJson.decodeFromString<SyncHelloWire>(
                transport.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString(),
            )
            val myPush = session.buildPush(SyncMessage.Hello(peerHello.node, peerHello.lastAckHlc, peerHello.lastAckSeq))
            writeFrame(
                out,
                transport.sendCipher.encryptWithAd(
                    ByteArray(0),
                    syncJson.encodeToString(myPush.toWire()).encodeToByteArray(),
                ),
            )
            val peerAck = syncJson.decodeFromString<SyncAckWire>(
                transport.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString(),
            )
            val peerPush = syncJson.decodeFromString<SyncPushWire>(
                transport.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString(),
            ).toDomain()
            val myAck = session.receivePush(peerPush, peerPubkey = peerPubHex)
            writeFrame(
                out,
                transport.sendCipher.encryptWithAd(
                    ByteArray(0),
                    syncJson.encodeToString(SyncAckWire(myAck.fromNode, myAck.forNode, myAck.maxHlcApplied, myAck.maxSeqApplied, myAck.heldCount, myAck.quarantined)).encodeToByteArray(),
                ),
            )
            return SyncMessage.Ack(
                peerAck.fromNode, peerAck.forNode, peerAck.maxHlcApplied,
                peerAck.maxSeqApplied, peerAck.heldCount, peerAck.quarantined,
            )
        }
    }
}

private fun writeFrame(out: DataOutputStream, data: ByteArray) {
    out.writeInt(data.size)
    out.write(data)
    out.flush()
}

private fun readFrame(inp: DataInputStream): ByteArray {
    val len = inp.readInt()
    require(len in 0..16_777_216) { "Invalid sync frame length: $len" }
    val buf = ByteArray(len)
    inp.readFully(buf)
    return buf
}
