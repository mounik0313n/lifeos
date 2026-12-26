package com.vaultflow.core

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.sleep.SleepSession
import java.time.Instant

/**
 * §10 Health Connect connector: DAILY AGGREGATES ONLY (steps, sleep minutes, resting HR, exercise minutes)
 * for the last [DAYS] IST days, via the system Health Connect IPC (no network). Raw records, heart-rate
 * series, locations and notes are never read. Only metrics whose permission is granted are aggregated.
 * Day semantics: steps / HR / exercise on IST day D; sleep = sessions in [D−1 12:00, D 12:00) IST ("last night").
 */
class HealthConnectConnector(private val context: Context) : Connector {
    override val id = ConnectorIds.HEALTH
    override val permissions = PERMISSIONS.toList()
    override val purpose = "Daily steps, sleep and resting heart rate (numbers only) for your energy plan"
    override val retentionMs = HealthDailyReader.RETENTION_MS

    fun available(): Boolean = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    suspend fun granted(): Set<String> =
        if (!available()) emptySet() else HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()

    override suspend fun status(): ConnectorStatus = when {
        !available() -> ConnectorStatus(ConnectorState.UNAVAILABLE, "Health Connect not installed")
        granted().intersect(PERMISSIONS).isEmpty() -> ConnectorStatus(ConnectorState.NEEDS_PERMISSION, "health")
        else -> ConnectorStatus(ConnectorState.READY)
    }

    override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> {
        if (!available()) return emptyList()
        val client = HealthConnectClient.getOrCreate(context)
        val g = granted()
        return HealthDailyReader.pullWindows(nowMs, DAYS).mapNotNull { (day, dayStart, nextDayStart) ->
            val dayEnd = minOf(nextDayStart, nowMs)
            val sleepFrom = dayStart - 12 * HOUR_MS
            val sleepTo = minOf(dayStart + 12 * HOUR_MS, nowMs)
            val dayMetrics = buildSet<AggregateMetric<*>> {
                if (READ_STEPS in g) add(StepsRecord.COUNT_TOTAL)
                if (READ_RESTING_HR in g) add(RestingHeartRateRecord.BPM_AVG)
                if (READ_EXERCISE in g) add(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)
            }
            val dayAgg = if (dayMetrics.isEmpty() || dayEnd <= dayStart) null else client.aggregate(AggregateRequest(dayMetrics, range(dayStart, dayEnd)))
            val sleepAgg = if (READ_SLEEP !in g || sleepTo <= sleepFrom) null else
                client.aggregate(AggregateRequest(setOf(SleepSessionRecord.SLEEP_DURATION_TOTAL), range(sleepFrom, sleepTo)))
            val steps = dayAgg?.get(StepsRecord.COUNT_TOTAL)
            val hr = dayAgg?.get(RestingHeartRateRecord.BPM_AVG)
            val active = dayAgg?.get(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)?.toMinutes()
            val sleep = sleepAgg?.get(SleepSessionRecord.SLEEP_DURATION_TOTAL)?.toMinutes()
            if (steps == null && hr == null && active == null && sleep == null) null
            else DeviceSignals.healthDaily(day, steps, sleep, hr, nowMs, active)
        }
    }

    /** Sleep sessions (start / end only; no stages, notes or titles) overlapping [fromMs, toMs], for the sleep card. */
    suspend fun sleepSessions(fromMs: Long, toMs: Long): List<SleepSession> {
        if (!available() || READ_SLEEP !in granted()) return emptyList()
        val res = HealthConnectClient.getOrCreate(context).readRecords(ReadRecordsRequest(SleepSessionRecord::class, range(fromMs, toMs)))
        return res.records.map { SleepSession(it.startTime.toEpochMilli(), it.endTime.toEpochMilli()) }
    }

    private fun range(fromMs: Long, toMs: Long) = TimeRangeFilter.between(Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs))

    companion object {
        const val DAYS = 7
        private const val HOUR_MS = 3_600_000L
        val READ_STEPS = HealthPermission.getReadPermission(StepsRecord::class)
        val READ_SLEEP = HealthPermission.getReadPermission(SleepSessionRecord::class)
        val READ_RESTING_HR = HealthPermission.getReadPermission(RestingHeartRateRecord::class)
        val READ_EXERCISE = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
        val PERMISSIONS: Set<String> = setOf(READ_STEPS, READ_SLEEP, READ_RESTING_HR, READ_EXERCISE)
    }
}
