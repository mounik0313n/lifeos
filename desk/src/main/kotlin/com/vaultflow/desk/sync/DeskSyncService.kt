package com.vaultflow.desk.sync

import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.sync.DesktopTcpSyncServer
import com.vaultflow.shared.sync.HeldSyncEntry
import com.vaultflow.shared.sync.HeldSyncResolver
import com.vaultflow.shared.sync.KeyringResponderPolicy
import com.vaultflow.shared.sync.PairedPeer
import com.vaultflow.shared.sync.PairingOffer
import com.vaultflow.shared.sync.PairingOfferBook
import com.vaultflow.shared.sync.PairingQrPayload
import com.vaultflow.shared.sync.PeerSyncState
import com.vaultflow.shared.sync.SyncBackoff
import com.vaultflow.shared.sync.SyncCoordinator
import com.vaultflow.shared.sync.SyncKeyring
import com.vaultflow.shared.sync.SyncNowReport
import com.vaultflow.shared.sync.SyncPeerLocks
import com.vaultflow.shared.sync.SyncPeerTarget
import com.vaultflow.shared.sync.SyncServedReport
import com.vaultflow.shared.sync.SyncSessionRecord
import com.vaultflow.shared.sync.TcpSyncPairing
import com.vaultflow.shared.sync.TcpSyncPeerConnector
import com.vaultflow.shared.sync.WarningHeldSyncResolver
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SyncPeerRow(val peer: PairedPeer, val state: PeerSyncState?)

internal data class DeskSyncUiState(
    val ready: Boolean = false,
    val nodeId: String = "",
    val settings: DeskSyncSettings = DeskSyncSettings(),
    val loopbackMode: Boolean = false,
    val interfaces: List<LanInterface> = emptyList(),
    /** "ip:port" while the listener is bound, else null. */
    val listening: String? = null,
    val listenerStatus: String = "off",
    val peers: List<SyncPeerRow> = emptyList(),
    val offer: PairingOffer? = null,
    val lastSession: SyncSessionRecord? = null,
    val lastServed: SyncServedReport? = null,
    val held: List<HeldSyncEntry> = emptyList(),
    val message: String? = null,
)

/**
 * Desk in-app sync (Slice 7b, ARCHITECTURE §9/§19): the LAN listener bound to ONE owner-chosen
 * site-local IPv4 interface (never the wildcard; [loopbackMode] = 127.0.0.1 for selftests/tests only),
 * QR / text-code pairing with one-time PSKs, [SyncCoordinator] triggers (15 min, 5 s after writes,
 * [syncNow] for Night Mind) and the status state for the Sync tab. Remote events are applied only via
 * the shared `SyncSession` -> `EventStore.applyRemote`. No PSK, key or payload is ever logged.
 */
