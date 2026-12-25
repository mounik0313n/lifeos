package com.vaultflow.core

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.TileService
import com.vaultflow.shared.capture.LaunchIntentSanitizer

/**
 * Quick Settings tile for instant capture.
 * Protected by `android.permission.BIND_QUICK_SETTINGS_TILE`.
 * Sends ONLY `EXTRA_OPEN_CAPTURE = true` (no capture text).
 */
class CaptureTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE, true)
            putExtra(LaunchIntentSanitizer.EXTRA_SOURCE, "tile")
            putExtra(LaunchIntentSanitizer.EXTRA_TAP_START_NS, SystemClock.elapsedRealtimeNanos())
        }
        val pi = PendingIntent.getActivity(
            this,
            TILE_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(pi)
        } else {
            collapsePre34(intent)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun collapsePre34(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    companion object {
        private const val TILE_REQUEST_CODE = 0x5646_01
    }
}
