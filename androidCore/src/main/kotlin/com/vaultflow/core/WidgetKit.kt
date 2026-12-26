package com.vaultflow.core

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation
import androidx.glance.GlanceModifier
import androidx.glance.ImageProvider
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.vaultflow.shared.life.WidgetLifeReader
import com.vaultflow.shared.ui.theme.VfPalette
import com.vaultflow.shared.ui.widget.WidgetSnapshot
import com.vaultflow.shared.ui.widget.WidgetSnapshotBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Widget kit: the app's solid theme (one violet accent + shades, flat surface, 16 dp corners), day/night from the
// shared VfPalette (drawables in drawable/ + drawable-night/). Every widget renders a WidgetSnapshot (one pure builder
// in shared/) and routes every tap to the runtime / LifeService / ReminderEngine (events only).

internal val TEXT = ColorProvider(day = VfPalette.Light.text, night = VfPalette.Dark.text)
internal val MUTED = ColorProvider(day = VfPalette.Light.textMuted, night = VfPalette.Dark.textMuted)
internal val ACCENT = ColorProvider(day = VfPalette.Light.accent, night = VfPalette.Dark.accent)
internal val DANGER = ColorProvider(day = VfPalette.Light.danger, night = VfPalette.Dark.danger)
internal val ON_ACCENT = ColorProvider(day = VfPalette.Light.onAccent, night = VfPalette.Dark.onAccent)

/** Snapshot for a widget render: tasks/plan from the UI projection + life read models; null while locked / not ready. */
internal suspend fun loadSnapshot(context: Context): WidgetSnapshot? {
    val app = context.applicationContext as VaultFlowApplication
    if (!app.ensureUnlockedInit()) return null
    val state = withTimeoutOrNull(4_000L) { app.runtime.uiState.first { it.dbReady } } ?: return null
    val now = System.currentTimeMillis()
    val hub = withTimeoutOrNull(4_000L) { runCatching { app.awaitComposition() }.getOrNull()?.life }
    val life = hub?.let { withContext(Dispatchers.IO) { runCatching { WidgetLifeReader.read(it, now) }.getOrNull() } }
    return WidgetSnapshotBuilder.build(state, life, now)
}

/** The widget surface; the whole tile opens the app on Now unless [onClick] is given (null = not clickable). */
@Composable
internal fun Shell(padding: Int = 14, onClick: Action? = actionRunCallback<OpenAppAction>(), content: @Composable () -> Unit) {
    Box(
        GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.widget_bg)).padding(padding.dp)
            .then(if (onClick != null) GlanceModifier.clickable(onClick) else GlanceModifier),
    ) { content() }
}

@Composable
internal fun Overline(text: String) {
    Text(text, style = TextStyle(color = ACCENT, fontSize = 11.sp, fontWeight = FontWeight.Medium))
}

@Composable
internal fun Pill(label: String, primary: Boolean, modifier: GlanceModifier) {
    Box(
        modifier.background(ImageProvider(if (primary) R.drawable.widget_btn else R.drawable.widget_btn_ghost))
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = TextStyle(color = if (primary) ON_ACCENT else TEXT, fontSize = 13.sp, fontWeight = FontWeight.Bold))
    }
}

/** A quiet tile: small muted label over a value; [on] = accent tile (due / done / chosen). */
@Composable
internal fun Tile(label: String, value: String, modifier: GlanceModifier, on: Boolean = false, alert: Boolean = false, onClick: Action? = null) {
    Column(
        modifier.background(ImageProvider(if (on) R.drawable.widget_tile_on else R.drawable.widget_tile)).padding(horizontal = 10.dp, vertical = 7.dp)
            .then(if (onClick != null) GlanceModifier.clickable(onClick) else GlanceModifier),
    ) {
        Text(label, maxLines = 1, style = TextStyle(color = MUTED, fontSize = 11.sp))
        Text(value, maxLines = 1, style = TextStyle(color = if (alert) DANGER else TEXT, fontSize = 14.sp, fontWeight = FontWeight.Medium))
    }
}

@Composable
internal fun Locked() {
    Text("Unlock to see your day", style = TextStyle(color = MUTED, fontSize = 13.sp))
}

internal fun freeLabel(min: Int): String = when {
    min <= 0 -> "No free time left"
    min < 60 -> "${min}m free today"
    else -> "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m free today"
}

/** "4.2k" / "830" / "–". */
internal fun stepsLabel(steps: Int?): String = when {
    steps == null -> "–"
    steps >= 1000 -> "${steps / 1000}.${(steps % 1000) / 100}k"
    else -> steps.toString()
}

/** Progress ring as a bitmap (Glance has no arc primitive): neutral track + solid accent arc, day/night aware. */
internal fun ringBitmap(context: Context, progress: Float, sizeDp: Int): Bitmap {
    val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val palette = if (night) VfPalette.Dark else VfPalette.Light
    val size = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(8)
    val bmp = createBitmap(size, size)
    val canvas = Canvas(bmp)
    val stroke = size * 0.1f
    val rect = RectF(stroke, stroke, size - stroke, size - stroke)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND }
    paint.color = palette.borderStrong.toArgb()
    canvas.drawArc(rect, 0f, 360f, false, paint)
    val sweep = 360f * progress.coerceIn(0f, 1f)
    if (sweep > 0f) {
        paint.color = palette.accent.toArgb()
        canvas.withRotation(-90f, size / 2f, size / 2f) { drawArc(rect, 0f, sweep, false, paint) }
    }
    return bmp
}
