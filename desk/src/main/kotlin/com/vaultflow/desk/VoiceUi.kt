package com.vaultflow.desk

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.vaultflow.shared.ui.kit.Banner
import com.vaultflow.shared.ui.kit.ButtonKind
import com.vaultflow.shared.ui.kit.KeyHint
import com.vaultflow.shared.ui.kit.Segmented
import com.vaultflow.shared.ui.kit.Tone
import com.vaultflow.shared.ui.kit.VfButton
import com.vaultflow.shared.ui.kit.VfCard
import com.vaultflow.shared.ui.kit.VfChip
import com.vaultflow.shared.ui.kit.readableWidth
import com.vaultflow.shared.ui.theme.Vf
import com.vaultflow.shared.ui.theme.VfIcons
import com.vaultflow.shared.ui.theme.VfRadius
import com.vaultflow.shared.ui.theme.VfSize
import com.vaultflow.shared.ui.theme.VfSpace
import com.vaultflow.shared.voice.VoiceRoute
import com.vaultflow.shared.voice.VoiceState
import com.vaultflow.shared.voice.desk.JavaSoundAudioSource
import com.vaultflow.shared.voice.desk.VoiceFilesState
import com.vaultflow.shared.voice.desk.VoiceSettings
import kotlinx.coroutines.delay

/**
 * Mic button: press-and-hold (push mode) or click (toggle mode). Pointer down/up are forwarded
 * so push-to-talk works with a mouse as well as with the hotkey.
 */
@Composable
internal fun MicButton(voice: DeskVoice, modifier: Modifier = Modifier) {
    val state by voice.state.collectAsState()
    val recording = state is VoiceState.Recording
    val c = Vf.colors
    Box(
        modifier
            .size(VfSize.controlS)
            .clip(VfRadius.pill)
            .background(if (recording) c.danger else c.accentSoft)
            .pointerInput(voice) {
                awaitEachGesture {
                    awaitFirstDown()
                    voice.micPressed()
                    waitForUpOrCancellation()
                    voice.micReleased()
                }
            }
            .semantics { contentDescription = if (recording) "Stop recording" else "Microphone" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(VfIcons.Mic, null, tint = if (recording) c.onAccent else c.accent, modifier = Modifier.size(VfSize.iconS))
    }
}

/** Recording indicator / transcript confirmation / reply strip shown in the command bar. */
@Composable
internal fun VoiceStrip(voice: DeskVoice) {
    val state by voice.state.collectAsState()
    val level by voice.mic.level.collectAsState()
    val c = Vf.colors
    when (val s = state) {
        VoiceState.Idle -> Unit
        VoiceState.Preparing -> StripText("Preparing microphone…")
        is VoiceState.Recording -> {
            val now by produceState(System.currentTimeMillis(), s) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(100)
                }
            }
            val sec = ((now - s.startedAtMs).coerceAtLeast(0) / 100) / 10.0
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Box(Modifier.size(VfSpace.s + VfSpace.xxs).clip(VfRadius.pill).background(c.danger))
                Text("Recording ${"%.1f".format(sec)} s / ${s.maxMs / 1000} s", style = Vf.type.bodyStrong, color = c.text)
                LevelMeter(level)
                Spacer(Modifier.weight(1f))
                VfButton("Stop", { voice.session.stopRecording() }, kind = ButtonKind.DANGER, compact = true)
                VfButton("Cancel", { voice.session.cancel() }, kind = ButtonKind.GHOST, compact = true)
                KeyHint("Esc")
            }
        }
        is VoiceState.Transcribing -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            VfChip("Offline", tone = Tone.AI, icon = VfIcons.Shield)
            StripText("Transcribing ${s.audioMs / 1000.0} s of audio…", Modifier.weight(1f))
            VfButton("Cancel", { voice.session.cancel() }, kind = ButtonKind.GHOST, compact = true)
            KeyHint("Esc")
        }
        is VoiceState.Confirming -> Column(verticalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Text("“${s.text.take(160)}”", style = Vf.type.body, color = c.text)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                Segmented(
                    listOf(VoiceRoute.CAPTURE to "Save as capture", VoiceRoute.ASK to "Ask ${com.vaultflow.shared.AppBrand.NAME}"),
                    s.route,
                    { if (it != s.route) voice.session.switchRoute() },
                    description = "Voice route",
                )
                Spacer(Modifier.weight(1f))
                VfButton("Go", { voice.session.confirmNow() }, kind = ButtonKind.PRIMARY, compact = true)
                KeyHint("Enter")
                VfButton("Cancel", { voice.session.cancel() }, kind = ButtonKind.GHOST, compact = true)
            }
        }
        is VoiceState.Running -> StripText(if (s.route == VoiceRoute.CAPTURE) "Saving…" else "Thinking (local model)…")
        is VoiceState.Speaking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
            Icon(VfIcons.Sparkle, null, tint = c.accent, modifier = Modifier.size(VfSize.iconS))
            Text(s.message.take(200), style = Vf.type.body, color = c.text, modifier = Modifier.weight(1f, fill = false))
            VfButton("Stop voice", { voice.session.stopSpeaking() }, kind = ButtonKind.GHOST, compact = true)
        }
        is VoiceState.Done -> Text(s.message.take(240), style = Vf.type.body, color = c.text)
        is VoiceState.Failed -> Banner(s.message, tone = Tone.DANGER)
    }
}

