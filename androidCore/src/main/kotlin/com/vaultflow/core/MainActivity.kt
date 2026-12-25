package com.vaultflow.core

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.vaultflow.shared.capture.LaunchIntentSanitizer
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.CaptureHandle
import com.vaultflow.shared.ui.UndoPrompt
import com.vaultflow.shared.ui.VaultFlowApp
import com.vaultflow.shared.ui.VaultFlowIntent
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = application as VaultFlowApplication
    private val runtime get() = app.runtime
    private var pendingTapStartNs: Long? = null
    private var pendingTapSource: String = "launcher"
    private var pendingTapMode: String = "cold"

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* handled gracefully */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        val activityStartNs = SystemClock.elapsedRealtimeNanos()
        super.onCreate(savedInstanceState)
        requestNotificationsIfNeeded()
        handleLaunchIntent(intent, mode = "cold", fallbackStartNs = activityStartNs)

        setContent {
            val state by runtime.uiState.collectAsState()
            VaultFlowApp(
                state = state,
                onIntent = { uiIntent -> handleUiIntent(uiIntent, state.captureInput) },
                onInputFocused = {
                    val startNs = pendingTapStartNs
                    if (startNs != null) {
                        val ms = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000.0
                        app.latencyBuffer.record(
                            LatencySample(
                                kind = "TAP_TO_INPUT",
                                source = pendingTapSource,
                                itemId = "",
                                ms = ms,
                                mode = pendingTapMode,
                            ),
                        )
                        Log.i(
                            TAG_LAT,
                            "TAP_TO_INPUT source=$pendingTapSource mode=$pendingTapMode ms=${"%.1f".format(ms)}",
                        )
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
            app.latencyBuffer.record(
                LatencySample(
                    kind = "WARM_FIRST_FRAME",
                    source = "intent",
                    itemId = "",
                    ms = ms,
                    mode = "warm",
                ),
            )
            Log.i(TAG_LAT, "WARM_FIRST_FRAME ms=${"%.1f".format(ms)}")
        }
        handleLaunchIntent(intent, mode = "warm", fallbackStartNs = newIntentStartNs)
    }

    private fun handleLaunchIntent(intent: Intent?, mode: String, fallbackStartNs: Long) {
        if (intent == null) return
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

    private fun handleUiIntent(intent: VaultFlowIntent, currentInput: String) {
        when (intent) {
            is VaultFlowIntent.SelectTab -> runtime.updateUi { it.copy(selectedTab = intent.tab) }
            is VaultFlowIntent.CaptureInputChanged -> runtime.updateUi { it.copy(captureInput = intent.text) }
            is VaultFlowIntent.SubmitCapture -> {
                val raw = currentInput.trim()
                if (raw.isEmpty()) return
                val startNs = intent.submitStartNs ?: SystemClock.elapsedRealtimeNanos()
                runtime.updateUi { it.copy(captureInput = "") }
                lifecycleScope.launch {
                    val handle = runtime.submitCapture(
                        raw = raw,
                        source = intent.source,
                        caps = listOf(CapSource.USER),
                    )
                    val ms = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000.0
                    app.latencyBuffer.record(
                        LatencySample(
                            kind = "SUBMIT_TO_ROW",
                            source = intent.source,
                            itemId = handle.itemId.value,
                            ms = ms,
                        ),
                    )
                    Log.i(
                        TAG_LAT,
                        "SUBMIT_TO_ROW source=${intent.source} item_id=${handle.itemId.value} ms=${"%.1f".format(ms)}",
                    )
                    runtime.updateUi {
                        it.copy(
                            undoPrompt = UndoPrompt(
                                itemId = handle.itemId,
                                label = raw.take(32),
                                createdEventId = handle.createdEventId,
                                isQueued = handle.isQueued,
                            ),
                        )
                    }
                }
            }
            is VaultFlowIntent.UndoLast -> {
                lifecycleScope.launch {
                    runtime.undoCapture(
                        CaptureHandle(
                            captureId = intent.prompt.itemId,
                            itemId = intent.prompt.itemId,
                            createdEventId = intent.prompt.createdEventId,
                            isQueued = intent.prompt.isQueued,
                        ),
                    )
                    runtime.updateUi { it.copy(undoPrompt = null) }
                }
            }
            VaultFlowIntent.DismissUndo -> runtime.updateUi { it.copy(undoPrompt = null) }
            is VaultFlowIntent.DismissCard -> runtime.dismissCard(intent.cardId)
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        const val TAG_LAT = "VF_CAPTURE_LAT"
    }
}
