package com.vaultflow.shared.sync

import com.vaultflow.shared.crypto.NoiseKeyPair
import com.vaultflow.shared.crypto.NoiseTransport
import com.vaultflow.shared.crypto.NoiseXXpsk3Handshake
import com.vaultflow.shared.crypto.platformNoiseCrypto
import com.vaultflow.shared.model.NodeId
import com.vaultflow.shared.sync.SyncSession.Companion.toDomain
import com.vaultflow.shared.sync.SyncSession.Companion.toWire
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.kotlincrypto.random.CryptoRand

// encodeDefaults: the `kind` discriminators of PAIR / PAIR_OK / BUSY frames must be on the wire.
private val syncJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Per-socket read timeout: a silent or stalled peer can never block sync (audit finding #18). */
internal const val SYNC_SOCKET_TIMEOUT_MS = 30_000

/**
 * T16 pre-auth limits of [DesktopTcpSyncServer] (LAN DoS):
 * - at most [maxConnections] sockets are served at once; extra connections are closed at accept;
 * - the whole Noise handshake must finish within [handshakeTimeoutMs] (a watchdog closes the socket, so a
 *   peer trickling one byte at a time cannot hold a slot past the deadline);
 * - per remote IP, after [failuresBeforeBackoff] consecutive failed handshakes new connections from that IP
 *   are closed at accept for `baseBackoffMs * 2^(n - failuresBeforeBackoff)` (capped at [maxBackoffMs]);
 *   a successful handshake clears the IP. At most [maxTrackedIps] IPs are tracked (oldest dropped).
 */
data class SyncServerLimits(
    val maxConnections: Int = 4,
    val handshakeTimeoutMs: Long = 10_000L,
    val failuresBeforeBackoff: Int = 3,
    val baseBackoffMs: Long = 5_000L,
    val maxBackoffMs: Long = 300_000L,
    val maxTrackedIps: Int = 256,
) {
    init {
        require(maxConnections in 1..64 && handshakeTimeoutMs > 0 && failuresBeforeBackoff >= 1 && baseBackoffMs > 0)
    }
}

/** Content-free counters of the listener (selftest / tests / Guardian). */
data class SyncServerStats(val accepted: Long, val rejectedFull: Long, val rejectedBackoff: Long, val handshakeFailures: Long, val active: Int)

/** Per-IP failed-handshake backoff (pure; clock injected). Thread-safe. */
class HandshakeBackoff(private val limits: SyncServerLimits, private val nowMs: () -> Long) {
    private class Entry(var failures: Int, var blockedUntil: Long)
    private val byIp = LinkedHashMap<String, Entry>()

    @Synchronized
    fun isBlocked(ip: String): Boolean = (byIp[ip]?.blockedUntil ?: 0L) > nowMs()

    @Synchronized
    fun onFailure(ip: String) {
        val e = byIp.remove(ip) ?: Entry(0, 0L)
        e.failures++
        if (e.failures >= limits.failuresBeforeBackoff) {
            val shift = (e.failures - limits.failuresBeforeBackoff).coerceAtMost(20)
            e.blockedUntil = nowMs() + (limits.baseBackoffMs shl shift).coerceAtMost(limits.maxBackoffMs)
        }
        byIp[ip] = e
        while (byIp.size > limits.maxTrackedIps) byIp.remove(byIp.keys.first())
    }

    @Synchronized
    fun onSuccess(ip: String) {
        byIp.remove(ip)
    }

    @Synchronized
    fun failures(ip: String): Int = byIp[ip]?.failures ?: 0
}

private val PROLOGUE = "vf-sync-v1".encodeToByteArray()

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

private fun isBusyFrame(text: String): Boolean =
    runCatching { syncJson.parseToJsonElement(text).jsonObject["kind"]?.jsonPrimitive?.content == SyncBusyWire.KIND }.getOrDefault(false)

/** What the responder decided to use for an initiator's static key. */
sealed interface ResponderPsk {
    val psk: ByteArray

    /** Already-paired peer [node]: its session PSK. */
    class Session(val node: String, override val psk: ByteArray) : ResponderPsk

    /** Unknown key + an active one-time pairing offer. */
    class Pairing(val claim: PairingClaim) : ResponderPsk {
        override val psk: ByteArray get() = claim.psk
    }
}

/** Counts of one served session (never content). */
data class SyncServedReport(val peer: String, val sent: Int, val received: Int, val heldByUs: Int)

/** Responder decisions, so the TCP server stays a dumb, testable state machine. */
interface SyncResponderPolicy {
    /** PSK for an initiator with static key [remoteStaticHex]; null refuses the handshake. */
    fun resolve(remoteStaticHex: String): ResponderPsk?

    /** Single use: marks the pairing offer used. False (expired / used / replaced) refuses. */
    fun consumePairing(claim: PairingClaim): Boolean

    /** Pins the new peer + stores its session PSK. False refuses. */
    fun completePairing(remoteStaticHex: String, pair: SyncPairWire): Boolean

    /** Takes the per-peer session lock without waiting; returns the unlock action or null if busy. */
    fun tryLockPeer(node: String): (() -> Unit)?

    fun onServed(report: SyncServedReport) {}

    fun onPaired(node: String) {}
}

/** Legacy / test policy: one fixed PSK for every peer, no pairing, no locks (Slice 7 tests). */
class FixedPskResponderPolicy(private val psk: ByteArray) : SyncResponderPolicy {
    override fun resolve(remoteStaticHex: String): ResponderPsk = ResponderPsk.Session("", psk)
    override fun consumePairing(claim: PairingClaim) = false
    override fun completePairing(remoteStaticHex: String, pair: SyncPairWire) = false
    override fun tryLockPeer(node: String): (() -> Unit) = {}
}

/**
 * Real policy (Slice 7b): paired peers by pinned key + session PSK from [SyncKeyring]; unknown keys
 * only while a one-time [PairingOfferBook] offer is active; per-peer [SyncPeerLocks].
 */
class KeyringResponderPolicy(
    private val localNode: String,
    private val keyring: SyncKeyring,
    private val offers: PairingOfferBook,
    private val locks: SyncPeerLocks,
    private val served: (SyncServedReport) -> Unit = {},
    private val paired: (String) -> Unit = {},
) : SyncResponderPolicy {
    override fun resolve(remoteStaticHex: String): ResponderPsk? {
        val node = keyring.pairedNodeForPubkey(remoteStaticHex)
        if (node != null) return keyring.sessionPskForNode(node)?.let { ResponderPsk.Session(node, it) }
        return runBlocking { offers.claimCandidate() }?.let { ResponderPsk.Pairing(it) }
    }

    override fun consumePairing(claim: PairingClaim): Boolean = runBlocking { offers.consume(claim.offerId) }

    override fun completePairing(remoteStaticHex: String, pair: SyncPairWire): Boolean {
        if (pair.kind != SyncPairWire.KIND || !NodeId.isValid(pair.node) || pair.node == localNode) return false
        if (pair.sessionPskHex.length != 64 || remoteStaticHex.length != 64) return false
        if (keyring.isPaired(pair.node)) return false // re-pairing a node needs Unpair first
        keyring.storePairedPeer(pair.node, remoteStaticHex, SyncSession.hexToBytes(pair.sessionPskHex), pair.lanHint)
        return true
    }

    /**
     * Two Desks may dial each other at the same moment (each holding its own lock for the other).
     * Tie-break so exactly one session survives and nothing deadlocks: the node with the SMALLER id
     * never waits (it answers BUSY, and its own outgoing session continues); the larger node waits
     * briefly, because its own outgoing session is about to be answered BUSY and release the lock.
     */
    override fun tryLockPeer(node: String): (() -> Unit)? {
        val m = runBlocking { locks.forPeer(node) }
        if (m.tryLock()) return { m.unlock() }
        if (localNode < node) return null
        val got = runBlocking { withTimeoutOrNull(SERVE_LOCK_WAIT_MS) { m.lock() } } != null
        return if (got) ({ m.unlock() }) else null
    }

    override fun onServed(report: SyncServedReport) = served(report)

    override fun onPaired(node: String) = paired(node)

    companion object {
        const val SERVE_LOCK_WAIT_MS = 10_000L
    }
}

/**
 * Real LAN/loopback TCP sync server encrypted with `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s`.
 * Binds ONLY to the explicit [bindAddress] (never the wildcard address, ARCHITECTURE §19).
 * Each connection runs on its own daemon thread with a read timeout. The responder picks the PSK
 * from the initiator's static key ([SyncResponderPolicy.resolve]); unknown keys are refused unless a
 * one-time pairing offer is active.
 */
class DesktopTcpSyncServer(
    private val localNode: String,
    private val staticKey: NoiseKeyPair,
    private val session: SyncSession,
    private val policy: SyncResponderPolicy,
    bindAddress: InetAddress,
    port: Int,
    private val limits: SyncServerLimits = SyncServerLimits(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    /** Slice 7 constructor (fixed PSK, loopback by default) kept for the protocol tests. */
    constructor(
        localNode: String,
        staticKey: NoiseKeyPair,
        psk: ByteArray,
        session: SyncSession,
        bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
        port: Int = 0,
    ) : this(localNode, staticKey, session, FixedPskResponderPolicy(psk), bindAddress, port)

    init {
        require(!bindAddress.isAnyLocalAddress) { "sync listener must bind a specific interface address, never the wildcard" }
        require(bindAddress is Inet4Address) { "sync listener binds IPv4 only" }
    }

    private val serverSocket = ServerSocket(port, 8, bindAddress)
    val boundPort: Int get() = serverSocket.localPort
    val boundAddress: InetAddress get() = serverSocket.inetAddress

    @Volatile private var running = true
    private var acceptThread: Thread? = null
    private val slots = Semaphore(limits.maxConnections)
    val backoff = HandshakeBackoff(limits, nowMs)
    private val accepted = AtomicLong()
    private val rejectedFull = AtomicLong()
    private val rejectedBackoff = AtomicLong()
    private val handshakeFailures = AtomicLong()
    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vf-sync-handshake-watchdog").apply { isDaemon = true }
    }

    val stats: SyncServerStats
        get() = SyncServerStats(accepted.get(), rejectedFull.get(), rejectedBackoff.get(), handshakeFailures.get(), limits.maxConnections - slots.availablePermits())

    fun start() {
        acceptThread = Thread({
            while (running) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (!running) break else continue
                }
                val ip = socket.inetAddress?.hostAddress ?: "?"
                if (backoff.isBlocked(ip)) {
                    rejectedBackoff.incrementAndGet()
                    runCatching { socket.close() }
                    continue
                }
                if (!slots.tryAcquire()) {
                    rejectedFull.incrementAndGet()
                    runCatching { socket.close() }
                    continue
                }
                accepted.incrementAndGet()
                val started = try {
                    Thread({
                        try {
                            socket.use { serveConnection(it, ip) }
                        } finally {
                            slots.release()
                        }
                    }, "vf-sync-conn").apply {
                        isDaemon = true
                        start()
                    }
                    true
                } catch (_: Throwable) {
                    false
                }
                if (!started) {
                    slots.release()
                    runCatching { socket.close() }
                }
            }
        }, "vf-sync-server").apply {
            isDaemon = true
            start()
        }
    }

    /** One connection: handshake under the T16 deadline + per-IP backoff, then the session under the read timeout. */
    private fun serveConnection(socket: Socket, ip: String) {
        val handshakeDone = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val deadline = watchdog.schedule({
            // Exactly one of {deadline, handshake completion} wins (no close of a just-authenticated session).
            synchronized(handshakeDone) { if (!handshakeDone.get()) timedOut.set(true) }
            if (timedOut.get()) runCatching { socket.close() }
        }, limits.handshakeTimeoutMs, TimeUnit.MILLISECONDS)
        try {
            socket.soTimeout = limits.handshakeTimeoutMs.coerceAtMost(SYNC_SOCKET_TIMEOUT_MS.toLong()).toInt()
            handleClient(socket) {
                synchronized(handshakeDone) {
                    if (timedOut.get()) throw SecurityException("handshake deadline exceeded")
                    handshakeDone.set(true)
                }
                deadline.cancel(false)
                backoff.onSuccess(ip)
                socket.soTimeout = SYNC_SOCKET_TIMEOUT_MS
            }
        } catch (_: Throwable) {
            // Post-handshake failures are protocol/session errors of an authenticated peer: no backoff.
        } finally {
            deadline.cancel(false)
            if (!handshakeDone.get()) {
                handshakeFailures.incrementAndGet()
                backoff.onFailure(ip)
            }
        }
    }

    private fun handleClient(socket: Socket, onHandshakeComplete: () -> Unit) {
        val inp = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
        val crypto = platformNoiseCrypto()
        val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
        var chosen: ResponderPsk? = null
        val resp = NoiseXXpsk3Handshake(
            crypto = crypto,
            initiator = false,
            prologue = PROLOGUE,
            localStatic = staticKey,
            localEphemeral = NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)),
            psk = null,
            pskLookup = { rs -> policy.resolve(SyncSession.bytesToHex(rs)).also { chosen = it }?.psk },
        )
        // Pre-auth frames are tiny Noise messages: cap them so an unauthenticated peer cannot make us allocate 16 MiB.
        resp.readMessage(readFrame(inp, MAX_HANDSHAKE_FRAME))
        writeFrame(out, resp.writeMessage(ByteArray(0)))
        resp.readMessage(readFrame(inp, MAX_HANDSHAKE_FRAME)) // PSK mixed here: a wrong / expired / reused PSK fails to decrypt
        val transport = resp.split()
        onHandshakeComplete()
        val peerPubHex = SyncSession.bytesToHex(transport.remoteStaticPublicKey)

        when (val mode = checkNotNull(chosen)) {
            is ResponderPsk.Pairing -> servePairing(transport, inp, out, mode.claim, peerPubHex)
            is ResponderPsk.Session -> serveSync(transport, inp, out, peerPubHex)
        }
    }

    private fun servePairing(t: NoiseTransport, inp: DataInputStream, out: DataOutputStream, claim: PairingClaim, peerPubHex: String) {
        if (!policy.consumePairing(claim)) throw SecurityException("pairing code expired or already used")
        val pair = syncJson.decodeFromString<SyncPairWire>(recv(t, inp))
        if (!policy.completePairing(peerPubHex, pair)) throw SecurityException("pairing refused")
        send(t, out, syncJson.encodeToString(SyncPairOkWire(node = localNode)))
        policy.onPaired(pair.node)
    }

    private fun serveSync(t: NoiseTransport, inp: DataInputStream, out: DataOutputStream, peerPubHex: String) {
        val peerHello = syncJson.decodeFromString<SyncHelloWire>(recv(t, inp))
        // Pinned-key check: the claimed node must be paired AND authenticated by its pinned static key.
        if (!session.isPinned(peerHello.node, peerPubHex)) {
            throw SecurityException("Unpaired peer or pinned key mismatch")
        }
        val unlock = policy.tryLockPeer(peerHello.node)
        if (unlock == null) {
            // Another session with this peer is in flight: say BUSY (encrypted) instead of HELLO; it retries.
            send(t, out, syncJson.encodeToString(SyncBusyWire(node = localNode)))
            return
        }
        val report = try {
            val myHello = session.createHello(peerHello.node)
            send(t, out, syncJson.encodeToString(SyncHelloWire(myHello.node, myHello.lastAckHlc, myHello.lastAckSeq)))

            val incomingPush = syncJson.decodeFromString<SyncPushWire>(recv(t, inp)).toDomain()
            if (incomingPush.fromNode != peerHello.node) throw SecurityException("PUSH node differs from authenticated peer")
            val ack = runBlocking { session.receivePush(incomingPush, peerPubkey = peerPubHex) }
            send(t, out, syncJson.encodeToString(SyncAckWire(ack.fromNode, ack.forNode, ack.maxHlcApplied, ack.maxSeqApplied, ack.heldCount, ack.quarantined)))

            val replyPush = session.buildPush(SyncMessage.Hello(peerHello.node, peerHello.lastAckHlc, peerHello.lastAckSeq))
            send(t, out, syncJson.encodeToString(replyPush.toWire()))
            readFrame(inp) // final ack frame
            SyncServedReport(peerHello.node, sent = replyPush.events.size, received = incomingPush.events.size, heldByUs = ack.heldCount)
        } finally {
            unlock()
        }
        runCatching { policy.onServed(report) }
    }

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
        watchdog.shutdownNow()
    }
}

