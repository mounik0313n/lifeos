package com.vaultflow.core

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.ui.IstFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only inspection receiver for automated phone tests (`scripts/phone-test.ps1`).
 * Protected by `android.permission.DUMP`. Logs ONLY ids, timestamps, request codes, and latency
 * numbers — NEVER titles or capture text.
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
            ACTION_CANCEL_NOTIFICATIONS -> {
                val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                mgr.cancelAll()
                Log.i(TAG, "NOTIFS_CANCELLED=PASS")
            }
            ACTION_CANCEL_TEST_REMINDERS -> {
                val pending = goAsync()
                val explicitIds = intent.getStringExtra("ids")
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.toSet()
                    .orEmpty()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        if (!app.ensureUnlockedInit()) {
                            Log.w(TAG, "CANCELLED_TEST_REMINDERS=SKIPPED_LOCKED")
                            return@launch
                        }
                        val ready = app.runtime.awaitReady()
                        val engine = app.awaitReminderEngine()
                        val activeRems = ready.database.vaultFlowQueries.selectActiveReminders().executeAsList()
                        var cancelled = 0
                        for (rem in activeRems) {
                            val byId = rem.id in explicitIds
                            val item = rem.item_id?.let {
                                ready.database.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()
                            }
                            val byPrefix = item != null && item.title.lowercase().startsWith("vf ")
                            if (byId || byPrefix) {
                                engine.markDone(rem.id)
                                cancelled++
                            }
                        }
                        Log.i(TAG, "CANCELLED_TEST_REMINDERS=$cancelled")
                    } finally {
                        pending.finish()
                    }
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
                            val reqCode = ReminderEngine.stableRequestCode(r.id)
                            // Device-local armed state (re-arm evidence: armedAt moves on every rearmAll()).
                            val armed = ready.database.vaultFlowQueries.selectLocalAlarmById(r.id).executeAsOneOrNull()
                            Log.i(
                                TAG,
                                "REMINDER id=${r.id} reqCode=$reqCode fireAt=${r.fire_at} ist=\"$ist\" " +
                                    "itemId=${r.item_id ?: "none"} affinity=${r.device_affinity} " +
                                    "cancelled=${r.cancelled} rrule=${r.rrule ?: "none"} fired=${r.last_fired ?: 0L} " +
                                    "osReg=${armed?.os_registered ?: -1} armedAt=${armed?.armed_at ?: 0L}",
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
                        val shared = active.count { it.caps.contains("SHARE") } // P0-3 share leg: untrusted share captures
                        Log.i(TAG, "ITEMS count=${active.size} pending=$qCount share=$shared")
                        // Sync harness: `--es title_b64 <base64 UTF-8>` = is an active item with exactly this
                        // (synthetic) title here? Logs found + id only, never the title.
                        intent.getStringExtra("title_b64")?.let { b64 ->
                            val title = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                            val hit = active.firstOrNull { it.title == title }
                            Log.i(TAG, "ITEM_MATCH found=${hit != null} id=${hit?.id ?: "-"}")
                        }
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
        const val ACTION_CANCEL_NOTIFICATIONS = "com.vaultflow.core.debug.CANCEL_NOTIFICATIONS"
        const val ACTION_CANCEL_TEST_REMINDERS = "com.vaultflow.core.debug.CANCEL_TEST_REMINDERS"
    }
}