internal class DeskSyncService(
    private val runtime: VaultFlowRuntime,
    private val nodeId: String,
    private val settingsStore: DeskSyncSettingsStore,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val interfaces: () -> List<LanInterface> = LanInterfaces::list,
    private val loopbackMode: Boolean = false,
    private val autoTick: Boolean = true,
    private val backoff: SyncBackoff = SyncBackoff(),
    offerTtlMs: Long = PairingOfferBook.DEFAULT_TTL_MS,
) {
    private val _state = MutableStateFlow(DeskSyncUiState(nodeId = nodeId, loopbackMode = loopbackMode))
    val state: StateFlow<DeskSyncUiState> = _state.asStateFlow()

    private val locks = SyncPeerLocks()
    private val offers = PairingOfferBook(clockNowMs, offerTtlMs)
    private val lifecycle = Mutex()
    private var keyring: SyncKeyring? = null
    private var coordinator: SyncCoordinator? = null
    private var resolver: HeldSyncResolver? = null
    private var server: DesktopTcpSyncServer? = null
    private var tickJob: Job? = null

    /** Address the listener is bound to (tests assert it is never the wildcard). */
    val boundAddress: InetAddress? get() = server?.boundAddress

    suspend fun start() {
        val ready = runtime.awaitReady()
        val session = runtime.getSyncSession()
        val ring = SyncKeyring(ready.database, nodeId, clockNowMs).also { it.staticKey() }
        val coord = SyncCoordinator(
            peers = { if (_state.value.settings.enabled) ring.pairedPeers().map { SyncPeerTarget(it.node, it.lanHint) } else emptyList() },
            connector = TcpSyncPeerConnector(ring, session),
            locks = locks,
            clockNowMs = clockNowMs,
            config = session.scheduleConfig,
            backoff = backoff,
            onSession = { r ->
                if (r.received > 0) runtime.onRemoteEventsApplied()
                _state.update { it.copy(lastSession = r) }
                refresh()
            },
        )
        lifecycle.withLock {
            keyring = ring
            coordinator = coord
            resolver = WarningHeldSyncResolver(ready.database, ready.eventStore, clockNowMs)
        }
        scope.launch { coord.status.collect { refresh() } }
        applySettings(settingsStore.load(), persist = false)
    }

    /** Saves [s] and (re)starts or stops the listener and triggers. */
    suspend fun applySettings(s: DeskSyncSettings, persist: Boolean = true) {
        if (persist) runCatching { settingsStore.save(s) }
        lifecycle.withLock {
            stopListenerLocked()
            _state.update { it.copy(settings = s, interfaces = interfaces()) }
            val coord = coordinator ?: return@withLock
            if (!s.enabled) {
                runtime.attachSyncTrigger(null)
                _state.update { it.copy(listening = null, listenerStatus = "off") }
                return@withLock
            }
            val address = resolveBindAddress(s)
            if (address == null) {
                runtime.attachSyncTrigger(null)
                _state.update { it.copy(listening = null, listenerStatus = "pick a LAN interface (\"${s.bindAddress}\" is not an up, site-local IPv4 address)") }
                return@withLock
            }
            val ring = checkNotNull(keyring)
            try {
                val policy = KeyringResponderPolicy(
                    localNode = nodeId, keyring = ring, offers = offers, locks = locks,
                    served = { r ->
                        if (r.received > 0) runtime.onRemoteEventsApplied()
                        _state.update { it.copy(lastServed = r) }
                        refresh()
                    },
                    paired = { node ->
                        _state.update { it.copy(offer = null, message = "Paired with $node") }
                        scope.launch {
                            offers.cancel()
                            refresh()
                        }
                    },
                )
                val srv = DesktopTcpSyncServer(nodeId, ring.staticKey(), runtime.getSyncSession(), policy, address, s.port)
                srv.start()
                server = srv
                val hint = "${srv.boundAddress.hostAddress}:${srv.boundPort}"
                _state.update { it.copy(listening = hint, listenerStatus = "listening on $hint") }
            } catch (e: Exception) {
                _state.update { it.copy(listening = null, listenerStatus = "listener error: ${e::class.simpleName}: ${e.message ?: ""}".take(160)) }
            }
            runtime.attachSyncTrigger(coord)
            if (autoTick && tickJob == null) tickJob = coord.launchIn(scope)
        }
        refresh()
    }

    /** Creates a one-time pairing offer (10 min, single use). Needs a running listener for `lan_hint`. */
    suspend fun createPairingOffer(): PairingOffer? {
        val hint = _state.value.listening ?: return null.also { message("Turn sync on (listener running) before pairing") }
        val ring = keyring ?: return null
        val offer = offers.create(nodeId, ring.staticPublicHex(), hint)
        _state.update { it.copy(offer = offer, message = null) }
        return offer
    }

    suspend fun cancelPairingOffer() {
        offers.cancel()
        _state.update { it.copy(offer = null) }
    }

    /** Desk<->Desk: pairs with another Desk's text code (the same JSON its QR shows). */
    suspend fun pairWithCode(code: String): Result<String> {
        val ring = keyring ?: return Result.failure(IllegalStateException("sync not started"))
        val result = runCatching {
            val payload = PairingQrPayload.decode(code.trim())
            TcpSyncPairing.pair(nodeId, ring, payload, _state.value.listening.orEmpty())
        }
        message(result.fold({ "Paired with $it" }, { "Pairing failed: ${it::class.simpleName}" }))
        refresh()
        return result
    }

    /** Removes the peer's pin + session PSK after any in-flight session with it; later connections are refused. */
    suspend fun unpair(node: String) {
        val ring = keyring ?: return
        locks.forPeer(node).withLock { ring.unpair(node) }
        message("Unpaired $node")
        refresh()
    }

    suspend fun syncNow(reason: String): SyncNowReport {
        if (!_state.value.settings.enabled) return SyncNowReport.disabled(reason)
        return coordinator?.syncNow(reason) ?: SyncNowReport.disabled(reason)
    }

    /** Test / selftest hook when [autoTick] is false. */
    suspend fun tick(nowMs: Long): List<SyncSessionRecord> =
        if (_state.value.settings.enabled) coordinator?.tick(nowMs).orEmpty() else emptyList()

    suspend fun retryHeld(entry: HeldSyncEntry) {
        resolver?.retry(entry)
        refresh()
        if (entry.kind != "sync_conflict") scope.launch { syncNow("held_retry") }
    }

    suspend fun dismissHeld(entry: HeldSyncEntry) {
        resolver?.dismiss(entry)
        runtime.refreshState()
        refresh()
    }

    fun refresh() {
        val ring = keyring ?: return
        val statuses = coordinator?.status?.value.orEmpty()
        val peers = runCatching { ring.pairedPeers() }.getOrDefault(emptyList()).map { SyncPeerRow(it, statuses[it.node]) }
        val held = runCatching { resolver?.list().orEmpty() }.getOrDefault(emptyList())
        val offer = _state.value.offer?.takeIf { clockNowMs() < it.expiresAtMs }
        _state.update { it.copy(ready = true, peers = peers, held = held, offer = offer) }
    }

    fun shutdown() {
        tickJob?.cancel()
        runCatching { server?.close() }
        server = null
        runtime.attachSyncTrigger(null)
    }

    private fun message(m: String?) = _state.update { it.copy(message = m) }

    private fun stopListenerLocked() {
        runCatching { server?.close() }
        server = null
    }

    private fun resolveBindAddress(s: DeskSyncSettings): InetAddress? {
        if (loopbackMode) return InetAddress.getByName(LOOPBACK)
        val chosen = interfaces().firstOrNull { it.address == s.bindAddress } ?: return null
        val addr = InetAddress.getByName(chosen.address)
        return addr.takeIf { !it.isAnyLocalAddress && !it.isLoopbackAddress && it.isSiteLocalAddress }
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