/** Result of one client round: both ACKs + batch sizes. */
data class TcpSyncRound(val peerAck: SyncMessage.Ack, val myAck: SyncMessage.Ack, val sent: Int, val received: Int)

/** Slice 7 client with a fixed PSK (protocol tests). */
class DesktopTcpSyncClient(
    private val localNode: String,
    private val staticKey: NoiseKeyPair,
    private val psk: ByteArray,
    private val session: SyncSession,
) {
    /**
     * Syncs with the paired peer [peerNode]. The peer must have been pinned via [SyncSession.pinPeer];
     * its Noise static key must match the pin, otherwise [SecurityException].
     */
    suspend fun syncWith(host: String, port: Int, peerNode: String): SyncMessage.Ack =
        tcpSyncRound(host, port, peerNode, staticKey, psk, session).peerAck
}

/** Slice 7b dialer: session PSK from [SyncKeyring], target from the peer's `lan_hint`. */
class TcpSyncPeerConnector(
    private val keyring: SyncKeyring,
    private val session: SyncSession,
) : SyncPeerConnector {
    override suspend fun syncOnce(peer: SyncPeerTarget): SyncRoundStats = withContext(Dispatchers.IO) {
        val psk = keyring.sessionPskForNode(peer.node) ?: throw SecurityException("peer not paired")
        val (host, port) = parseLanHint(peer.lanHint)
        val r = tcpSyncRound(host, port, peer.node, keyring.staticKey(), psk, session)
        SyncRoundStats(sent = r.sent, received = r.received, heldByUs = r.myAck.heldCount, heldByPeer = r.peerAck.heldCount)
    }
}

