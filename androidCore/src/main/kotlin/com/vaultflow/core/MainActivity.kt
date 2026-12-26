package com.vaultflow.core

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.vaultflow.shared.capture.LaunchIntentSanitizer
import com.vaultflow.shared.health.HEALTH_DESTINATION_ID
import com.vaultflow.shared.health.HealthController
import com.vaultflow.shared.health.HealthPanel
import com.vaultflow.shared.health.healthDestination
import com.vaultflow.shared.ui.PHONE_DASH_ID
import com.vaultflow.shared.ui.PHONE_LIFE_ID
import com.vaultflow.shared.ui.PhoneNav
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.dashboardDestination
import com.vaultflow.shared.ui.lifeDestination
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import com.vaultflow.shared.ui.onboarding.OnboardingController

class MainActivity : ComponentActivity() {
    private val app get() = application as VaultFlowApplication
    private val runtime get() = app.runtime
    private var pendingTapStartNs: Long? = null
    private var pendingTapSource: String = "launcher"
    private var pendingTapMode: String = "cold"
    @Volatile private var composition: PhoneComposition? = null // life read live: set inside start(); Life/Dashboard poll
    private val life get() = composition?.life
    private val navRequests = MutableSharedFlow<String>(extraBufferCapacity = 1) // setup → My health
    private val backPresses = MutableSharedFlow<Unit>(extraBufferCapacity = 1) // system Back → VaultFlowApp
    @Volatile private var workLife: com.vaultflow.shared.guide.WorkLifeScoreSource? = null // Dashboard work-life tile
    private val sleepPlatform = PhoneSleepPlatform({ app }) { connectorPermissions.handle(com.vaultflow.shared.ui.ConnectorsIntent.Grant(com.vaultflow.shared.connectors.ConnectorIds.USAGE)) } // sleep card
    private val health by lazy { HealthController(runtime, lifecycleScope, { System.currentTimeMillis() }, "phone", sleepPlatform) } // Health profile + sleep
    private val intentHandler by lazy {
        VaultFlowIntentHandler(
            runtime = runtime,
            scope = lifecycleScope,
            nanoTime = { SystemClock.elapsedRealtimeNanos() },
            onCaptureLatency = { source, itemId, ms ->
                app.latencyBuffer.record(LatencySample(kind = "SUBMIT_TO_ROW", source = source, itemId = itemId, ms = ms))
                Log.i(TAG_LAT, "SUBMIT_TO_ROW source=$source item_id=$itemId ms=${"%.1f".format(ms)}")
            },
            onConnectorsIntent = { connectorPermissions.handle(it) }, // Connectors
            lifeRoute = { life }, // Life areas: "gym 45 min" logs instead of creating a task
            healthQuickLog = health::quickLogFromCapture, // "bp 130/85" captures become vitals
        )
    }

    // Connectors: registers the calendar / Health Connect permission launchers (before STARTED).
    private val connectorPermissions = ConnectorPermissions(this) { app.connectorHub }

    // Onboarding: 3-minute setup (first run; Settings → Run setup again) with the phone permissions checklist.
    private val onboardingPlatform = OnboardingPermissions(this, connectorPermissions, { app.connectorHub }, { onboarding.refreshDevice() }) { navRequests.tryEmit(HEALTH_DESTINATION_ID) }
    private val settingsHost = PhoneSettingsHost(lifecycleScope, onboardingPlatform) { composition } // Settings: notification access, Sync
    private val onboarding: OnboardingController by lazy { OnboardingController(runtime, lifecycleScope, onboardingPlatform) { System.currentTimeMillis() } }

    override fun onResume() {
        super.onResume()
        connectorPermissions.onResume() // Connectors: re-check grants after Settings / Health Connect
        lifecycleScope.launch { sleepPlatform.onResume { health.refresh() } } // sleep: first pass right after usage access
        if (onboarding.state.value.visible) onboarding.refreshDevice() // Onboarding: ticks after a Settings screen
        settingsHost.refresh() // notification access may have changed in system Settings
    }

    private val notificationsAsk = NotificationPermissionAsk(this) // POST_NOTIFICATIONS launcher (before STARTED)

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityStartNs = SystemClock.elapsedRealtimeNanos()
        super.onCreate(savedInstanceState)
        // H1 (§19): FLAG_SECURE on all CORE UI (no screenshots/recording/recents thumbnail); DEVICE-PENDING.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        notificationsAsk.requestIfNeeded()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { backPresses.tryEmit(Unit) } })
        handleLaunchIntent(intent, mode = "cold", fallbackStartNs = activityStartNs)
        onboarding.start()

