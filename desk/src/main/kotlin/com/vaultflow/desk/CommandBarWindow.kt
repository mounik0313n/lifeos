package com.vaultflow.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import com.vaultflow.shared.ui.kit.KeyHint
import com.vaultflow.shared.ui.kit.aurora
import com.vaultflow.shared.ui.kit.glassBorder
import com.vaultflow.shared.ui.kit.ListRow
import com.vaultflow.shared.ui.kit.VfDivider
import com.vaultflow.shared.ui.kit.VfTextField
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.ui.theme.VfTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
    var message by remember { mutableStateOf("Hold the hotkey to talk") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val windowState = rememberWindowState(position = WindowPosition(Alignment.Center), size = DpSize(680.dp, 400.dp))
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
                    notices.post(DeskNotice(com.vaultflow.shared.AppBrand.NAME, r.message, DeskNotice.Kind.INFO))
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
        title = "${com.vaultflow.shared.AppBrand.NAME} command",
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
        VfTheme(deskThemeMode(controller)) {
            CommandBarContent(
                input = input,
                onInput = { input = it },
                message = message,
                busy = busy,
                focusRequester = focusRequester,
                onPick = { prefix -> input = prefix; runCatching { focusRequester.requestFocus() } },
                onSubmit = { submit() },
                mic = if (voice != null) ({ MicButton(voice) }) else null,
                voiceStrip = if (voice != null) ({ VoiceStrip(voice) }) else null,
            )
        }
    }
}

/** One command-bar suggestion: [prefix] goes into the field when picked. */
internal data class CommandHint(val prefix: String, val title: String, val detail: String)

internal val COMMAND_HINTS = listOf(
    CommandHint("", "Capture", "Plain text becomes a task: \u201Ccall plumber tomorrow 10am\u201D"),
    CommandHint("/plan", "Plan my day", "Re-plan today from your tasks and energy"),
    CommandHint("/focus", "Focus", "Start the current block and show the focus overlay"),
    CommandHint("/done", "Done", "Mark the current block done"),
    CommandHint("/ask ", "Ask the companion", "/ask move my review to Monday"),
    CommandHint("/voice", "Voice", "Talk instead of typing (or hold the hotkey)"),
)

/** Raycast-style command bar body (stateless; also rendered by the UI selftest). */
@Composable
internal fun CommandBarContent(
    input: String,
    onInput: (String) -> Unit,
    message: String,
    busy: Boolean,
    focusRequester: FocusRequester?,
    onPick: (String) -> Unit,
    onSubmit: () -> Unit,
    mic: (@Composable () -> Unit)? = null,
    voiceStrip: (@Composable () -> Unit)? = null,
) {
    val c = Vf.colors
    val q = input.trim().lowercase()
    val hints = if (q.isEmpty()) COMMAND_HINTS else COMMAND_HINTS.filter { it.prefix.isNotEmpty() && it.prefix.trim().startsWith(q.substringBefore(' ')) }
    Column(
        // Flat panel: opaque base (it is its own opaque, square window) and a neutral hairline.
        Modifier.fillMaxSize().background(c.solid).aurora().glassBorder(androidx.compose.ui.graphics.RectangleShape).padding(VfSpace.m),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            VfTextField(
                value = input,
                onValueChange = onInput,
                placeholder = "Capture a task, or type / for commands",
                leadingIcon = VfIcons.Command,
                large = true,
                focusRequester = focusRequester,
                onSubmit = onSubmit,
                textStyle = Vf.type.title.copy(fontSize = 17.sp),
                modifier = Modifier.weight(1f),
            )
            if (mic != null) {
                Spacer(Modifier.width(VfSpace.s))
                mic()
            }
        }
        if (voiceStrip != null) Column(Modifier.fillMaxWidth().padding(top = VfSpace.xs)) { voiceStrip() }
        Text(
            if (q.isEmpty()) "SUGGESTIONS" else if (q.startsWith("/")) "COMMANDS" else "ENTER CAPTURES",
            style = Vf.type.overline,
            color = c.textFaint,
            modifier = Modifier.padding(top = VfSpace.m, bottom = VfSpace.xs, start = VfSpace.s),
        )
        Column(Modifier.weight(1f)) {
            hints.forEachIndexed { i, h ->
                ListRow(
                    title = h.title,
                    subtitle = h.detail,
                    selected = i == 0 && q.isNotEmpty(),
                    onClick = { onPick(h.prefix) },
                    leading = {
                        Icon(
                            when (h.title) {
                                "Capture" -> VfIcons.Plus
                                "Plan my day" -> VfIcons.Plan
                                "Focus" -> VfIcons.Play
                                "Done" -> VfIcons.Check
                                "Ask the companion" -> VfIcons.Sparkle
                                else -> VfIcons.Mic
                            },
                            contentDescription = null,
                            tint = if (h.title == "Ask the companion") c.accent else c.textMuted,
                            modifier = Modifier.size(VfSize.iconM),
                        )
                    },
                    trailing = { if (h.prefix.isNotBlank()) KeyHint(h.prefix.trim()) },
                )
            }
        }
        VfDivider()
        Row(Modifier.fillMaxWidth().padding(top = VfSpace.s, start = VfSpace.xs), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (busy) "Working\u2026" else message,
                style = Vf.type.caption,
                color = c.textMuted,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            KeyHint("Enter")
            Text(" run   ", style = Vf.type.caption, color = c.textFaint)
            KeyHint("Esc")
            Text(" close", style = Vf.type.caption, color = c.textFaint)
        }
    }
}