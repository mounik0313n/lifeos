package com.vaultflow.core

import android.content.Context
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.width
import com.vaultflow.shared.ui.widget.HabitChip

/**
 * Habits / streaks (4×1): up to three habits with today's check state and streak. Tap an unchecked habit due
 * today → a real habit check-in (runtime.setHabitDoneToday, the Goals path); a checked one opens the app (Undo there).
 */
class HabitsWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        provideContent {
            Shell(padding = 10, onClick = null) {
                Column(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    when {
                        snap == null -> Locked()
                        snap.habits.isEmpty() -> Row(GlanceModifier.fillMaxWidth()) {
                            Tile("Habits", "Add one in Goals", GlanceModifier.defaultWeight(), onClick = actionRunCallback<OpenAppAction>())
                        }
                        else -> Row(GlanceModifier.fillMaxWidth()) {
                            snap.habits.forEachIndexed { i, h ->
                                if (i > 0) Spacer(GlanceModifier.width(6.dp))
                                Tile(h.title, habitValue(h), GlanceModifier.defaultWeight(), on = h.done, onClick = habitTap(h))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** "Done · 5d" / "Check in · 2d" / "Not today". */
private fun habitValue(h: HabitChip): String {
    val streak = if (h.streak > 0) " · ${h.streak}d" else ""
    return when {
        h.done -> "Done$streak"
        h.today -> "Check in$streak"
        else -> "Not today$streak"
    }
}

private fun habitTap(h: HabitChip) =
    if (h.today && !h.done) actionRunCallback<HabitCheckAction>(actionParametersOf(WidgetKeys.HABIT_ID to h.id)) else actionRunCallback<OpenAppAction>()

class HabitsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = HabitsWidget()
}
