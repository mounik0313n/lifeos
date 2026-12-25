package com.vaultflow.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.vaultflow.shared.guardian.GuardianReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * H2 phone Guardian loop (§14) + the 15-min sync trigger (§9), every 15 min even when CORE is not running.
 * AlarmManager inexact repeating (ELAPSED_REALTIME, no wakeup: battery-friendly, batched by the OS) instead
 * of WorkManager: declaring WorkManager directly pulls androidx.lifecycle metadata that is not in
 * gradle/verification-metadata.xml (no new downloads tonight). Each run = shared GuardianEngine cycle
 * (event store, projections, capture queue, approvals, reminders incl. the alarm-registry invariant with
 * the re-arm playbook) + device pull + rules time tick + sync. Logs component ids and lights only.
 */
class GuardianWorker : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as VaultFlowApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) return@launch
                val c = app.awaitComposition()
                logReport(c.periodic("worker"))
                if (!c.safeMode) {
                    val rep = withTimeoutOrNull(SYNC_BUDGET_MS) { c.sync.syncNow("interval") }
                    Log.i(SYNC_TAG, "SYNC_WORKER ok=${rep?.ok} sessions=${rep?.sessions?.size ?: 0} timeout=${rep == null}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "GUARDIAN_CYCLE=FAIL reason=${e::class.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val TAG = "VF_GUARDIAN"
        private const val SYNC_TAG = "VF_SYNC"
        private const val PERIOD_MS = 15 * 60_000L
        private const val SYNC_BUDGET_MS = 40_000L

        fun logReport(report: GuardianReport) {
            val parts = report.components.joinToString(" ") { "${it.id.name}=${it.light.name}${it.healedBy?.let { h -> "(healed:$h)" } ?: ""}" }
            Log.i(TAG, "GUARDIAN_CYCLE trigger=${report.trigger} open=${report.openIncidents} ms=${report.durationMs} $parts")
        }

        /** Idempotent (same request code + FLAG_UPDATE_CURRENT); re-run on every app start. */
        fun schedule(context: Context) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context, REQUEST_CODE, Intent(context, GuardianWorker::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + PERIOD_MS, PERIOD_MS, pi)
        }

        private const val REQUEST_CODE = 0x6A4D
    }
}
