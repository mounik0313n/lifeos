package com.vaultflow.shared.sync

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [SyncFrameChannel] over LINK's dumb [BytePipe] (ARCHITECTURE §3/§9): the same 4-byte big-endian
 * length framing the Desk responder reads from its socket. LINK only ever sees these (Noise-encrypted)
 * frames; it never sees a key or plaintext.
 */
class PipeFrameChannel(
    private val pipe: BytePipe,
    private val handle: Int,
    private val frameTimeoutMs: Long = 30_000L,
    private val nowMs: () -> Long,
) : SyncFrameChannel {
    private var buf = ByteArray(0)

    override suspend fun writeFrame(data: ByteArray) {
        val n = data.size
        val framed = ByteArray(4 + n)
        framed[0] = (n ushr 24).toByte()
        framed[1] = (n ushr 16).toByte()
        framed[2] = (n ushr 8).toByte()
        framed[3] = n.toByte()
        data.copyInto(framed, 4)
        var off = 0
        while (off < framed.size) {
            val end = minOf(off + BytePipe.MAX_CHUNK, framed.size)
            pipe.send(handle, framed.copyOfRange(off, end))
            off = end
        }
    }

    override suspend fun readFrame(maxLen: Int): ByteArray {
        val deadline = nowMs() + frameTimeoutMs
        fill(4, deadline)
        val len = ((buf[0].toInt() and 0xff) shl 24) or ((buf[1].toInt() and 0xff) shl 16) or
            ((buf[2].toInt() and 0xff) shl 8) or (buf[3].toInt() and 0xff)
        if (len !in 0..maxLen) throw PipeException(PipeCodes.BAD_ARGS, "Invalid sync frame length: $len")
        fill(4 + len, deadline)
        val frame = buf.copyOfRange(4, 4 + len)
        buf = buf.copyOfRange(4 + len, buf.size)
        return frame
    }

    private suspend fun fill(need: Int, deadline: Long) {
        while (buf.size < need) {
            val left = deadline - nowMs()
            if (left <= 0) throw PipeException(PipeCodes.TIMEOUT, "sync frame timeout")
            val chunk = pipe.receive(handle, BytePipe.MAX_CHUNK, left.coerceAtMost(5_000L).toInt())
                ?: throw PipeException(PipeCodes.EOF, "peer closed")
            if (chunk.isNotEmpty()) buf += chunk
        }
    }
}

/** In-process [BytePipe] over a [BytePipeServer] (host tests; same semantics as the Binder proxy). */
class LocalBytePipe(private val server: BytePipeServer) : BytePipe, BytePipeProvider {
    override suspend fun open(target: PipeTarget, connectTimeoutMs: Int): Int {
        val h = server.open(target.host, target.port, target.serviceName, connectTimeoutMs, target.fallbacks)
        if (h <= 0) throw PipeException(h, "open failed: ${PipeCodes.name(h)}")
        return h
    }

    override suspend fun send(handle: Int, bytes: ByteArray) {
        val code = server.send(handle, bytes)
        if (code != PipeCodes.OK) throw PipeException(code, "send failed: ${PipeCodes.name(code)}")
    }

    override suspend fun receive(handle: Int, maxBytes: Int, timeoutMs: Int): ByteArray? {
        val (n, bytes) = server.receive(handle, maxBytes, timeoutMs)
        return when {
            n > 0 -> bytes ?: ByteArray(0)
            n == 0 -> ByteArray(0)
            n == PipeCodes.EOF -> null
            else -> throw PipeException(n, "receive failed: ${PipeCodes.name(n)}")
        }
    }

    override suspend fun close(handle: Int) = server.close(handle)

    override suspend fun <T> withPipe(block: suspend (BytePipe) -> T): T = block(this)
}

