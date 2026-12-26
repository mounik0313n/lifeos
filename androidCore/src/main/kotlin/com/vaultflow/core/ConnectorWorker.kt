package com.vaultflow.core

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.vaultflow.shared.connectors.ConnectorIds
import java.util.concurrent.TimeUnit

/**
 * §10 pull schedule: calendar + usage + call log hourly (the calendar also pulls on change via the hub's observer),
 * Health Connect every 6 h (one of the runs lands in the night window). Battery-friendly: no wake locks,
 * WorkManager batches with other jobs; a locked device (no credential storage yet) retries later.
 */
class ConnectorWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as VaultFlowApplication
        if (!app.ensureUnlockedInit()) return Result.retry()
        val ids = inputData.getStringArray(KEY_IDS)?.toList().orEmpty()
        app.connectorHub.pull(ids)
        return Result.success()
    }

    companion object {
        private const val KEY_IDS = "ids"

        fun schedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.enqueueUniquePeriodicWork(
                "vf-connectors-hourly", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ConnectorWorker>(1, TimeUnit.HOURS)
                    .setInputData(workDataOf(KEY_IDS to arrayOf(ConnectorIds.CALENDAR, ConnectorIds.USAGE, ConnectorIds.CALL_LOG)))
                    .build(),
            )
            wm.enqueueUniquePeriodicWork(
                "vf-connectors-health", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ConnectorWorker>(6, TimeUnit.HOURS)
                    .setInputData(workDataOf(KEY_IDS to arrayOf(ConnectorIds.HEALTH)))
                    .build(),
            )
        }
    }
}
