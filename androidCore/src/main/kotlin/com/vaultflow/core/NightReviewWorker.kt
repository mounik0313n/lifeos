package com.vaultflow.core

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Owner decision (2026-12-26): the phone's overnight day review runs on its own. A unique periodic job
 * (`vf-night-review`, every 30 min, Doze maintenance windows, survives reboot) calls
 * `VaultFlowRuntime.nightReviewTick()`: inside 23:30–05:00 it reviews tonight's day and drafts tomorrow; after
 * 04:00 it is the catch-up for an unreviewed yesterday. Never twice per day (a stored review is reused; one draft per
 * day). Goodnight and the app-start catch-up are unchanged. Logs outcome only.
 */
class NightReviewWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as VaultFlowApplication
        return try {
            if (!app.ensureUnlockedInit()) return Result.retry()
            val c = app.awaitComposition()
            if (!c.safeMode) Log.i(TAG, "NIGHT_REVIEW_TICK reviewed=${c.runtime.nightReviewTick()}")
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "NIGHT_REVIEW_TICK=FAIL reason=${e::class.simpleName}")
            Result.success() // the next period retries
        }
    }

    companion object {
        private const val TAG = "VF_NIGHT"
        private const val WORK = "vf-night-review"

        /** Idempotent (unique name + KEEP); re-run on every app start. */
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<NightReviewWorker>(30, TimeUnit.MINUTES).build(),
            )
            Log.i(TAG, "NIGHT_REVIEW_SCHEDULE=workmanager period_min=30")
        }
    }
}
