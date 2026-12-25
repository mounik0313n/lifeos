package com.vaultflow.core

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.text.Text
import androidx.glance.action.clickable
import com.vaultflow.shared.capture.LaunchIntentSanitizer

private val KEY_OPEN_CAPTURE = ActionParameters.Key<Boolean>(LaunchIntentSanitizer.EXTRA_OPEN_CAPTURE)
private val KEY_SOURCE = ActionParameters.Key<String>(LaunchIntentSanitizer.EXTRA_SOURCE)
private val KEY_TAP_START_NS = ActionParameters.Key<Long>(LaunchIntentSanitizer.EXTRA_TAP_START_NS)

/**
 * Glance quick-capture widget.
 * Sends ONLY the boolean `EXTRA_OPEN_CAPTURE = true` flag (never any capture text).
 */
class CaptureWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            val openAction = actionStartActivity<MainActivity>(
                actionParametersOf(
                    KEY_OPEN_CAPTURE to true,
                    KEY_SOURCE to "widget",
                    KEY_TAP_START_NS to SystemClock.elapsedRealtimeNanos(),
                ),
            )
            Box(
                modifier = GlanceModifier
                    .fillMaxSize()
                    .padding(12.dp)
                    .clickable(openAction),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "+ Capture")
            }
        }
    }
}

class CaptureWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = CaptureWidget()
}
