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
import com.vaultflow.shared.sync.SasPairingWindow
import com.vaultflow.shared.sync.SasPrompt
import com.vaultflow.shared.sync.SasResponderHooks
import com.vaultflow.shared.sync.SasWindowState
import com.vaultflow.shared.sync.TcpSasPairing
import com.vaultflow.shared.sync.SyncAddresses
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
import kotlinx.coroutines.delay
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
    /** "ip:port" while the listener is bound (the LAN one, or the Tailscale one when there is no LAN), else null. */
    val listening: String? = null,
    /** "ip:port" of the Tailscale listener while bound, else null (owner decision 2026-12-26). */
    val tailnet: String? = null,
    val listenerStatus: String = "off",
    /** A Tailscale interface is up on this laptop (shows the firewall / network-profile hint). */
    val tailnetDetected: Boolean = false,
    /** How many times the health check re-bound a dead listener (robustness audit 2026-12-26). */
    val rebinds: Int = 0,
    val peers: List<SyncPeerRow> = emptyList(),
    val offer: PairingOffer? = null,
    val lastSession: SyncSessionRecord? = null,
    val lastServed: SyncServedReport? = null,
    val held: List<HeldSyncEntry> = emptyList(),
    val message: String? = null,
    /** The interface auto-picked when the owner chose none (bug fix 2026-12-26), else null. */
    val autoLan: String? = null,
    /** "Pair a phone" 6-digit window (owner decision 2026-12-26). */
    val sas: SasWindowState = SasWindowState(),
)

