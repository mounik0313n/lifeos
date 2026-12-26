package com.vaultflow.desk.sync

import com.vaultflow.desk.DESK_AFFINITY
import com.vaultflow.desk.DeskProfile
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.sync.SyncBackoff
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * One headless Desk (runtime + real SQLCipher file DB + [DeskSyncService]) on a TEMP profile, wired
 * exactly like `Main.kt` minus the UI/brain/sensor. Used by `--selftest --phase sync` (both processes)
 * and by the desk E2E tests. Loopback mode only: it never binds a LAN interface.
 */
internal class DeskSyncNode(
    val profileDir: File,
    val clockNowMs: () -> Long = { System.currentTimeMillis() },
    autoTick: Boolean = true,
    backoff: SyncBackoff = SyncBackoff(),
    offerTtlMs: Long = com.vaultflow.shared.sync.PairingOfferBook.DEFAULT_TTL_MS,
    interfaces: () -> List<LanInterface> = LanInterfaces::list,
    loopbackMode: Boolean = true,
    /** Stand-in Tailscale address (tests: a second loopback address); null = no Tailscale listener. */
    tailnet: (() -> String?)? = null,
    /** Ask relay selftest: a phone-like relaying wiring or a Desk fake-planner wiring (default: no brain). */
    brain: com.vaultflow.shared.brain.BrainWiring? = null,
    /** Selftests / tests only: this Desk answers Match on its own in 6-digit pairing. */
    autoConfirmSas: Boolean = false,
) {
    val nodeId: String = DeskProfile.loadOrCreateNodeId(profileDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val driver = DesktopDbFactory(baseDir = profileDir).createDriver("vaultflow.db")
    val runtime = VaultFlowRuntime(
        nodeId = nodeId,
        ioDispatcher = Dispatchers.IO,
        clockNowMs = clockNowMs,
        openDatabase = { VaultFlowDatabase(driver) },
        appLabel = "DESK",
        deviceAffinity = DESK_AFFINITY,
        // Headless Night Mind (no backup / brain, no window watcher) so step A2 night-start sync is testable.
        night = com.vaultflow.shared.night.NightWiring(),
        brain = brain,
    )
    val sync = DeskSyncService(
        runtime = runtime,
        nodeId = nodeId,
        settingsStore = DeskSyncSettingsStore(profileDir),
        scope = scope,
        clockNowMs = clockNowMs,
        interfaces = interfaces,
        loopbackMode = loopbackMode,
        autoTick = autoTick,
        backoff = backoff,
        offerTtlMs = offerTtlMs,
        tailnet = tailnet,
        autoConfirmSas = autoConfirmSas,
    )

    suspend fun start(enable: Boolean = true, port: Int = 0) {
        runtime.start()
        runtime.awaitReady()
        sync.start()
        if (enable) sync.applySettings(DeskSyncSettings(enabled = true, bindAddress = "", port = port))
    }

    suspend fun db(): VaultFlowDatabase = runtime.awaitReady().database

    fun close() {
        sync.shutdown()
        scope.cancel()
        runCatching { driver.close() }
    }
}
