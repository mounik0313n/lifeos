package com.vaultflow.shared.sync

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.NoiseTransport
import com.vaultflow.shared.crypto.NoiseXXpsk3Handshake
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.sync.SyncSession.Companion.toDomain
import com.vaultflow.shared.sync.SyncSession.Companion.toWire
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.kotlincrypto.random.CryptoRand

/**
 * The ONE initiator implementation of the §9 sync protocol (pairing + HELLO/PUSH/ACK), shared by the
 * Desk TCP dialer and the phone (CORE → LINK byte pipe → Desk). Both speak through a [SyncFrameChannel]
 * (4-byte big-endian length + bytes), so the phone and Desk can never drift apart on the wire.
 * The responder lives in `DesktopTcpSyncServer` (Desk only; the phone never listens).
 */
interface SyncFrameChannel {
    suspend fun writeFrame(data: ByteArray)

    suspend fun readFrame(maxLen: Int = MAX_SYNC_FRAME): ByteArray
}

/** Largest post-handshake frame (a 500-event PUSH is far below this). */
const val MAX_SYNC_FRAME = 16_777_216

/** Largest pre-handshake frame the responder accepts (Noise XXpsk3 messages 1 and 3 are < 200 bytes). */
const val MAX_HANDSHAKE_FRAME = 4_096

// encodeDefaults: the `kind` discriminators of PAIR / PAIR_OK / BUSY frames must be on the wire.
internal val syncWireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal val SYNC_PROLOGUE = "vf-sync-v1".encodeToByteArray()

/** First encrypted frame of a pairing session (initiator -> responder). Carries the new session PSK. */
@Serializable
data class SyncPairWire(
    val kind: String = KIND,
    val node: String,
    val sessionPskHex: String,
    val lanHint: String,
) {
    override fun toString(): String = "SyncPairWire(node=$node, lanHint=$lanHint)"

    companion object {
        const val KIND = "pair"
    }
}

@Serializable
data class SyncPairOkWire(val kind: String = KIND, val node: String) {
    companion object {
        const val KIND = "pair_ok"
    }
}

/** Sent instead of HELLO when a session with this peer is already in flight. */
@Serializable
data class SyncBusyWire(val kind: String = KIND, val node: String) {
    companion object {
        const val KIND = "busy"
    }
}

internal fun isBusyFrame(text: String): Boolean =
    runCatching { syncWireJson.parseToJsonElement(text).jsonObject["kind"]?.jsonPrimitive?.content == SyncBusyWire.KIND }.getOrDefault(false)

/** Result of one initiator round: both ACKs + batch sizes. */
data class TcpSyncRound(val peerAck: SyncMessage.Ack, val myAck: SyncMessage.Ack, val sent: Int, val received: Int)

/** "a.b.c.d:port" (IPv4 literal only, never a hostname: no DNS). */
fun parseLanHint(lanHint: String): Pair<String, Int> {
    val host = lanHint.substringBeforeLast(':', "")
    val port = lanHint.substringAfterLast(':', "").toIntOrNull()
    require(host.isNotEmpty() && port != null && port in 1..65535) { "bad lan_hint" }
    val m = IPV4.matchEntire(host)
    require(m != null && m.groupValues.drop(1).all { it.toInt() in 0..255 }) { "lan_hint must be an IPv4 address" }
    return host to port
}

private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

object SyncInitiator {
    /**
     * Initiator side of pairing (§9): handshakes with the one-time PSK from the scanned code, checks the
     * responder's static key equals the code's pubkey, sends a fresh random session PSK inside the
     * encrypted channel, and pins the peer only after the responder confirms. Returns the peer node.
     */
    suspend fun pair(ch: SyncFrameChannel, localNode: String, keyring: SyncKeyring, payload: PairingQrPayload, myLanHint: String): String {
        checkPairable(localNode, keyring, payload)
        val sessionPsk = SyncKeyring.randomPsk()
        val t = handshake(ch, keyring.staticKey(), SyncSession.hexToBytes(payload.pskHex))
        val peerPubHex = SyncSession.bytesToHex(t.remoteStaticPublicKey)
        if (!peerPubHex.equals(payload.pubkeyHex, ignoreCase = true)) throw SyncSecurityException("peer key differs from pairing code")
        send(t, ch, syncWireJson.encodeToString(SyncPairWire(node = localNode, sessionPskHex = SyncSession.bytesToHex(sessionPsk), lanHint = myLanHint)))
        val ok = syncWireJson.decodeFromString<SyncPairOkWire>(recv(t, ch))
        if (ok.kind != SyncPairOkWire.KIND || ok.node != payload.nodeId) throw SyncSecurityException("pairing not confirmed")
        keyring.storePairedPeer(payload.nodeId, payload.pubkeyHex, sessionPsk, payload.lanHint, payload.tsHint)
        return payload.nodeId
    }