private suspend fun <T> BytePipeProvider.withStream(
    lanHint: String,
    node: String,
    nowMs: () -> Long,
    fallbacks: List<String> = emptyList(),
    block: suspend (SyncFrameChannel) -> T,
): T =
    withPipe { pipe ->
        val (host, port) = pipeTargetHost(lanHint, fallbacks)
        val h = pipe.open(PipeTarget(host, port, node, fallbacks), CONNECT_TIMEOUT_MS)
        try {
            block(PipeFrameChannel(pipe, h, nowMs = nowMs))
        } finally {
            pipe.close(h)
        }
    }

private const val CONNECT_TIMEOUT_MS = 10_000

/**
 * The LAN `host:port` for [PipeTarget]. A blank LAN hint (only a tailnet / manual route is known) yields
 * ("", 0): LINK then skips the LAN-hint step and dials [fallbacks] (still after NSD).
 */
internal fun pipeTargetHost(lanHint: String, fallbacks: List<String>): Pair<String, Int> {
    if (lanHint.isBlank()) {
        require(fallbacks.isNotEmpty()) { "bad lan_hint" }
        return "" to 0
    }
    return SyncAddresses.parseHostPort(lanHint) ?: parseLanHint(lanHint)
}

/** Phone dialer (§9): session PSK from [SyncKeyring], bytes through LINK; all crypto stays in CORE. */
class PipeSyncPeerConnector(
    private val pipes: BytePipeProvider,
    private val keyring: SyncKeyring,
    private val session: SyncSession,
    private val nowMs: () -> Long,
) : SyncPeerConnector {
    override suspend fun syncOnce(peer: SyncPeerTarget): SyncRoundStats {
        val psk = keyring.sessionPskForNode(peer.node) ?: throw SyncSecurityException("peer not paired")
        val r = pipes.withStream(peer.lanHint, peer.node, nowMs, peer.fallbacks) { ch ->
            SyncInitiator.syncRound(ch, peer.node, keyring.staticKey(), psk, session)
        }
        return SyncRoundStats(sent = r.sent, received = r.received, heldByUs = r.myAck.heldCount, heldByPeer = r.peerAck.heldCount)
    }
}

/**
 * [tailnetHint] = the Desk's Tailscale address from the pairing code; [manualAddress] = the owner-typed
 * "Laptop address (Tailscale)". The pairing screen asks for the latter ONLY when [needsLaptopAddress].
 */
data class PhoneSyncPeer(
    val node: String,
    val lanHint: String,
    val state: PeerSyncState?,
    val tailnetHint: String? = null,
    val manualAddress: String? = null,
) {
    /** No tailnet route from the code: neither a `tsHint` nor a Tailscale-only Desk (its LAN hint is then 100.x). */
    val needsLaptopAddress: Boolean
        get() = tailnetHint.isNullOrBlank() && SyncAddresses.parseHostPort(lanHint)?.first?.let(SyncAddresses::isTailnet) != true
}

data class PhoneSyncUiState(
    val ready: Boolean = false,
    val nodeId: String = "",
    val peers: List<PhoneSyncPeer> = emptyList(),
    val lastSession: SyncSessionRecord? = null,
    val message: String? = null,
)

/**
 * Phone sync composition (§9): the phone only DIALS (it never listens; CORE has no INTERNET). Pairing
 * scans/pastes the Desk code, then [SyncCoordinator] runs on local writes (5 s debounce), every 15 min
 * while the process lives, and on [syncNow] (WorkManager / harness). Remote events are applied only via
 * the shared `SyncSession` → `EventStore.applyRemote`. Nothing here logs keys, PSKs or payloads.
 */