/**
 * Initiator side of pairing (§9): dials [payload]'s `lan_hint` with the one-time PSK, checks the
 * responder's static key equals the scanned/pasted pubkey, sends a fresh random session PSK inside the
 * encrypted channel, and pins the peer only after the responder confirms.
 */
object TcpSyncPairing {
    suspend fun pair(localNode: String, keyring: SyncKeyring, payload: PairingQrPayload, myLanHint: String): String =
        withContext(Dispatchers.IO) {
            require(payload.nodeId != localNode) { "this is this device's own pairing code" }
            require(NodeId.isValid(payload.nodeId)) { "bad node id in pairing code" }
            if (keyring.isPaired(payload.nodeId)) throw IllegalStateException("already paired with ${payload.nodeId}; unpair first")
            val (host, port) = parseLanHint(payload.lanHint)
            val sessionPsk = SyncKeyring.randomPsk()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), SYNC_SOCKET_TIMEOUT_MS)
                socket.soTimeout = SYNC_SOCKET_TIMEOUT_MS
                val inp = DataInputStream(socket.getInputStream())
                val out = DataOutputStream(socket.getOutputStream())
                val t = initiatorHandshake(inp, out, keyring.staticKey(), SyncSession.hexToBytes(payload.pskHex))
                val peerPubHex = SyncSession.bytesToHex(t.remoteStaticPublicKey)
                if (!peerPubHex.equals(payload.pubkeyHex, ignoreCase = true)) throw SecurityException("peer key differs from pairing code")
                send(t, out, syncJson.encodeToString(SyncPairWire(node = localNode, sessionPskHex = SyncSession.bytesToHex(sessionPsk), lanHint = myLanHint)))
                val ok = syncJson.decodeFromString<SyncPairOkWire>(recv(t, inp))
                if (ok.kind != SyncPairOkWire.KIND || ok.node != payload.nodeId) throw SecurityException("pairing not confirmed")
            }
            keyring.storePairedPeer(payload.nodeId, payload.pubkeyHex, sessionPsk, payload.lanHint)
            payload.nodeId
        }
}

