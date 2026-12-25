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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    Box(
        modifier
            .size(40.dp)
            .background(if (recording) Color(0xFFD32F2F) else Color(0xFF3B5BDB), CircleShape)
            .pointerInput(voice) {
                awaitEachGesture {
                    awaitFirstDown()
                    voice.micPressed()
                    waitForUpOrCancellation()
                    voice.micReleased()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(if (recording) "Stop" else "Mic", color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
}

/** Recording indicator / transcript confirmation / reply strip shown in the command bar. */
@Composable
internal fun VoiceStrip(voice: DeskVoice) {
    val state by voice.state.collectAsState()
    val level by voice.mic.level.collectAsState()
    when (val s = state) {
        VoiceState.Idle -> Unit
        VoiceState.Preparing -> Text("Preparing microphone…", style = MaterialTheme.typography.bodySmall)
        is VoiceState.Recording -> {
            val now by produceState(System.currentTimeMillis(), s) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay(100)
                }
            }
            val sec = ((now - s.startedAtMs).coerceAtLeast(0) / 100) / 10.0
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(Color(0xFFD32F2F), CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    "Recording ${"%.1f".format(sec)} s / ${s.maxMs / 1000} s  " + "|".repeat((level * 40).toInt().coerceIn(0, 20)),
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = { voice.session.stopRecording() }) { Text("Stop") }
                TextButton(onClick = { voice.session.cancel() }) { Text("Cancel (Esc)") }
            }
        }
        is VoiceState.Transcribing -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Transcribing ${s.audioMs / 1000.0} s of audio (offline)…")
            TextButton(onClick = { voice.session.cancel() }) { Text("Cancel (Esc)") }
        }
        is VoiceState.Confirming -> Column {
            Text("Heard: ${s.text.take(160)}", style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (s.route == VoiceRoute.CAPTURE) "→ Saving as capture" else "→ Asking VaultFlow",
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { voice.session.switchRoute() }) {
                    Text(if (s.route == VoiceRoute.CAPTURE) "Switch to Ask" else "Switch to Capture")
                }
                TextButton(onClick = { voice.session.confirmNow() }) { Text("Go (Enter)") }
                TextButton(onClick = { voice.session.cancel() }) { Text("Cancel (Esc)") }
            }
        }
        is VoiceState.Running -> Text(if (s.route == VoiceRoute.CAPTURE) "Saving…" else "Thinking (local model)…")
        is VoiceState.Speaking -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.message.take(200), modifier = Modifier.weight(1f, fill = false))
            TextButton(onClick = { voice.session.stopSpeaking() }) { Text("Stop voice") }
        }
        is VoiceState.Done -> Text(s.message.take(240), style = MaterialTheme.typography.bodyMedium)
        is VoiceState.Failed -> Text(s.message, color = Color(0xFFB00020))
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
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Voice (offline)", style = MaterialTheme.typography.titleLarge)
        Text(
            "Speech-to-text: whisper.cpp on this PC. Replies: the built-in Windows voice. Audio is kept in memory " +
                "(or a temp file deleted right after transcription) and is never saved. Voice notes are not available yet.",
            style = MaterialTheme.typography.bodySmall,
        )

        Text("Speech model", fontWeight = FontWeight.Bold)
        val statusText = when (files.state) {
            VoiceFilesState.VERIFIED -> "Verified (${files.detail}; hashed in ${files.hashMs} ms)"
            VoiceFilesState.NOT_CHECKED -> "Checking…"
            VoiceFilesState.MISSING -> "Missing: ${files.detail}"
            VoiceFilesState.HASH_MISMATCH -> "Hash mismatch, refused: ${files.detail}"
            VoiceFilesState.SIZE_MISMATCH -> "Size mismatch, refused: ${files.detail}"
            VoiceFilesState.UNPINNED -> "Not pinned, refused: ${files.detail}"
            VoiceFilesState.FOREIGN_DLL -> "Refused: ${files.detail}"
        }
        Text(statusText, color = if (files.ok) Color(0xFF2E7D32) else Color(0xFFB00020))
        Text("Folder: ${settings.whisperDir}", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { voice.recheckFiles() }) { Text("Re-check files") }

        Text("Microphone", fontWeight = FontWeight.Bold)
        Picker(
            current = settings.micDevice.ifBlank { "System default" },
            options = devices.map { it.ifBlank { "System default" } },
            onPick = { picked -> voice.update { it.copy(micDevice = if (picked == "System default") "" else picked) } },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Mic button: hold to talk")
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = settings.micMode == VoiceSettings.MODE_PUSH,
                onCheckedChange = { on -> voice.update { it.copy(micMode = if (on) VoiceSettings.MODE_PUSH else VoiceSettings.MODE_TOGGLE) } },
            )
            Spacer(Modifier.width(8.dp))
            Text(if (settings.micMode == VoiceSettings.MODE_PUSH) "(hold)" else "(click start/stop, ${settings.maxToggleSec} s max)")
        }
        Text("Hotkey: hold the command-bar hotkey to talk; a quick tap just opens the bar.", style = MaterialTheme.typography.bodySmall)

        Text("Spoken replies", fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Speak replies to voice requests")
            Spacer(Modifier.width(8.dp))
            Switch(checked = settings.speakReplies, onCheckedChange = { on -> voice.update { it.copy(speakReplies = on) } })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Rate")
            TextButton(onClick = { voice.update { it.copy(ttsRate = (it.ttsRate - 1).coerceAtLeast(-10)) } }) { Text("−") }
            Text("${settings.ttsRate}")
            TextButton(onClick = { voice.update { it.copy(ttsRate = (it.ttsRate + 1).coerceAtMost(10)) } }) { Text("+") }
            Text("(-10 … 10, 0 = normal)", style = MaterialTheme.typography.bodySmall)
        }
        Picker(
            current = settings.sapiVoice.ifBlank { "Windows default voice" },
            options = listOf("Windows default voice") + voices,
            onPick = { picked -> voice.update { it.copy(sapiVoice = if (picked == "Windows default voice") "" else picked) } },
        )
        Text("Engine: ${settings.ttsEngine} (Piper is optional and refused until installed and pinned)", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { voice.testSpeak() }) { Text("Test voice") }
            OutlinedButton(onClick = { voice.session.stopSpeaking() }) { Text("Stop") }
        }
    }
}

@Composable
private fun Picker(current: String, options: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text(current.take(60)) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o ->
                DropdownMenuItem(text = { Text(o.take(70)) }, onClick = {
                    open = false
                    onPick(o)
                })
            }
        }
    }
}

/** Surface wrapper so the panel matches the other Desk tabs. */
@Composable
internal fun VoiceTab(voice: DeskVoice) {
    MaterialTheme { Surface { VoicePanel(voice) } }
}
