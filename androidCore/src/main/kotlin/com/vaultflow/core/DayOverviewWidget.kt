package com.vaultflow.core

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.vaultflow.shared.ui.widget.WidgetSnapshot

/**
 * Day overview (4×2, resizable to 4×4): date, current / next block ("Free until 14:00"), tasks done/total with a ring,
 * then quiet tiles: meds (next dose time), water, steps (Health Connect), screen time vs limit; tall adds energy,
 * focus and the agenda. Tap anywhere → the app on Now.
 */
class DayOverviewWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(COMPACT, TALL))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snap = loadSnapshot(context)
        val ring = ringBitmap(context, snap?.progress ?: 0f, RING_DP)
        provideContent {
            Shell {
                if (snap == null) Locked() else Overview(snap, ImageProvider(ring), tall = LocalSize.current.height >= TALL.height)
            }
        }
    }

    private companion object {
        val COMPACT = DpSize(250.dp, 110.dp)
        val TALL = DpSize(250.dp, 220.dp)
        const val RING_DP = 52
    }
}

@Composable
private fun Overview(s: WidgetSnapshot, ring: ImageProvider, tall: Boolean) {
    Column(GlanceModifier.fillMaxSize()) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight()) {
                Text(s.dateLabel, style = TextStyle(color = MUTED, fontSize = 12.sp))
                Text(s.headline, maxLines = 1, style = TextStyle(color = TEXT, fontSize = 17.sp, fontWeight = FontWeight.Medium))
                Text(listOfNotNull(s.headlineDetail, "${s.doneToday}/${s.totalToday} done").joinToString(" · "), maxLines = 1,
                    style = TextStyle(color = MUTED, fontSize = 12.sp))
            }
            Box(GlanceModifier.size(52.dp), contentAlignment = Alignment.Center) {
                Image(ring, contentDescription = "${s.doneToday} of ${s.totalToday} done today")
                Text("${s.doneToday}", style = TextStyle(color = TEXT, fontSize = 14.sp, fontWeight = FontWeight.Bold))
            }
        }
        Spacer(if (tall) GlanceModifier.height(10.dp) else GlanceModifier.defaultWeight())
        Row(GlanceModifier.fillMaxWidth()) {
            Tile("Meds", s.meds?.label ?: "–", GlanceModifier.defaultWeight(), on = s.meds?.dueMedId != null, alert = s.meds?.late == true)
            Gap()
            Tile("Water", s.water?.label ?: "–", GlanceModifier.defaultWeight())
            Gap()
            Tile("Steps", stepsLabel(s.steps), GlanceModifier.defaultWeight())
            Gap()
            Tile(s.screen?.limitLabel ?: "Screen", s.screen?.label ?: "–", GlanceModifier.defaultWeight(), alert = s.screen?.over == true)
        }
        if (tall) {
            Spacer(GlanceModifier.height(6.dp))
            Row(GlanceModifier.fillMaxWidth()) {
                Tile("Energy", s.energy?.let { "$it/5" } ?: "–", GlanceModifier.defaultWeight())
                Gap()
                Tile("Focus", s.focusMin?.let { WidgetSnapshot.hm(it) } ?: "–", GlanceModifier.defaultWeight())
                Gap()
                Tile("Free", freeLabel(s.freeMinutesLeft).removeSuffix(" free today"), GlanceModifier.defaultWeight())
            }
            Spacer(GlanceModifier.height(8.dp))
            for (row in s.agenda.take(3)) AgendaLine(row)
        }
    }
}

@Composable
private fun Gap() = Spacer(GlanceModifier.width(6.dp))

class DayOverviewWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DayOverviewWidget()
}