        lifecycleScope.launch { composition = runCatching { app.awaitComposition() }.getOrNull()?.also(settingsHost::attach); settingsHost.refresh(); workLife = runCatching { runtime.workLifeSource() }.getOrNull() }
        setContent {
            val state by runtime.uiState.collectAsState()
            val skills = androidx.compose.runtime.remember(runtime) {
                com.vaultflow.shared.ui.SkillsController(lifecycleScope, runtime::awaitReady, System::currentTimeMillis, onChanged = { runtime.refreshState() })
            }
            val more = androidx.compose.runtime.remember(runtime) { PhoneMoreScreens.destinations(app, lifecycleScope) { composition } } // More → Work · Rules · Activity
            VaultFlowApp(
                state = state,
                extraDestinations = listOf(dashboardDestination(PHONE_DASH_ID, null, PHONE_LIFE_ID, feeds = { life?.let { com.vaultflow.shared.life.CompanionDashboardFeeds.all(it) { workLife } }.orEmpty() }) { life }, lifeDestination(PHONE_LIFE_ID, null) { life }, com.vaultflow.shared.ui.skillsDestination(skills), healthDestination { HealthPanel(health) }) + more, // Life tabs: Areas, 7 days, Health, Skills, Money
                bottomNav = PhoneNav.layout, // 5 places: Now · Plan · Inbox · Life · More
                clockNowMs = System::currentTimeMillis, todaySummary = com.vaultflow.shared.ui.rememberTodaySummary(state, System::currentTimeMillis) { life }, // home bento: greeting, timeline, health
                onIntent = { uiIntent -> intentHandler.handle(uiIntent) },
                onboarding = onboarding,
                initialTheme = PhoneUiPrefs.theme(this), onThemeChange = { PhoneUiPrefs.setTheme(this, it) }, // device-local prefs, not events
                initialLabs = PhoneUiPrefs.labs(this), onLabsChange = { PhoneUiPrefs.setLabs(this, it) },
                platformSettings = settingsHost.state.collectAsState().value,
                navigationRequests = navRequests,
                backRequests = backPresses, onBackAtRoot = { moveTaskToBack(true) }, // Back: up a level, then out from Now
                onInputFocused = {
                    val startNs = pendingTapStartNs
                    if (startNs != null) {
                        val ms = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000.0
                        app.latencyBuffer.record(LatencySample(kind = "TAP_TO_INPUT", source = pendingTapSource, itemId = "", ms = ms, mode = pendingTapMode))
                        Log.i(TAG_LAT, "TAP_TO_INPUT source=$pendingTapSource mode=$pendingTapMode ms=${"%.1f".format(ms)}")
                        pendingTapStartNs = null
                    }
                },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        val newIntentStartNs = SystemClock.elapsedRealtimeNanos()
        super.onNewIntent(intent)
        setIntent(intent)
        window.decorView.post {
            val ms = (SystemClock.elapsedRealtimeNanos() - newIntentStartNs) / 1_000_000.0
            app.latencyBuffer.record(LatencySample(kind = "WARM_FIRST_FRAME", source = "intent", itemId = "", ms = ms, mode = "warm"))
            Log.i(TAG_LAT, "WARM_FIRST_FRAME ms=${"%.1f".format(ms)}")
        }
        handleLaunchIntent(intent, mode = "warm", fallbackStartNs = newIntentStartNs)
    }

    private fun handleLaunchIntent(intent: Intent?, mode: String, fallbackStartNs: Long) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_NOW, false)) navRequests.tryEmit(com.vaultflow.shared.ui.VaultFlowTab.NOW.name) // widget tap
        LaunchIntentSanitizer.openTaskId(intent.action, intent.getStringExtra(LaunchIntentSanitizer.EXTRA_OPEN_TASK_ID))?.let { id -> // P0-2 reminder tap → that task (id only)
            navRequests.tryEmit(com.vaultflow.shared.ui.VaultFlowTab.INBOX.name); intentHandler.handle(com.vaultflow.shared.ui.VaultFlowIntent.OpenTask(id)) }
        val openFlag = intent.getBooleanExtra(LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE, false)
        // Strict security gate: incoming text extras are ALWAYS ignored.
        if (LaunchIntentSanitizer.shouldOpenCapture(intent.action, openFlag)) {
            val tapStart = intent.getLongExtra(LaunchIntentSanitizer.EXTRA_TAP_START_NS, 0L)
            pendingTapStartNs = if (tapStart > 0L) tapStart else fallbackStartNs
            pendingTapSource = intent.getStringExtra(LaunchIntentSanitizer.EXTRA_SOURCE) ?: "shortcut"
            pendingTapMode = mode
            runtime.updateUi { it.copy(focusCaptureNonce = it.focusCaptureNonce + 1) }
        }
    }

    companion object {
        const val TAG_LAT = "VF_CAPTURE_LAT"
        const val EXTRA_OPEN_NOW = "com.vaultflow.core.extra.OPEN_NOW"
    }
}
