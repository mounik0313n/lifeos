package com.vaultflow.desk

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.vaultflow.shared.engines.FocusSession
import com.vaultflow.shared.engines.FocusState
import kotlinx.coroutines.delay

/**
 * Small always-on-top focus overlay (top-right): block title + countdown to the block's end,
 * Pause/Resume, Stop. In-memory only (no focus event exists in the event model yet).
 */
@Composable
internal fun FocusOverlayWindow(focus: FocusSession, state: FocusState, redacted: Boolean = false) {
    val target = when (state) {
        is FocusState.Running -> state.target
        is FocusState.Paused -> state.target
        FocusState.Idle -> return
    }
    val remaining by produceState(focus.remainingMs(), state) {
        while (true) {
            value = focus.remainingMs()
            delay(1_000)
        }
    }
    val windowState = rememberWindowState(position = WindowPosition(Alignment.TopEnd), size = DpSize(300.dp, 120.dp))
    Window(
        onCloseRequest = { focus.stop() },
        state = windowState,
        title = "${com.vaultflow.shared.AppBrand.NAME} focus",
        undecorated = true,
        alwaysOnTop = true,
        resizable = false,
        focusable = false,
    ) {
        MaterialTheme {
            Surface(tonalElevation = 6.dp) {
                Column(Modifier.padding(10.dp)) {
                    Text(if (redacted) "Focus" else target.title.ifBlank { "Focus" }.take(40), fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(
                        if (remaining <= 0) "Block over" else FocusSession.formatRemaining(remaining) + if (state is FocusState.Paused) "  (paused)" else "",
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (state is FocusState.Running) {
                            TextButton(onClick = { focus.pause() }) { Text("Pause") }
                        } else {
                            TextButton(onClick = { focus.resume() }) { Text("Resume") }
                        }
                        TextButton(onClick = { focus.stop() }) { Text("Stop") }
                    }
                }
            }
        }
    }
}
