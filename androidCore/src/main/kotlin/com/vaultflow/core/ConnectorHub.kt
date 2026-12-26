package com.vaultflow.core

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.edit
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.sleep.SleepService
import com.vaultflow.shared.sleep.SleepTracker
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.ui.ConnectorRowUi
import com.vaultflow.shared.ui.ConnectorsUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android composition of the §10 connectors (calendar, Health Connect, usage stats, call log) around the shared
 * [ConnectorService]: device-local on/off toggles, calendar ContentObserver (debounced), WorkManager
 * schedules ([ConnectorWorker]), and the content-free Settings → Connectors rows. A new / moved meeting
 * re-plans today (`fixed_event_added`). All state changes go through the shared hub → EventStore.
 */
class ConnectorHub(private val app: VaultFlowApplication, private val scope: CoroutineScope) {
    val calendar = CalendarConnector(app)
    val health = HealthConnectConnector(app)
    val usage = UsageConnector(app)
    val calls = CallLogConnector(app)
    private val all: List<Connector> = listOf(calendar, health, usage, calls)
    private val prefs = app.getSharedPreferences("vaultflow_connectors", Context.MODE_PRIVATE)
    private val service = CompletableDeferred<ConnectorService>()
    private val sleep = CompletableDeferred<SleepTracker>() // sleep from screen-off time (docs/plans/sleep-inactivity.md)
    private var observerJob: Job? = null

    fun start() {
        scope.launch {
            val ready = app.runtime.awaitReady()
            service.complete(
                ConnectorService(
                    ready.database, ready.eventStore, { System.currentTimeMillis() }, all,
                    onFixedEventsChanged = { app.runtime.replanToday(DayPlanService.TRIGGER_FIXED_ADDED) },
                    recordPayments = false, // Money removed (owner decision 2026-12-26)
                ),
            )
            sleep.complete(SleepTracker(SleepService(ready.database, ready.eventStore) { System.currentTimeMillis() }, AndroidSleepSensor(app, usage, health)) { System.currentTimeMillis() })
            ConnectorWorker.schedule(app)
            pull(all.map { it.id })
        }
    }

    fun isEnabled(id: String): Boolean = prefs.getBoolean("enabled_$id", true)

    fun setEnabled(id: String, enabled: Boolean) {
        prefs.edit { putBoolean("enabled_$id", enabled) }
        scope.launch { if (enabled) pull(listOf(id)) else refreshUi() }
    }

    /** Pulls the enabled, permitted connectors among [ids]; returns content-free counts for logs / harness. */
    suspend fun pull(ids: List<String>): Map<String, String> {
        val svc = service.await()
        watchCalendarIfPermitted()
        val out = linkedMapOf<String, String>()
        for (c in all.filter { it.id in ids && isEnabled(it.id) }) {
            val r = runCatching { svc.pull(c) }.getOrNull()
            out[c.id] = if (r == null) "error" else "recorded=${r.recorded.size} fixed_created=${r.fixedCreated} fixed_removed=${r.fixedRemoved}"
            Log.i(TAG, "PULL ${c.id} ${out[c.id]}")
        }
        if (ConnectorIds.USAGE in ids && isEnabled(ConnectorIds.USAGE)) out["sleep"] = runSleep() // app start + hourly worker
        refreshUi()
        app.runtime.refreshStateAwait()
        return out
    }

    /** One automatic sleep pass (idempotent: a night is recorded once). Content-free result for logs / harness. */
    suspend fun runSleep(nowMs: Long = System.currentTimeMillis()): String {
        val r = runCatching { sleep.await().run(nowMs) }.getOrNull() ?: return "error"
        return "recorded=${r.recorded.size} upgraded=${r.upgraded.size} skipped=${r.skipped.values.joinToString("|")}".also { Log.i(TAG, "SLEEP $it") }
    }

    suspend fun refreshUi() {
        val svc = service.await()
        val rows = all.map { c ->
            val st = runCatching { c.status() }.getOrNull()
            val counters = svc.counters(c.id)
            ConnectorRowUi(
                id = c.id,
                name = NAMES[c.id] ?: c.id,
                purpose = c.purpose,
                state = if (!isEnabled(c.id)) "OFF" else (st?.state ?: ConnectorState.UNAVAILABLE).name,
                enabled = isEnabled(c.id),
                lastPullAt = counters.lastPullAt,
                detail = when {
                    counters.lastError != null -> "last error ${counters.lastError}"
                    c.id == ConnectorIds.CALENDAR -> "${counters.fixedCreated} meetings added"
                    else -> "${counters.recorded} records"
                },
            )
        }
        app.runtime.updateUi { it.copy(connectors = ConnectorsUiState(rows)) }
    }

    /** Calendar changed (Google Calendar sync, a new invite): debounced 5 s, then a calendar pull. */
    @Volatile private var calendarWatched = false

    /** Registering a CalendarContract observer without READ_CALENDAR throws SecurityException (crashed the app). */
    private fun watchCalendarIfPermitted() {
        if (calendarWatched || !calendar.hasPermission()) return
        calendarWatched = runCatching {
            app.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, calendarObserver)
        }.isSuccess
    }

    private val calendarObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            observerJob?.cancel()
            observerJob = scope.launch {
                delay(5_000)
                pull(listOf(ConnectorIds.CALENDAR))
            }
        }
    }

    companion object {
        const val TAG = "VF_CONNECTORS"
        val NAMES = mapOf(
            ConnectorIds.CALENDAR to "Calendar",
            ConnectorIds.HEALTH to "Health Connect",
            ConnectorIds.USAGE to "Screen time",
            ConnectorIds.CALL_LOG to "Calls",
        )
    }
}
