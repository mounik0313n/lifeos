package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.ui.IstFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only inspection receiver for automated phone tests (`scripts/phone-test.ps1`).
 * Protected by `android.permission.DUMP`. Logs ONLY ids, timestamps, and latency numbers —
 * NEVER titles or capture text.
 */
class DebugInspectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as VaultFlowApplication
        when (intent.action) {
            ACTION_CLEAR_LATENCY -> {
                app.latencyBuffer.clear()
                Log.i(TAG, "LAT_CLEARED=PASS")
            }
            ACTION_DUMP_LATENCY -> {
                val samples = app.latencyBuffer.snapshot()
                Log.i(TAG, "LAT_COUNT=${samples.size}")
                for (s in samples) {
                    Log.i(
                        TAG,
                        "LAT kind=${s.kind} source=${s.source} mode=${s.mode.ifEmpty { "-" }} " +
                            "itemId=${s.itemId.ifEmpty { "-" }} ms=${"%.1f".format(s.ms)}",
                    )
                }
            }
            ACTION_DUMP_REMINDERS -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ready = app.runtime.awaitReady()
                        val rows = ready.database.vaultFlowQueries.selectAllReminders().executeAsList()
                        Log.i(TAG, "REMINDER_COUNT=${rows.size}")
                        for (r in rows) {
                            val ist = if (r.fire_at > 0L) IstFormatter.formatShort(r.fire_at) else "none"
                            Log.i(
                                TAG,
                                "REMINDER id=${r.id} fireAt=${r.fire_at} ist=\"$ist\" " +
                                    "itemId=${r.item_id ?: "none"} affinity=${r.device_affinity} " +
                                    "cancelled=${r.cancelled} rrule=${r.rrule ?: "none"} fired=${r.last_fired ?: 0L}",
                            )
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_DUMP_RECENT_ITEMS -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ready = app.runtime.awaitReady()
                        val active = ready.database.vaultFlowQueries.selectActiveItems().executeAsList()
                        val qCount = app.runtime.pendingCount()
                        Log.i(TAG, "ITEMS count=${active.size} pending=$qCount")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "VF_DEBUG"
        const val ACTION_DUMP_REMINDERS = "com.vaultflow.core.debug.DUMP_REMINDERS"
        const val ACTION_DUMP_LATENCY = "com.vaultflow.core.debug.DUMP_LATENCY"
        const val ACTION_CLEAR_LATENCY = "com.vaultflow.core.debug.CLEAR_LATENCY"
        const val ACTION_DUMP_RECENT_ITEMS = "com.vaultflow.core.debug.DUMP_RECENT_ITEMS"
    }
}