class PhoneSyncService(
    private val runtime: VaultFlowRuntime,
    private val nodeId: String,
    private val pipes: BytePipeProvider,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val autoTick: Boolean = true,
) {
    private val _state = MutableStateFlow(PhoneSyncUiState(nodeId = nodeId))
    val state: StateFlow<PhoneSyncUiState> = _state.asStateFlow()
    private val locks = SyncPeerLocks()
    private var keyring: SyncKeyring? = null
    private var coordinator: SyncCoordinator? = null
    private var tickJob: Job? = null
    private val startLock = Mutex()

    suspend fun start() = startLock.withLock { startLocked() }

    private suspend fun startLocked() {
        if (coordinator != null) return
        val ready = runtime.awaitReady()
        val session = runtime.getSyncSession()
        val ring = SyncKeyring(ready.database, nodeId, clockNowMs).also { it.staticKey() }
        val coord = SyncCoordinator(
            peers = { ring.pairedPeers().map { SyncPeerTarget(it.node, it.lanHint, it.routes.fallbacks()) } },
            connector = PipeSyncPeerConnector(pipes, ring, session, clockNowMs),
            locks = locks,
            clockNowMs = clockNowMs,
            config = session.scheduleConfig,
            onSession = { r ->
                if (r.received > 0) runtime.onRemoteEventsApplied()
                _state.update { it.copy(lastSession = r) }
                refresh()
            },
        )
        keyring = ring
        coordinator = coord
        runtime.attachSyncTrigger(coord)
        scope.launch { coord.status.collect { refresh() } }
        if (autoTick) tickJob = coord.launchIn(scope)
        refresh()
    }

    /** Pairs with a Desk code (the JSON its QR shows, or its text code). */
    suspend fun pairWithCode(code: String): Result<String> {
        start()
        val ring = keyring ?: return Result.failure(IllegalStateException("sync not started"))
        val result = runCatching {
            val payload = PairingQrPayload.decode(code.trim())
            SyncInitiator.checkPairable(nodeId, ring, payload)
            pipes.withStream(payload.lanHint, payload.nodeId, clockNowMs, listOfNotNull(payload.tsHint)) { ch ->
                SyncInitiator.pair(ch, nodeId, ring, payload, myLanHint = "") // phone never listens
            }
        }
        _state.update { it.copy(message = result.fold({ "Paired with $it" }, { "Pairing failed: ${SyncCoordinator.safeError(it)}" })) }
        refresh()
        return result
    }

    suspend fun syncNow(reason: String): SyncNowReport {
        start()
        return coordinator?.syncNow(reason) ?: SyncNowReport.disabled(reason)
    }

    /**
     * Owner-typed "Laptop address (Tailscale)" for a paired Desk whose code had no `tsHint` (blank clears).
     * LAN / Tailscale IP literals only; LINK tries it after the LAN and the tailnet hint.
     */
    suspend fun setLaptopAddress(node: String, address: String): Boolean {
        start()
        val ring = keyring ?: return false
        val ok = locks.forPeer(node).withLock { ring.setManualAddress(node, address) }
        _state.update { it.copy(message = if (ok) (if (address.isBlank()) "Laptop address cleared" else "Laptop address saved") else "Not a LAN or Tailscale IP address") }
        refresh()
        return ok
    }

    suspend fun unpair(node: String) {
        val ring = keyring ?: return
        locks.forPeer(node).withLock { ring.unpair(node) }
        _state.update { it.copy(message = "Unpaired $node") }
        refresh()
    }

    suspend fun unpairAll() {
        for (p in keyring?.pairedPeers().orEmpty()) unpair(p.node)
    }

    /** One content-free line (node ids, counts, error class only) for the phone harness. */
    fun statusLine(): String {
        val s = _state.value
        val last = s.lastSession
        val lastPart = last?.let { "last=${it.peer}:${if (it.ok) "ok" else "err"} sent=${it.sent} recv=${it.received} held=${it.heldByUs}" } ?: "last=none"
        return "node=${s.nodeId} peers=${s.peers.size} [${s.peers.joinToString(",") { it.node }}] $lastPart"
    }

    fun refresh() {
        val ring = keyring ?: return
        val statuses = coordinator?.status?.value.orEmpty()
        val peers = runCatching { ring.pairedPeers() }.getOrDefault(emptyList()).map { PhoneSyncPeer(it.node, it.lanHint, statuses[it.node], it.tailnetHint, it.manualAddress) }
        _state.update { it.copy(ready = true, peers = peers) }
    }

    fun shutdown() {
        tickJob?.cancel()
        runtime.attachSyncTrigger(null)
    }
}
