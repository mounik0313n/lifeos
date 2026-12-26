package com.vaultflow.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.vaultflow.shared.guardian.GuardianReport
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * H2 phone Guardian loop (§14) + the 15-min sync trigger (§9), every 15 min even when CORE is not running.
 * Robustness audit 2026-12-26: the old AlarmManager ELAPSED_REALTIME (non-wakeup) alarm never fired while the
 * phone dozed, so there was no Guardian, coach or sync tick overnight. Now two WorkManager periodic jobs
 * (Doze maintenance windows, survives reboot): `vf-guardian-tick` (Guardian cycle + device pull + rules time tick
 * + coach tick, no constraint) and `vf-sync-tick` (LINK sync, only when a network is CONNECTED). Logs ids and
 * lights only.
 */
class GuardianWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as VaultFlowApplication
        return try {
            if (!app.ensureUnlockedInit()) return Result.retry()
            val c = app.awaitComposition()
            if (inputData.getString(KEY_MODE) == MODE_SYNC) {
                if (!c.safeMode) {
                    val rep = withTimeoutOrNull(SYNC_BUDGET_MS) { c.sync.syncNow("interval") }
                    Log.i(SYNC_TAG, "SYNC_WORKER ok=${rep?.ok} sessions=${rep?.sessions?.size ?: 0} timeout=${rep == null}")
                }
            } else {
                logReport(c.periodic("worker"))
            }
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "GUARDIAN_CYCLE=FAIL mode=${inputData.getString(KEY_MODE)} reason=${e::class.simpleName}")
            Result.success() // the next period retries; never a tight retry loop
        }
    }

    companion object {
        const val TAG = "VF_GUARDIAN"
        private const val SYNC_TAG = "VF_SYNC"
        private const val SYNC_BUDGET_MS = 40_000L
        private const val KEY_MODE = "mode"
        private const val MODE_GUARDIAN = "guardian"
        private const val MODE_SYNC = "sync"
        private const val WORK_GUARDIAN = "vf-guardian-tick"
        private const val WORK_SYNC = "vf-sync-tick"
        private const val LEGACY_REQUEST_CODE = 0x6A4D

        fun logReport(report: GuardianReport) {
            val parts = report.components.joinToString(" ") { "${it.id.name}=${it.light.name}${it.healedBy?.let { h -> "(healed:$h)" } ?: ""}" }
            Log.i(TAG, "GUARDIAN_CYCLE trigger=${report.trigger} open=${report.openIncidents} ms=${report.durationMs} $parts")
        }

        /** Idempotent (unique names + KEEP: an already-scheduled period is never reset); re-run on every app start. */
        fun schedule(context: Context) {
            cancelLegacyAlarm(context)
            val wm = WorkManager.getInstance(context)
            wm.enqueueUniquePeriodicWork(
                WORK_GUARDIAN, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<GuardianWorker>(15, TimeUnit.MINUTES)
                    .setInputData(workDataOf(KEY_MODE to MODE_GUARDIAN))
                    .build(),
            )
            wm.enqueueUniquePeriodicWork(
                WORK_SYNC, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<GuardianWorker>(15, TimeUnit.MINUTES)
                    .setInputData(workDataOf(KEY_MODE to MODE_SYNC))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
            Log.i(TAG, "GUARDIAN_SCHEDULE=workmanager period_min=15")
        }

        /** Installs from before 2026-12-26 hold an inexact AlarmManager repeat aimed at this class: drop it. */
        private fun cancelLegacyAlarm(context: Context) {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context, LEGACY_REQUEST_CODE, Intent(context, GuardianWorker::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            ) ?: return
            runCatching { am.cancel(pi); pi.cancel() }
        }
    }
}
