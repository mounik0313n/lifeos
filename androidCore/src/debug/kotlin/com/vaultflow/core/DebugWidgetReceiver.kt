package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.glance.appwidget.GlanceAppWidgetManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug-only (DUMP-protected) widget render check for `scripts/phone-test.ps1 -Smoke`: builds the same
 * WidgetSnapshot every widget renders and logs which fields are present plus how many widgets are placed.
 * Field NAMES and counts only; never titles, times or values.
 */
class DebugWidgetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SNAPSHOT) return
        val app = context.applicationContext as VaultFlowApplication
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) { Log.w(TAG, "WIDGET_SNAPSHOT ok=false reason=locked"); return@launch }
                val s = runCatching { loadSnapshot(app) }.getOrNull()
                if (s == null) { Log.w(TAG, "WIDGET_SNAPSHOT ok=false reason=not_ready"); return@launch }
                val fields = listOfNotNull(
                    "date".takeIf { s.dateLabel.isNotEmpty() }, "headline".takeIf { s.headline.isNotEmpty() },
                    "next".takeIf { s.next != null }, "meds".takeIf { s.meds != null }, "water".takeIf { s.water != null },
                    "steps".takeIf { s.steps != null }, "screen".takeIf { s.screen != null }, "focus".takeIf { s.focusMin != null },
                    "habits".takeIf { s.habits.isNotEmpty() }, "energy".takeIf { s.energy != null },
                )
                val mgr = GlanceAppWidgetManager(app)
                val placed = listOf(NextActionWidget::class.java, DayRingWidget::class.java, AgendaWidget::class.java,
                    DayOverviewWidget::class.java, TrackerWidget::class.java, HabitsWidget::class.java, CaptureWidget::class.java)
                    .sumOf { mgr.getGlanceIds(it).size }
                Log.i(TAG, "WIDGET_SNAPSHOT ok=true fields=${fields.joinToString(",")} tasks=${s.totalToday} habits=${s.habits.size} placed=$placed")
                WidgetRefresher.refreshAll(app)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val TAG = "VF_DEBUG"
        const val ACTION_SNAPSHOT = "com.vaultflow.core.debug.WIDGET_SNAPSHOT"
    }
}