@Composable
private fun StripText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = Vf.type.bodySmall, color = Vf.colors.textMuted, modifier = modifier)
}

/** Ten-segment input level meter. */
@Composable
private fun LevelMeter(level: Double) {
    val c = Vf.colors
    val lit = (level * 20).toInt().coerceIn(0, 10)
    Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.xxs), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 10) {
            Box(
                Modifier.width(VfSpace.xs).height(VfSpace.s + VfSpace.xxs * (i % 3))
                    .clip(VfRadius.xs)
                    .background(if (i < lit) c.danger else c.border),
            )
        }
    }
}

/** Desk "Voice" settings tab: mic, STT file status, TTS on/off + rate, Test. */
@Composable
internal fun VoicePanel(voice: DeskVoice) {
    val settings by voice.settings.collectAsState()
    val files by voice.files.collectAsState()
    val devices = remember { listOf("") + JavaSoundAudioSource.inputDevices() }
    var voices by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(Unit) { voices = runCatching { voice.sapi.voices() }.getOrDefault(emptyList()) }
    val c = Vf.colors
    Column(
        Modifier.readableWidth().fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = VfSpace.huge),
        verticalArrangement = Arrangement.spacedBy(VfSpace.l),
    ) {
        Text(
            "Speech-to-text runs with whisper.cpp on this PC; replies use the built-in Windows voice. Audio stays in memory " +
                "(or a temp file deleted right after transcription) and is never saved. Voice notes are not available yet.",
            style = Vf.type.bodySmall,
            color = c.textMuted,
        )

        VfCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Speech model", style = Vf.type.title, color = c.text, modifier = Modifier.weight(1f))
                VfChip(
                    if (files.ok) "Verified" else "Not ready",
                    tone = if (files.ok) Tone.SUCCESS else Tone.DANGER,
                    icon = if (files.ok) VfIcons.Check else VfIcons.Warning,
                )
            }
            val statusText = when (files.state) {
                VoiceFilesState.VERIFIED -> "${files.detail} · hashed in ${files.hashMs} ms"
                VoiceFilesState.NOT_CHECKED -> "Checking…"
                VoiceFilesState.MISSING -> "Missing: ${files.detail}"
                VoiceFilesState.HASH_MISMATCH -> "Hash mismatch, refused: ${files.detail}"
                VoiceFilesState.SIZE_MISMATCH -> "Size mismatch, refused: ${files.detail}"
                VoiceFilesState.UNPINNED -> "Not pinned, refused: ${files.detail}"
                VoiceFilesState.FOREIGN_DLL -> "Refused: ${files.detail}"
            }
            Text(statusText, style = Vf.type.bodySmall, color = if (files.ok) c.textMuted else c.danger, modifier = Modifier.padding(top = VfSpace.xs))
            Text(settings.whisperDir, style = Vf.type.mono, color = c.textFaint, modifier = Modifier.padding(top = VfSpace.xxs))
            Row(Modifier.padding(top = VfSpace.s)) {
                VfButton("Re-check files", { voice.recheckFiles() }, icon = VfIcons.Refresh, compact = true)
            }
        }

        VfCard {
            Text("Microphone", style = Vf.type.title, color = c.text)
            Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                SettingRow("Input device") {
                    Picker(
                        current = settings.micDevice.ifBlank { "System default" },
                        options = devices.map { it.ifBlank { "System default" } },
                        onPick = { picked -> voice.update { it.copy(micDevice = if (picked == "System default") "" else picked) } },
                    )
                }
                SettingRow("Mic button", "Hold to talk, or click to start and stop (${settings.maxToggleSec} s max).") {
                    Segmented(
                        listOf(VoiceSettings.MODE_PUSH to "Hold", VoiceSettings.MODE_TOGGLE to "Click"),
                        settings.micMode,
                        { mode -> voice.update { it.copy(micMode = mode) } },
                        description = "Mic button mode",
                    )
                }
                Text("Hold the command-bar hotkey to talk; a quick tap just opens the bar.", style = Vf.type.caption, color = c.textFaint)
            }
        }

        VfCard {
            Text("Spoken replies", style = Vf.type.title, color = c.text)
            Column(Modifier.padding(top = VfSpace.s), verticalArrangement = Arrangement.spacedBy(VfSpace.m)) {
                SettingRow("Speak replies to voice requests") {
                    Segmented(listOf(true to "On", false to "Off"), settings.speakReplies, { on -> voice.update { it.copy(speakReplies = on) } }, description = "Speak replies")
                }
                SettingRow("Rate", "-10 to 10, 0 is normal") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(VfSpace.xs)) {
                        VfButton("−", { voice.update { it.copy(ttsRate = (it.ttsRate - 1).coerceAtLeast(-10)) } }, kind = ButtonKind.SECONDARY, compact = true)
                        Text("${settings.ttsRate}", style = Vf.type.bodyStrong, color = c.text, modifier = Modifier.width(VfSpace.xxl))
                        VfButton("+", { voice.update { it.copy(ttsRate = (it.ttsRate + 1).coerceAtMost(10)) } }, kind = ButtonKind.SECONDARY, compact = true)
                    }
                }
                SettingRow("Voice") {
                    Picker(
                        current = settings.sapiVoice.ifBlank { "Windows default voice" },
                        options = listOf("Windows default voice") + voices,
                        onPick = { picked -> voice.update { it.copy(sapiVoice = if (picked == "Windows default voice") "" else picked) } },
                    )
                }
                Text("Engine: ${settings.ttsEngine}. Piper is optional and refused until installed and pinned.", style = Vf.type.caption, color = c.textFaint)
                Row(horizontalArrangement = Arrangement.spacedBy(VfSpace.s)) {
                    VfButton("Test voice", { voice.testSpeak() }, kind = ButtonKind.PRIMARY, icon = VfIcons.Play, compact = true)
                    VfButton("Stop", { voice.session.stopSpeaking() }, kind = ButtonKind.GHOST, compact = true)
                }
            }
        }
    }
}

@Composable
private fun SettingRow(label: String, hint: String? = null, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = Vf.type.body, color = Vf.colors.text)
            hint?.let { Text(it, style = Vf.type.caption, color = Vf.colors.textFaint) }
        }
        control()
    }
}

@Composable
private fun Picker(current: String, options: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        VfButton(current.take(48), { open = true }, kind = ButtonKind.SECONDARY, icon = VfIcons.ChevronDown, compact = true)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o ->
                DropdownMenuItem(text = { Text(o.take(70), style = Vf.type.body) }, onClick = {
                    open = false
                    onPick(o)
                })
            }
        }
    }
}
