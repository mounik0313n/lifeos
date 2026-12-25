package com.vaultflow.desk

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.launch

/**
 * Hotkey command bar: small undecorated always-on-top window. Enter runs the input through the
 * shared [com.vaultflow.shared.engines.DeskCommandHandler] (plain text = capture); Esc closes.
 */
@Composable
internal fun CommandBarWindow(controller: DeskController, notices: DeskNotices) {
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Capture, or /plan  /focus  /done  /ask <q>   (Esc closes)") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val windowState = rememberWindowState(position = WindowPosition(Alignment.Center), size = DpSize(620.dp, 130.dp))

    fun submit() {
        if (busy) return
        val text = input
        busy = true
        scope.launch {
            val result = runCatching { controller.runCommand(text) }
            busy = false
            result.onSuccess { r ->
                message = r.message
                if (r.close) {
                    notices.post(DeskNotice("VaultFlow", r.message, DeskNotice.Kind.INFO))
                    input = ""
                    controller.closeCommandBar()
                }
            }.onFailure { message = "Failed: ${it::class.simpleName}" }
        }
    }

    Window(
        onCloseRequest = { controller.closeCommandBar() },
        state = windowState,
        title = "VaultFlow command",
        undecorated = true,
        alwaysOnTop = true,
        resizable = false,
        onPreviewKeyEvent = { e ->
            when {
                e.type != KeyEventType.KeyDown -> false
                e.key == Key.Escape -> {
                    controller.closeCommandBar()
                    true
                }
                e.key == Key.Enter || e.key == Key.NumPadEnter -> {
                    submit()
                    true
                }
                else -> false
            }
        },
    ) {
        LaunchedEffect(Unit) {
            window.toFront()
            window.requestFocus()
            focusRequester.requestFocus()
        }
        MaterialTheme {
            Surface(tonalElevation = 4.dp) {
                Column(Modifier.padding(12.dp)) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        placeholder = { Text("e.g. call plumber tomorrow 10am") },
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                    Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
    }
}
