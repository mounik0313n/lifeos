package com.vaultflow.desk

import com.vaultflow.desk.sync.DeskSyncService
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.onboarding.DeviceFactUi
import com.vaultflow.shared.ui.onboarding.OnboardingController
import com.vaultflow.shared.ui.onboarding.OnboardingPlatform
import kotlinx.coroutines.CoroutineScope

/**
 * Desk side of the 3-minute setup: the last step shows what this laptop can do (local AI model, hotkey, sync).
 * Content-free facts only. No permissions checklist on Desk (nothing to grant).
 */
internal class DeskOnboardingPlatform(
    private val runtime: VaultFlowRuntime,
    private val controller: DeskController,
    private val sync: DeskSyncService?,
) : OnboardingPlatform {
    override val isPhone: Boolean = false

    override suspend fun deviceFacts(): List<DeviceFactUi> {
        val brain = runtime.uiState.value.ask.brain
        val hotkey = controller.state.value.settings?.settings?.hotkey.orEmpty()
        // Audit 2026-12-26: a combo another app owns used to show as working.
        val hotkeyOk = hotkey.isNotBlank() && controller.state.value.hotkeyRegistered
        val syncSettings = sync?.state?.value?.settings
        val syncOn = syncSettings?.enabled == true
        val tailscaleOn = syncSettings?.tailscale == true
        return listOf(
            DeviceFactUi("Assistant model", if (brain?.server == ServerStatus.READY) "Ready" else "Not running yet", brain?.server == ServerStatus.READY),
            DeviceFactUi(
                "Quick capture hotkey",
                when {
                    hotkey.isBlank() -> "Not set · Ctrl K works inside the app"
                    hotkeyOk -> hotkey
                    else -> "$hotkey is taken by another app · Ctrl K works inside the app"
                },
                hotkeyOk,
            ),
            DeviceFactUi(
                "Phone sync",
                when {
                    !syncOn -> "Off · turn on in Sync"
                    tailscaleOn -> "On (Wi-Fi, and Tailscale when apart)"
                    else -> "On (Wi-Fi only)"
                },
                syncOn,
            ),
        )
    }
}

/** Desk composition root helper: builds and starts the setup controller (shown on first run). */
internal fun deskOnboarding(runtime: VaultFlowRuntime, controller: DeskController, sync: DeskSyncService?, scope: CoroutineScope): OnboardingController =
    OnboardingController(runtime, scope, DeskOnboardingPlatform(runtime, controller, sync)) { System.currentTimeMillis() }.also { it.start() }
