package com.vaultflow.desk

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import com.vaultflow.shared.voice.VoiceState
import kotlinx.coroutines.launch

/**
 * Hotkey command bar: small undecorated always-on-top window. Enter runs the input through the
 * shared [com.vaultflow.shared.engines.DeskCommandHandler] (plain text = capture); Esc closes.
 * Slice 10: mic button + `/voice` + voice strip (recording indicator, transcript + route with a
 * one-tap switch, reply). While voice is active, Esc cancels voice / stops speech instead of closing.
 */
@Composable
internal fun CommandBarWindow(controller: DeskController, notices: DeskNotices, voice: DeskVoice?) {
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("Capture, or /plan  /focus  /done  /ask <q>  /voice   (Esc closes; hold the hotkey to talk)") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val windowState = rememberWindowState(position = WindowPosition(Alignment.Center), size = DpSize(680.dp, 190.dp))
    val voiceState = voice?.state?.collectAsState()?.value ?: VoiceState.Idle

    LaunchedEffect(voiceState::class) {
        // Holding Ctrl+Alt+Space can leak spaces into the field: drop whitespace-only input.
        if (input.isBlank()) input = ""
    }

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
                } else if (text.trim().equals("/voice", ignoreCase = true)) {
                    input = ""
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
                    val s = voice?.state?.value
                    if (voice != null && s != null && (s.isBusy || s is VoiceState.Speaking)) {
                        voice.session.cancel() // also stops speech
                    } else {
                        voice?.session?.stopSpeaking()
                        controller.closeCommandBar()
                    }
                    true
                }
                (e.key == Key.Enter || e.key == Key.NumPadEnter) && voice?.state?.value is VoiceState.Confirming -> {
                    voice.session.confirmNow()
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            singleLine = true,
                            placeholder = { Text("e.g. call plumber tomorrow 10am") },
                            modifier = Modifier.weight(1f).focusRequester(focusRequester),
                        )
                        if (voice != null) {
                            Spacer(Modifier.width(8.dp))
                            MicButton(voice)
                        }
                    }
                    Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                    if (voice != null) {
                        Column(Modifier.fillMaxWidth().padding(top = 4.dp)) { VoiceStrip(voice) }
                    }
                }
            }
        }
    }
}
