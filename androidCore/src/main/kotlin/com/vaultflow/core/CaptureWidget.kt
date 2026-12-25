package com.vaultflow.core

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ImageProvider
import androidx.glance.background
import androidx.glance.layout.fillMaxWidth
import androidx.glance.text.FontWeight
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.text.Text
import com.vaultflow.shared.capture.LaunchIntentSanitizer

/**
 * Glance quick-capture widget.
 * Uses [OpenCaptureAction] callback so `elapsedRealtimeNanos()` is measured at real tap time,
 * never baked into the PendingIntent at widget render time. Sends NO capture text.
 */
class CaptureWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // Dark glass tile with the accent pill; the whole tile is the tap target. Label stays "+ Capture".
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .background(ImageProvider(R.drawable.widget_bg))
                    .padding(8.dp)
                    .clickable(actionRunCallback<OpenCaptureAction>()),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    GlanceModifier.fillMaxWidth().background(ImageProvider(R.drawable.widget_btn)).padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "+ Capture",
                        style = TextStyle(color = ColorProvider(Color(0xFF07080C)), fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    )
                }
            }
        }
    }
}

class OpenCaptureAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        val extras = LaunchIntentSanitizer.buildOpenCaptureExtras("widget") {
            SystemClock.elapsedRealtimeNanos()
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(
                LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE,
                extras[LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE] as Boolean,
            )
            putExtra(
                LaunchIntentSanitizer.EXTRA_SOURCE,
                extras[LaunchIntentSanitizer.EXTRA_SOURCE] as String,
            )
            putExtra(
                LaunchIntentSanitizer.EXTRA_TAP_START_NS,
                extras[LaunchIntentSanitizer.EXTRA_TAP_START_NS] as Long,
            )
        }
        context.startActivity(intent)
    }
}

class CaptureWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CaptureWidget()
}