/** "a.b.c.d:port" (IPv4 literal only, never a hostname: no DNS). */
fun parseLanHint(lanHint: String): Pair<String, Int> {
    val host = lanHint.substringBeforeLast(':', "")
    val port = lanHint.substringAfterLast(':', "").toIntOrNull()
    require(host.isNotEmpty() && port != null && port in 1..65535) { "bad lan_hint" }
    require(IPV4.matches(host)) { "lan_hint must be an IPv4 address" }
    return host to port
}

private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

private suspend fun tcpSyncRound(
    host: String,
    port: Int,
    peerNode: String,
    staticKey: NoiseKeyPair,
    psk: ByteArray,
    session: SyncSession,
): TcpSyncRound {
    Socket().use { socket ->
        socket.connect(InetSocketAddress(host, port), SYNC_SOCKET_TIMEOUT_MS)
        socket.soTimeout = SYNC_SOCKET_TIMEOUT_MS
        val inp = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
        val t = initiatorHandshake(inp, out, staticKey, psk)
        val peerPubHex = SyncSession.bytesToHex(t.remoteStaticPublicKey)
        if (!session.isPinned(peerNode, peerPubHex)) {
            throw SecurityException("Pinned peer public key mismatch!")
        }

        // Real peer cursor (was "pending", which made the peer resend from seq 0 forever).
        val myHello = session.createHello(peerNode)
        send(t, out, syncJson.encodeToString(SyncHelloWire(myHello.node, myHello.lastAckHlc, myHello.lastAckSeq)))
        val helloText = recv(t, inp)
        if (isBusyFrame(helloText)) throw SyncPeerBusyException()
        val peerHello = syncJson.decodeFromString<SyncHelloWire>(helloText)
        if (peerHello.node != peerNode) throw SecurityException("Peer node differs from pinned node")
        val myPush = session.buildPush(SyncMessage.Hello(peerHello.node, peerHello.lastAckHlc, peerHello.lastAckSeq))
        send(t, out, syncJson.encodeToString(myPush.toWire()))
        val peerAck = syncJson.decodeFromString<SyncAckWire>(recv(t, inp))
        val peerPush = syncJson.decodeFromString<SyncPushWire>(recv(t, inp)).toDomain()
        if (peerPush.fromNode != peerNode) throw SecurityException("PUSH node differs from pinned node")
        val myAck = session.receivePush(peerPush, peerPubkey = peerPubHex)
        send(t, out, syncJson.encodeToString(SyncAckWire(myAck.fromNode, myAck.forNode, myAck.maxHlcApplied, myAck.maxSeqApplied, myAck.heldCount, myAck.quarantined)))
        return TcpSyncRound(
            peerAck = SyncMessage.Ack(peerAck.fromNode, peerAck.forNode, peerAck.maxHlcApplied, peerAck.maxSeqApplied, peerAck.heldCount, peerAck.quarantined),
            myAck = myAck,
            sent = myPush.events.size,
            received = peerPush.events.size,
        )
    }
}

