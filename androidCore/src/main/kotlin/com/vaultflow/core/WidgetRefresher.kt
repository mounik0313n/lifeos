package com.vaultflow.core

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * Keeps placed widgets in step with the event log (ARCHITECTURE §18): re-renders when the widget snapshot key
 * changes after a UI-state change, after any appended event (event count, checked every minute: covers Life-screen
 * logs and sync arrivals that do not touch the UI state), and every 5 minutes for countdowns while the process is
 * alive. The launcher adds a 30-minute update (`updatePeriodMillis`). No work at all when no widget is placed.
 */
object WidgetRefresher {
    private const val POLL_MS = 60_000L
    private const val FORCE_EVERY = 5 // polls → a 5-minute forced re-render

    @Volatile private var lastKey: String? = null

    private fun widgets(): List<GlanceAppWidget> =
        listOf(NextActionWidget(), DayRingWidget(), AgendaWidget(), DayOverviewWidget(), TrackerWidget(), HabitsWidget())

    fun start(app: VaultFlowApplication, scope: CoroutineScope) {
        scope.launch {
            app.runtime.uiState.filter { it.dbReady }.collectLatest {
                delay(1_500L) // coalesce bursts of UI-state emissions
                refreshIfChanged(app)
            }
        }
        scope.launch {
            var lastCount = -1L
            var polls = 0
            while (true) {
                delay(POLL_MS)
                if (!anyPlaced(app)) continue
                polls++
                val count = runCatching { app.runtime.awaitReady().database.nightQueries.countEvents().executeAsOne() }.getOrDefault(lastCount)
                when {
                    polls % FORCE_EVERY == 0 -> refreshAll(app)
                    count != lastCount -> refreshIfChanged(app)
                }
                lastCount = count
            }
        }
    }

    private suspend fun refreshIfChanged(context: Context) {
        if (!anyPlaced(context)) return
        val key = loadSnapshot(context)?.key ?: return
        if (key != lastKey) refreshAll(context)
    }

    private suspend fun anyPlaced(context: Context): Boolean {
        val mgr = GlanceAppWidgetManager(context)
        return widgets().any { mgr.getGlanceIds(it::class.java).isNotEmpty() }
    }

    suspend fun refreshAll(context: Context) {
        val mgr = GlanceAppWidgetManager(context)
        lastKey = loadSnapshot(context)?.key
        for (w in widgets()) if (mgr.getGlanceIds(w::class.java).isNotEmpty()) w.updateAll(context)
    }
}