/**
 * Desk in-app sync (Slice 7b, ARCHITECTURE §9/§19): the LAN listener bound to ONE owner-chosen
 * site-local IPv4 interface (never the wildcard; [loopbackMode] = 127.0.0.1 for selftests/tests only),
 * plus (owner decision 2026-12-26) a second listener on the Tailscale interface when one is up
 * ([TailnetInterfaces]; same port, same responder policy), so the phone can sync when the devices are apart,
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
    /** Tailscale address to bind, or null. Default: [TailnetInterfaces.detect]; loopback mode: none unless injected. */
    tailnet: (() -> String?)? = null,
    /** Answers Match on this Desk by itself. ONLY the `--selftest` sync phases set it; never a normal run. */
    autoConfirmSas: Boolean = false,
    /** Shown on the phone while pairing. */
    private val deskName: String = defaultDeskName(),
    /** mDNS `_vaultflow._tcp` announcements while the pairing window is open (null in loopback / tests). */
    private val announcer: ((lanAddress: String, port: Int) -> AutoCloseable?)? = null,
) {
    private val tailnetAddress: () -> String? = tailnet ?: if (loopbackMode) ({ null }) else TailnetInterfaces::detect
    private val _state = MutableStateFlow(DeskSyncUiState(nodeId = nodeId, loopbackMode = loopbackMode))
    val state: StateFlow<DeskSyncUiState> = _state.asStateFlow()

    private val locks = SyncPeerLocks()
    private val offers = PairingOfferBook(clockNowMs, offerTtlMs)
    private val sasWindow = SasPairingWindow(clockNowMs, autoConfirm = autoConfirmSas)
    private var announcement: AutoCloseable? = null
    private val lifecycle = Mutex()
    private var keyring: SyncKeyring? = null
    private var coordinator: SyncCoordinator? = null
    private var resolver: HeldSyncResolver? = null
    private var server: DesktopTcpSyncServer? = null
    private var tailnetServer: DesktopTcpSyncServer? = null
    private var tickJob: Job? = null
    private var tailnetWatch: Job? = null
    @Volatile private var lastTailnetTried: String? = null

    /** Address the listener is bound to (tests assert it is never the wildcard). */
    val boundAddress: InetAddress? get() = server?.boundAddress ?: tailnetServer?.boundAddress

    /** Address of the Tailscale listener, if bound (tests assert it is never the wildcard). */
    val tailnetBoundAddress: InetAddress? get() = tailnetServer?.boundAddress

    suspend fun start() {
        val ready = runtime.awaitOpened() // laptop-bugfixes: also after a failed open + Retry
        val session = runtime.getSyncSession()
        val ring = SyncKeyring(ready.database, nodeId, clockNowMs).also { it.staticKey() }
        val coord = SyncCoordinator(
            peers = { if (_state.value.settings.enabled) ring.pairedPeers().map { SyncPeerTarget(it.node, it.lanHint, it.routes.fallbacks()) } else emptyList() },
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
        scope.launch {
            sasWindow.state.collect { w ->
                _state.update { it.copy(sas = w) }
                if (!w.open) stopAnnouncing()
            }
        }
        applySettings(settingsStore.load(), persist = false)
        if (autoTick && !loopbackMode) tailnetWatch = scope.launch { watchTailnet() }
    }

    /** Once a minute: [healthCheck]. */
    private suspend fun watchTailnet() {
        while (true) {
            delay(TAILNET_WATCH_MS)
            runCatching { healthCheck() }
        }
    }

    /**
     * Listener health (robustness audit 2026-12-26). Re-applies the settings (rebinds both listeners) when
     * - a bound listener died (socket closed under us, accept loop gone: e.g. the Tailscale adapter reset), or
     * - Tailscale connected / got a new address after Desk started (compared with the last address we TRIED,
     *   so a bind failure is not retried every minute).
     * Returns the reason code (`dead_listener` / `tailnet_changed`) or null when nothing was done. Read-only
     * towards the OS: never runs netsh or any admin command.
     */
    suspend fun healthCheck(): String? {
        val s = _state.value.settings
        if (!s.enabled) return null
        val dead = lifecycle.withLock { listOfNotNull(server, tailnetServer).any { !it.isHealthy } }
        val tsChanged = s.tailscale &&
            runCatching { resolveTailnetAddress()?.hostAddress?.substringBefore('%') }.getOrNull() != lastTailnetTried
        val reason = when {
            dead -> "dead_listener"
            tsChanged -> "tailnet_changed"
            else -> return null
        }
        println("VF_SYNC LISTENER_REBIND reason=$reason") // code only
        applySettings(s, persist = false)
        if (dead) _state.update { it.copy(rebinds = it.rebinds + 1) }
        return reason
    }

    /** Test seam: drops the bound listeners' sockets the way an adapter reset does (no state change). */
    internal fun simulateListenerLossForTest() {
        server?.simulateSocketLossForTest()
        tailnetServer?.simulateSocketLossForTest()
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
                _state.update { it.copy(listening = null, tailnet = null, listenerStatus = "off") }
                return@withLock
            }
            val address = resolveBindAddress(s)
            _state.update { it.copy(autoLan = if (s.bindAddress.isBlank() && !loopbackMode) address?.hostAddress else null) }
            val detectedTs = if (s.tailscale) resolveTailnetAddress() else null
            lastTailnetTried = detectedTs?.hostAddress?.substringBefore('%')
            _state.update { it.copy(tailnetDetected = detectedTs != null) }
            val tsAddress = detectedTs?.takeIf { it != address }
            if (address == null && tsAddress == null) {
                runtime.attachSyncTrigger(null)
                _state.update { it.copy(listening = null, tailnet = null, listenerStatus = if (s.bindAddress.isBlank()) "no Wi-Fi or Ethernet network found: connect to your home network" else "pick a LAN interface (\"${s.bindAddress}\" is not an up, site-local IPv4 address)") }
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
                        _state.update { it.copy(offer = null, message = "Paired. The phone can sync now.") }
                        scope.launch {
                            offers.cancel()
                            refresh()
                        }
                    },
                    sas = SasResponderHooks(sasWindow, deskName, { _state.value.listening.orEmpty() }, { _state.value.tailnet }),
                )
                var lanHint: String? = null
                var port = s.port
                if (address != null) {
                    val srv = DesktopTcpSyncServer(nodeId, ring.staticKey(), runtime.getSyncSession(), policy, address, s.port)
                    srv.start()
                    server = srv
                    port = srv.boundPort
                    lanHint = SyncAddresses.formatHostPort(srv.boundAddress.hostAddress, srv.boundPort)
                }
                // Tailscale listener: same port, same policy. A failure here never takes the LAN listener down.
                val tsHint = tsAddress?.let { ts ->
                    runCatching {
                        val srv = DesktopTcpSyncServer(nodeId, ring.staticKey(), runtime.getSyncSession(), policy, ts, port)
                        srv.start()
                        tailnetServer = srv
                        SyncAddresses.formatHostPort(srv.boundAddress.hostAddress.substringBefore('%'), srv.boundPort)
                    }.getOrNull()
                }
                val listening = lanHint ?: tsHint
                val status = when {
                    listening == null -> "listener error: Tailscale address could not be bound"
                    lanHint != null && tsHint != null -> "listening on $lanHint and Tailscale $tsHint"
                    lanHint != null -> "listening on $lanHint"
                    else -> "listening on Tailscale $tsHint only (no LAN interface)"
                }
                _state.update { it.copy(listening = listening, tailnet = tsHint, listenerStatus = status) }
            } catch (e: Exception) {
                stopListenerLocked()
                _state.update { it.copy(listening = null, tailnet = null, listenerStatus = "listener error: ${e::class.simpleName}: ${e.message ?: ""}".take(160)) }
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
        val offer = offers.create(nodeId, ring.staticPublicHex(), hint, _state.value.tailnet)
        _state.update { it.copy(offer = offer, message = null) }
        return offer
    }

    /**
     * "Pair a phone" (owner decision 2026-12-26): opens the 5-minute, 3-attempt 6-digit pairing window on the
     * running listener, and announces `_vaultflow._tcp` on the LAN while it is open so the phone can find us.
     */
    suspend fun openPairWindow(): Boolean {
        val hint = _state.value.listening ?: return false.also { message("Turn sync on (listener running) before pairing") }
        sasWindow.open()
        message(null)
        stopAnnouncing()
        val lan = _state.value.listening?.takeIf { _state.value.tailnet != it }
        val hp = lan?.let(SyncAddresses::parseHostPort)
        val announce = announcer
        if (hp != null && announce != null) announcement = runCatching { announce(hp.first, hp.second) }.getOrNull()
        return hint.isNotEmpty()
    }

    suspend fun closePairWindow() = sasWindow.close()

    /** The owner's Match / Don't match on this Desk. */
    suspend fun decideSas(match: Boolean) = sasWindow.decide(match)

    /** Desk-initiated 6-digit pairing with another Desk at [address] (selftests; [decide] shows the digits). */
    suspend fun pairWithAddress(address: String, decide: suspend (SasPrompt) -> Boolean): Result<String> {
        val ring = keyring ?: return Result.failure(IllegalStateException("sync not started"))
        val result = runCatching { TcpSasPairing.pair(nodeId, ring, address, _state.value.listening.orEmpty(), decide) }
        message(result.fold({ "Paired. The other device can sync now." }, { "Pairing failed: ${it.message ?: it::class.simpleName}" }))
        refresh()
        return result
    }

    private fun stopAnnouncing() {
        runCatching { announcement?.close() }
        announcement = null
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
        message(result.fold({ "Paired. The other device can sync now." }, { "Pairing failed. Try again." }))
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
        stopAnnouncing()
        tickJob?.cancel()
        tailnetWatch?.cancel()
        stopListenerLocked()
        runtime.attachSyncTrigger(null)
    }

    private fun message(m: String?) = _state.update { it.copy(message = m) }

    private fun stopListenerLocked() {
        runCatching { server?.close() }
        runCatching { tailnetServer?.close() }
        server = null
        tailnetServer = null
    }

    /**
     * The Tailscale bind address: a validated tailnet literal ([TailnetInterfaces]), or (loopback mode,
     * tests only) an injected loopback address standing in for the tailnet. Never the wildcard.
     */
    private fun resolveTailnetAddress(): InetAddress? {
        val raw = runCatching { tailnetAddress() }.getOrNull()?.substringBefore('%') ?: return null
        // Literals only (getByName never resolves them): a Tailscale address, or a private IPv4 on the adapter named Tailscale.
        val ok = if (loopbackMode) SyncAddresses.parseIpv4(raw)?.get(0) == 127 else SyncAddresses.isTailnet(raw) || (SyncAddresses.isLanV4(raw) && !raw.startsWith("127."))
        if (!ok) return null
        val addr = runCatching { InetAddress.getByName(raw) }.getOrNull() ?: return null
        return addr.takeIf { !it.isAnyLocalAddress && (loopbackMode || !it.isLoopbackAddress) }
    }

    private fun resolveBindAddress(s: DeskSyncSettings): InetAddress? {
        if (loopbackMode) return InetAddress.getByName(LOOPBACK)
        val list = interfaces()
        // Bug fix 2026-12-26: no (or a vanished) choice = the best real LAN adapter, never a Hyper-V / VPN one.
        val chosen = list.firstOrNull { it.address == s.bindAddress } ?: LanInterfaces.best(list) ?: return null
        val addr = InetAddress.getByName(chosen.address)
        return addr.takeIf { !it.isAnyLocalAddress && !it.isLoopbackAddress && it.isSiteLocalAddress }
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"

        /** The laptop's name for the phone's "Do the numbers match?" screen (no DNS lookup). */
        fun defaultDeskName(): String =
            (System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME"))?.trim()?.takeIf { it.isNotEmpty() }?.take(40) ?: "Desk"
        const val TAILNET_WATCH_MS = 60_000L
    }
}
