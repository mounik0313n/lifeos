package com.vaultflow.core

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation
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
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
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
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.vaultflow.shared.ui.theme.VfPalette
import com.vaultflow.shared.ui.widget.AgendaRow
import com.vaultflow.shared.ui.widget.WidgetSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Home-screen widgets (the app's SOLID dark theme: flat surface, one violet accent). They render
// WidgetSnapshot (pure mapping in shared/) and route every action to the runtime / ReminderEngine,
// which append events. Colours come from the shared VfPalette.Dark so widgets match the app.

private val TEXT = ColorProvider(VfPalette.Dark.text)
private val MUTED = ColorProvider(VfPalette.Dark.textMuted)
private val ACCENT = ColorProvider(VfPalette.Dark.accent)
private val DANGER = ColorProvider(VfPalette.Dark.danger)
internal val ON_ACCENT = ColorProvider(VfPalette.Dark.onAccent)
private val ITEM_ID = ActionParameters.Key<String>("item_id")

/** Loads the snapshot for a widget render; null while the device is locked (credential storage). */
internal suspend fun loadSnapshot(context: Context): WidgetSnapshot? {
    val app = context.applicationContext as VaultFlowApplication
    if (!app.ensureUnlockedInit()) return null
    val state = withTimeoutOrNull(4_000L) { app.runtime.uiState.first { it.dbReady } } ?: return null
    return WidgetSnapshot.from(state, System.currentTimeMillis())
}

@Composable
private fun Shell(onOpen: Boolean = true, content: @Composable () -> Unit) {
    Box(
        GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.widget_bg)).padding(14.dp)
            .then(if (onOpen) GlanceModifier.clickable(actionRunCallback<OpenAppAction>()) else GlanceModifier),
    ) { content() }
}

@Composable
private fun Overline(text: String) {
    Text(text, style = TextStyle(color = ACCENT, fontSize = 11.sp, fontWeight = FontWeight.Medium))
}

@Composable
private fun Pill(label: String, primary: Boolean, modifier: GlanceModifier) {
    Box(
        modifier.background(ImageProvider(if (primary) R.drawable.widget_btn else R.drawable.widget_btn_ghost))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = TextStyle(color = if (primary) ON_ACCENT else TEXT, fontSize = 13.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun Locked() {
    Text("Unlock to see your day", style = TextStyle(color = MUTED, fontSize = 13.sp))
}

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
                            next.dueLabel?.let {
                                Text(it, style = TextStyle(color = if (next.overdue) DANGER else MUTED, fontSize = 13.sp))
                            }
                            Spacer(GlanceModifier.defaultWeight())
                            Row(GlanceModifier.fillMaxWidth()) {
                                Pill("Done", true, GlanceModifier.clickable(actionRunCallback<DoneAction>(actionParametersOf(ITEM_ID to next.id))))
                                if (next.hasReminder) {
                                    Spacer(GlanceModifier.width(8.dp))
                                    Pill("Snooze 10m", false, GlanceModifier.clickable(actionRunCallback<SnoozeAction>(actionParametersOf(ITEM_ID to next.id))))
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
        val density = context.resources.displayMetrics.density
        val ring = ringBitmap(snap?.progress ?: 0f, (72 * density).toInt())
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
private fun AgendaLine(row: AgendaRow) {
    Row(GlanceModifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(row.time, style = TextStyle(color = if (row.isNow) ACCENT else MUTED, fontSize = 13.sp, fontWeight = FontWeight.Medium), modifier = GlanceModifier.width(52.dp))
        Text(row.title, maxLines = 1, style = TextStyle(color = TEXT, fontSize = 14.sp))
    }
}

internal fun freeLabel(min: Int): String = when {
    min <= 0 -> "No free time left"
    min < 60 -> "${min}m free today"
    else -> "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m free today"
}

/** Progress ring as a bitmap (Glance has no arc primitive): border-grey track + solid accent arc. */
internal fun ringBitmap(progress: Float, sizePx: Int): Bitmap {
    val size = sizePx.coerceAtLeast(8)
    val bmp = createBitmap(size, size)
    val canvas = Canvas(bmp)
    val stroke = size * 0.1f
    val rect = RectF(stroke, stroke, size - stroke, size - stroke)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND }
    paint.color = VfPalette.Dark.borderStrong.toArgb()
    canvas.drawArc(rect, 0f, 360f, false, paint)
    val sweep = 360f * progress.coerceIn(0f, 1f)
    if (sweep > 0f) {
        paint.color = VfPalette.Dark.accent.toArgb()
        canvas.withRotation(-90f, size / 2f, size / 2f) { drawArc(rect, 0f, sweep, false, paint) }
    }
    return bmp
}

/** Done on the widget → runtime.setTaskDone (TaskDone event; re-plans if a block is freed). */
class DoneAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val itemId = parameters[ITEM_ID] ?: return
        val app = context.applicationContext as VaultFlowApplication
        if (!app.ensureUnlockedInit()) return
        app.runtime.awaitReady()
        app.runtime.setTaskDone(itemId, true)
        WidgetRefresher.refreshAll(context)
    }
}

/** Snooze 10m → ReminderEngine.snooze10m on the item's latest active reminder (ReminderScheduled event). */
class SnoozeAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val itemId = parameters[ITEM_ID] ?: return
        val app = context.applicationContext as VaultFlowApplication
        if (!app.ensureUnlockedInit()) return
        val ready = app.runtime.awaitReady()
        val reminderId = ready.database.vaultFlowQueries.selectActiveReminders().executeAsList()
            .filter { it.item_id == itemId }
            .maxByOrNull { it.fire_at }?.id ?: return
        app.awaitReminderEngine().snooze10m(reminderId, System.currentTimeMillis())
        WidgetRefresher.refreshAll(context)
    }
}

class OpenAppAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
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

/**
 * Keeps placed widgets in step with the projection: re-renders when the widget-relevant part of the
 * UI state changes (snapshot key), plus a 5-minute tick for countdowns while the process is alive.
 * No work at all when no widget is placed.
 */
object WidgetRefresher {
    private const val TICK_MS = 5 * 60_000L

    fun start(app: VaultFlowApplication, scope: CoroutineScope) {
        scope.launch {
            app.runtime.uiState
                .filter { it.dbReady }
                .map { WidgetSnapshot.from(it, System.currentTimeMillis()).key }
                .distinctUntilChangedBy { it }
                .collect { refreshAll(app) }
        }
        scope.launch {
            while (true) {
                delay(TICK_MS)
                refreshAll(app)
            }
        }
    }

    suspend fun refreshAll(context: Context) {
        val mgr = GlanceAppWidgetManager(context)
        if (mgr.getGlanceIds(NextActionWidget::class.java).isNotEmpty()) NextActionWidget().updateAll(context)
        if (mgr.getGlanceIds(DayRingWidget::class.java).isNotEmpty()) DayRingWidget().updateAll(context)
        if (mgr.getGlanceIds(AgendaWidget::class.java).isNotEmpty()) AgendaWidget().updateAll(context)
    }
}
