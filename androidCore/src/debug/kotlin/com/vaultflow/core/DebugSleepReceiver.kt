package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.sleep.ScreenEvent
import com.vaultflow.shared.sleep.SleepService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only (DUMP-protected) sleep hooks for emulator / phone tests (logs numbers only):
 * - `SLEEP_ESTIMATE`: one real pass over UsageEvents (same path as app start / hourly worker);
 *   with `--es synthetic "<on>-<off>[u],..."` (minutes before now, `u` = unlocked) it records from those
 *   synthetic screen-on stretches instead, e.g. `"720-700u,410-407,95-0u"` = bed 11h40m ago, one wake-up, up 95 min ago.
 * - `SLEEP_DUMP`: the last 7 tracked nights.
 */
class DebugSleepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ESTIMATE && intent.action != ACTION_DUMP) return
        val app = context.applicationContext as VaultFlowApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) { Log.w(TAG, "SLEEP=SKIPPED_LOCKED"); return@launch }
                val ready = app.runtime.awaitReady()
                val now = System.currentTimeMillis()
                val svc = SleepService(ready.database, ready.eventStore) { System.currentTimeMillis() }
                if (intent.action == ACTION_ESTIMATE) {
                    val synthetic = intent.getStringExtra(EXTRA_SYNTHETIC)
                    val res = if (synthetic == null) app.connectorHub.runSleep(now) else {
                        val events = parse(synthetic, now)
                        val r = svc.recordFromDevice(events, emptyList(), now - 48 * 3_600_000L, now)
                        "recorded=${r.recorded.size} upgraded=${r.upgraded.size} skipped=${r.skipped.values.joinToString("|")}"
                    }
                    Log.i(TAG, "SLEEP_ESTIMATE $res")
                    app.runtime.refreshStateAwait()
                }
                for (n in svc.reader.lastNights(7, now)) {
                    Log.i(TAG, "SLEEP_NIGHT id=${n.id} bed=${n.bedMs} wake=${n.wakeMs} asleep_min=${n.asleepMin} wakeups=${n.interruptions} source=${n.source.code} conf=${n.confidence.code}")
                }
                Log.i(TAG, "SLEEP_GOAL min=${svc.goal().minutes} user=${svc.goal().fromUser}")
            } finally {
                pending.finish()
            }
        }
    }

    /** "720-700u,410-407" → ON/OFF(/UNLOCK) moments, minutes before [now]. */
    private fun parse(spec: String, now: Long): List<ScreenEvent> = spec.split(',').mapNotNull { part ->
        val unlocked = part.trim().endsWith("u")
        val (a, b) = part.trim().removeSuffix("u").split('-').mapNotNull { it.trim().toLongOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
        val on = now - a * 60_000L
        val off = now - b * 60_000L
        listOfNotNull(ScreenEvent(on, ScreenEvent.Kind.ON), if (unlocked) ScreenEvent(on + 1_000L, ScreenEvent.Kind.UNLOCK) else null, if (b > 0) ScreenEvent(off, ScreenEvent.Kind.OFF) else null)
    }.flatten()

    companion object {
        const val TAG = "VF_DEBUG"
        const val ACTION_ESTIMATE = "com.vaultflow.core.debug.SLEEP_ESTIMATE"
        const val ACTION_DUMP = "com.vaultflow.core.debug.SLEEP_DUMP"
        const val EXTRA_SYNTHETIC = "synthetic"
    }
}
