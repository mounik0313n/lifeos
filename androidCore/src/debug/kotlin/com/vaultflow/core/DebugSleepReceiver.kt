package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.sleep.ScreenEvent
import com.vaultflow.shared.sleep.ScreenTimeline
import com.vaultflow.shared.sleep.SleepEstimator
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
 * - `SLEEP_TRACE`: the last 48 h of screen-on stretches (IST times, length, unlocked flag, glow flag) and the
 *   wake-up episodes the estimator sees, to judge accuracy on a real phone. Moments only: no apps, no content.
 */
class DebugSleepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ESTIMATE && intent.action != ACTION_DUMP && intent.action != ACTION_TRACE) return
        val app = context.applicationContext as VaultFlowApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) { Log.w(TAG, "SLEEP=SKIPPED_LOCKED"); return@launch }
                val ready = app.runtime.awaitReady()
                val now = System.currentTimeMillis()
                val svc = SleepService(ready.database, ready.eventStore) { System.currentTimeMillis() }
                if (intent.action == ACTION_TRACE) { trace(app, now); return@launch }
                if (intent.action == ACTION_ESTIMATE) {
                    val synthetic = intent.getStringExtra(EXTRA_SYNTHETIC)
                    val res = if (synthetic == null) app.connectorHub.runSleep(now) else {
                        val events = parse(synthetic, now)
                        val r = svc.recordFromDevice(events, emptyList(), now - 48 * 3_600_000L, now)
                        r.summary()
                    }
                    Log.i(TAG, "SLEEP_ESTIMATE $res")
                    app.runtime.refreshStateAwait()
                }
                for (n in svc.reader.lastNights(7, now)) {
                    Log.i(TAG, "SLEEP_NIGHT id=${n.id} bed=${clock(n.bedMs)} wake=${clock(n.wakeMs)} asleep_min=${n.asleepMin} wakeups=${n.interruptions} source=${n.source.code} conf=${n.confidence.code}")
                }
                Log.i(TAG, "SLEEP_GOAL min=${svc.goal().minutes} user=${svc.goal().fromUser}")
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun trace(app: VaultFlowApplication, now: Long) {
        val from = now - 48 * 3_600_000L
        val events = AndroidSleepSensor(app, app.connectorHub.usage, app.connectorHub.health).screenEvents(from, now)
        if (events == null) { Log.w(TAG, "SLEEP_TRACE no_usage_access"); return }
        val iv = ScreenTimeline.intervals(events, from, now)
        Log.i(TAG, "SLEEP_TRACE moments=${events.size} stretches=${iv.size}")
        // Chunked (logd drops long bursts of lines): "<start IST>+<seconds><u = unlocked | g = glow | ->".
        iv.map { i ->
            val flag = if (i.unlocked) "u" else if (i.lengthMs < SleepEstimator.GLOW_MS) "g" else "-"
            "${clock(i.onAt)}+${i.lengthMs / 1000}$flag"
        }.chunked(25).forEachIndexed { n, c -> Log.i(TAG, "SLEEP_TRACE on#$n ${c.joinToString(" ")}") }
        SleepEstimator.episodes(iv, from, now).map { e -> "${clock(e.start)}+${(e.end - e.start) / 60_000}m" }
            .chunked(25).forEachIndexed { n, c -> Log.i(TAG, "SLEEP_TRACE ep#$n ${c.joinToString(" ")}") }
    }

    /** "12-26 07:21:36" in IST (display only). */
    private fun clock(ms: Long): String =
        java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.of("Asia/Kolkata")).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd_HH:mm:ss"))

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
        const val ACTION_TRACE = "com.vaultflow.core.debug.SLEEP_TRACE"
        const val EXTRA_SYNTHETIC = "synthetic"
    }
}
