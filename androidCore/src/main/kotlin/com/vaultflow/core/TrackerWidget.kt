package com.vaultflow.core

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.vaultflow.shared.ui.widget.WidgetSnapshot

/**
 * Tracker (2×2, or 4×1 when resized flat): one-tap "+1 water", "Med taken" (the due dose), today's top habit and
 * energy 1–5. Each tap is a real event through LifeService / the runtime (WidgetActions); Undo stays in the app.
 */
class TrackerWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(ROW, SQUARE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        provideContent {
            Shell(padding = 10, onClick = null) {
                when {
                    snap == null -> Locked()
                    LocalSize.current.height < SQUARE.height -> Column(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        Row(GlanceModifier.fillMaxWidth()) { Buttons(snap); Gap(); Energy(snap.energy, GlanceModifier.defaultWeight(), label = false) }
                    }
                    else -> Column(GlanceModifier.fillMaxSize()) {
                        Row(GlanceModifier.fillMaxWidth()) { Buttons(snap, habit = false) }
                        Spacer(GlanceModifier.height(6.dp))
                        Row(GlanceModifier.fillMaxWidth()) { HabitButton(snap, GlanceModifier.defaultWeight()) }
                        Spacer(GlanceModifier.defaultWeight())
                        Energy(snap.energy, GlanceModifier.fillMaxWidth())
                    }
                }
            }
        }
    }

    private companion object {
        val ROW = DpSize(250.dp, 40.dp)
        val SQUARE = DpSize(110.dp, 110.dp)
    }
}

@Composable
private fun androidx.glance.layout.RowScope.Buttons(s: WidgetSnapshot, habit: Boolean = true) {
    Tile("+1 water", s.water?.label ?: "–", GlanceModifier.defaultWeight(), onClick = actionRunCallback<WaterAction>())
    Gap()
    val m = s.meds
    val medId = m?.dueMedId
    val slotAt = m?.dueSlotAt
    val due = medId != null && slotAt != null
    Tile(
        if (due) "Med taken" else "Meds", m?.label ?: "None", GlanceModifier.defaultWeight(), on = due, alert = m?.late == true,
        onClick = if (medId != null && slotAt != null) actionRunCallback<MedTakenAction>(actionParametersOf(WidgetKeys.MED_ID to medId, WidgetKeys.SLOT_AT to slotAt))
        else actionRunCallback<OpenAppAction>(),
    )
    if (habit) {
        Gap()
        HabitButton(s, GlanceModifier.defaultWeight())
    }
}

@Composable
private fun HabitButton(s: WidgetSnapshot, modifier: GlanceModifier) {
    val h = s.topHabit
    if (h != null) {
        Tile(h.title, "Check in", modifier, onClick = actionRunCallback<HabitCheckAction>(actionParametersOf(WidgetKeys.HABIT_ID to h.id)))
    } else {
        Tile("Habits", if (s.habits.any { it.today }) "All done" else "None today", modifier, on = s.habits.any { it.today }, onClick = actionRunCallback<OpenAppAction>())
    }
}

/** Energy 1–5: five small targets; the latest check-in is the accent one. */
@Composable
private fun Energy(current: Int?, modifier: GlanceModifier, label: Boolean = true) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (label) {
            Text("Energy", style = TextStyle(color = MUTED, fontSize = 11.sp))
            Spacer(GlanceModifier.width(6.dp))
        }
        for (v in 1..5) {
            Box(
                GlanceModifier.defaultWeight().background(ImageProvider(if (v == current) R.drawable.widget_tile_on else R.drawable.widget_tile))
                    .padding(vertical = 6.dp).clickable(actionRunCallback<EnergyAction>(actionParametersOf(WidgetKeys.VALUE to v))),
                contentAlignment = Alignment.Center,
            ) { Text("$v", style = TextStyle(color = if (v == current) ACCENT else TEXT, fontSize = 13.sp, fontWeight = FontWeight.Medium)) }
            if (v < 5) Spacer(GlanceModifier.width(3.dp))
        }
    }
}

@Composable
private fun Gap() = Spacer(GlanceModifier.width(6.dp))

class TrackerWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = TrackerWidget()
}