private fun initiatorHandshake(inp: DataInputStream, out: DataOutputStream, staticKey: NoiseKeyPair, psk: ByteArray): NoiseTransport {
    val crypto = platformNoiseCrypto()
    val ePriv = ByteArray(32).also { CryptoRand.nextBytes(it) }
    val init = NoiseXXpsk3Handshake(
        crypto = crypto,
        initiator = true,
        prologue = PROLOGUE,
        localStatic = staticKey,
        localEphemeral = NoiseKeyPair(ePriv, crypto.x25519PublicKey(ePriv)),
        psk = psk,
    )
    writeFrame(out, init.writeMessage(ByteArray(0)))
    init.readMessage(readFrame(inp))
    writeFrame(out, init.writeMessage(ByteArray(0)))
    return init.split()
}

private fun send(t: NoiseTransport, out: DataOutputStream, text: String) =
    writeFrame(out, t.sendCipher.encryptWithAd(ByteArray(0), text.encodeToByteArray()))

private fun recv(t: NoiseTransport, inp: DataInputStream): String =
    t.recvCipher.decryptWithAd(ByteArray(0), readFrame(inp)).decodeToString()

private fun writeFrame(out: DataOutputStream, data: ByteArray) {
    out.writeInt(data.size)
    out.write(data)
    out.flush()
}

/** Largest pre-handshake frame the responder accepts (Noise XXpsk3 messages 1 and 3 are < 200 bytes). */
internal const val MAX_HANDSHAKE_FRAME = 4_096

private fun readFrame(inp: DataInputStream, maxLen: Int = 16_777_216): ByteArray {
    val len = inp.readInt()
    require(len in 0..maxLen) { "Invalid sync frame length: $len" }
    val buf = ByteArray(len)
    inp.readFully(buf)
    return buf
}