    fun checkPairable(localNode: String, keyring: SyncKeyring, payload: PairingQrPayload) {
        require(payload.nodeId != localNode) { "this is this device's own pairing code" }
        require(NodeId.isValid(payload.nodeId)) { "bad node id in pairing code" }
        // Idempotent (audit #15): re-pairing the same node with the same pinned key just refreshes the session
        // PSK (recovers a pairing whose confirmation was lost); a different key for a paired node needs Unpair.
        if (keyring.isPaired(payload.nodeId)) {
            val pinned = keyring.pairedPeers().firstOrNull { it.node == payload.nodeId }?.pubkeyHex
            if (pinned == null || !pinned.equals(payload.pubkeyHex, ignoreCase = true)) {
                throw IllegalStateException("already paired with ${payload.nodeId} under another key; unpair first")
            }
        }
    }

    /** One HELLO → PUSH → ACK round with the pinned peer [peerNode]. */
    suspend fun syncRound(ch: SyncFrameChannel, peerNode: String, staticKey: NoiseKeyPair, psk: ByteArray, session: SyncSession): TcpSyncRound {
        val t = handshake(ch, staticKey, psk)
        val peerPubHex = SyncSession.bytesToHex(t.remoteStaticPublicKey)
        if (!session.isPinned(peerNode, peerPubHex)) throw SyncSecurityException("Pinned peer public key mismatch!")

        val myHello = session.createHello(peerNode)
        send(t, ch, syncWireJson.encodeToString(SyncHelloWire(myHello.node, myHello.lastAckHlc, myHello.lastAckSeq)))
        val helloText = recv(t, ch)
        if (isBusyFrame(helloText)) throw SyncPeerBusyException()
        val peerHello = syncWireJson.decodeFromString<SyncHelloWire>(helloText)
        if (peerHello.node != peerNode) throw SyncSecurityException("Peer node differs from pinned node")
        val myPush = session.buildPush(SyncMessage.Hello(peerHello.node, peerHello.lastAckHlc, peerHello.lastAckSeq))
        send(t, ch, syncWireJson.encodeToString(myPush.toWire()))
        val peerAck = syncWireJson.decodeFromString<SyncAckWire>(recv(t, ch))
        val peerPush = syncWireJson.decodeFromString<SyncPushWire>(recv(t, ch)).toDomain()
        if (peerPush.fromNode != peerNode) throw SyncSecurityException("PUSH node differs from pinned node")
        val myAck = session.receivePush(peerPush, peerPubkey = peerPubHex)
        send(t, ch, syncWireJson.encodeToString(SyncAckWire(myAck.fromNode, myAck.forNode, myAck.maxHlcApplied, myAck.maxSeqApplied, myAck.heldCount, myAck.quarantined)))
        return TcpSyncRound(
            peerAck = SyncMessage.Ack(peerAck.fromNode, peerAck.forNode, peerAck.maxHlcApplied, peerAck.maxSeqApplied, peerAck.heldCount, peerAck.quarantined),
            myAck = myAck,
            sent = myPush.events.size,
            received = peerPush.events.size,
        )
    }

    private suspend fun handshake(ch: SyncFrameChannel, staticKey: NoiseKeyPair, psk: ByteArray): NoiseTransport {
        val crypto = platformNoiseCrypto()
        val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        val init = NoiseXXpsk3Handshake(
            crypto = crypto,
            initiator = true,
            prologue = SYNC_PROLOGUE,
            localStatic = staticKey,
            localEphemeral = NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)),
            psk = psk,
        )
        ch.writeFrame(init.writeMessage(ByteArray(0)))
        init.readMessage(ch.readFrame(MAX_HANDSHAKE_FRAME))
        ch.writeFrame(init.writeMessage(ByteArray(0)))
        return init.split()
    }

    private suspend fun send(t: NoiseTransport, ch: SyncFrameChannel, text: String) =
        ch.writeFrame(t.sendCipher.encryptWithAd(ByteArray(0), text.encodeToByteArray()))

    private suspend fun recv(t: NoiseTransport, ch: SyncFrameChannel): String =
        t.recvCipher.decryptWithAd(ByteArray(0), ch.readFrame()).decodeToString()
}

/** Authentication / pinning failure of a sync session (the Desk TCP wrappers rethrow it as java SecurityException). */
class SyncSecurityException(message: String) : Exception(message)
