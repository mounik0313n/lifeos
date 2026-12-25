package com.vaultflow.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.Signal

/** §10 battery/storage connector: numbers only (level, charging, free/total MB). No permission needed. */
class AndroidDeviceConnector(private val context: Context) : Connector {
    override val id = ConnectorIds.DEVICE
    override val permissions: List<String> = emptyList()
    override val purpose = "Battery and storage levels for low-battery / low-storage nudges"
    override val retentionMs = 14L * 24 * 3_600_000L

    override suspend fun status() = ConnectorStatus(ConnectorState.READY)

    override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> {
        val out = mutableListOf<Signal>()
        // Sticky broadcast read (null receiver): registers nothing.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (battery != null) {
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (level >= 0) out += DeviceSignals.battery(level * 100 / scale, plugged, nowMs)
        }
        runCatching {
            val fs = StatFs(Environment.getDataDirectory().path)
            out += DeviceSignals.storage(fs.availableBytes / MB, fs.totalBytes / MB, nowMs)
        }
        return out
    }

    private companion object {
        const val MB = 1024L * 1024L
    }
}
