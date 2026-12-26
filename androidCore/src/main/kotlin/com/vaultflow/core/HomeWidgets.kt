package com.vaultflow.core

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.vaultflow.shared.ui.widget.AgendaRow

/** 4×2: next action, due countdown, Done (+ Snooze 10m when it has a reminder due). */
class NextActionWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        provideContent {
            Shell {
                Column(GlanceModifier.fillMaxSize()) {
                    Overline("NEXT ACTION")
                    Spacer(GlanceModifier.height(6.dp))
                    val next = snap?.next
                    when {
                        snap == null -> Locked()
                        next == null -> Text("You're clear for now", style = TextStyle(color = TEXT, fontSize = 17.sp, fontWeight = FontWeight.Medium))
                        else -> {
                            Text(next.title, maxLines = 2, style = TextStyle(color = TEXT, fontSize = 17.sp, fontWeight = FontWeight.Medium))
                            next.dueLabel?.let { Text(it, style = TextStyle(color = if (next.overdue) DANGER else MUTED, fontSize = 13.sp)) }
                            Spacer(GlanceModifier.defaultWeight())
                            Row(GlanceModifier.fillMaxWidth()) {
                                Pill("Done", true, GlanceModifier.clickable(actionRunCallback<DoneAction>(actionParametersOf(WidgetKeys.ITEM_ID to next.id))))
                                if (next.hasReminder) {
                                    Spacer(GlanceModifier.width(8.dp))
                                    Pill("Snooze 10m", false, GlanceModifier.clickable(actionRunCallback<SnoozeAction>(actionParametersOf(WidgetKeys.ITEM_ID to next.id))))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 3×2: done/total ring, next block, free time left today. */
class DayRingWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        val ring = ringBitmap(context, snap?.progress ?: 0f, 72)
        provideContent {
            Shell {
                Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                    Box(GlanceModifier.size(72.dp), contentAlignment = Alignment.Center) {
                        Image(ImageProvider(ring), contentDescription = snap?.let { "${it.doneToday} of ${it.totalToday} done today" } ?: "Today progress")
                        Text(snap?.let { "${it.doneToday}/${it.totalToday}" } ?: "–", style = TextStyle(color = TEXT, fontSize = 15.sp, fontWeight = FontWeight.Bold))
                    }
                    Spacer(GlanceModifier.width(12.dp))
                    Column(GlanceModifier.defaultWeight()) {
                        Overline("TODAY")
                        if (snap == null) {
                            Locked()
                        } else {
                            val nb = snap.nextBlock
                            Text(nb?.let { (if (it.isNow) "Now · " else it.time + " · ") + it.title } ?: "No blocks left", maxLines = 2,
                                style = TextStyle(color = TEXT, fontSize = 14.sp, fontWeight = FontWeight.Medium))
                            Text(freeLabel(snap.freeMinutesLeft), style = TextStyle(color = MUTED, fontSize = 12.sp))
                        }
                    }
                }
            }
        }
    }
}

/** 4×2: next four plan blocks / timed tasks; tap opens the app. */
class AgendaWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        provideContent {
            Shell {
                Column(GlanceModifier.fillMaxSize()) {
                    Overline("AGENDA")
                    Spacer(GlanceModifier.height(6.dp))
                    when {
                        snap == null -> Locked()
                        snap.agenda.isEmpty() -> Text("Nothing timed for the rest of today", style = TextStyle(color = MUTED, fontSize = 13.sp))
                        else -> for (row in snap.agenda) AgendaLine(row)
                    }
                }
            }
        }
    }
}

@Composable
internal fun AgendaLine(row: AgendaRow) {
    Row(GlanceModifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(row.time, style = TextStyle(color = if (row.isNow) ACCENT else MUTED, fontSize = 13.sp, fontWeight = FontWeight.Medium), modifier = GlanceModifier.width(52.dp))
        Text(row.title, maxLines = 1, style = TextStyle(color = TEXT, fontSize = 14.sp))
    }
}

/** Tap on a widget surface → the app on Now (explicit internal component, one boolean extra, no data). */
class OpenAppAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_NOW, true)
        context.startActivity(intent)
    }
}

class NextActionWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NextActionWidget()
}

class DayRingWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DayRingWidget()
}

class AgendaWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = AgendaWidget()
}
