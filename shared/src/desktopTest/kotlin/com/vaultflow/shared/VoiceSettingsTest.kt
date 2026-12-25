package com.vaultflow.shared

import com.vaultflow.shared.engines.DeskCommand
import com.vaultflow.shared.engines.DeskCommandParser
import com.vaultflow.shared.voice.SpeechToTextException
import com.vaultflow.shared.voice.desk.PiperTts
import com.vaultflow.shared.voice.desk.VoiceSettings
import com.vaultflow.shared.voice.desk.VoiceSettingsStore
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoiceSettingsTest {
    @Test
    fun defaultsAreWrittenAndRoundTrip() {
        val dir = createTempDirectory("vf-voice-settings-").toFile()
        val s = VoiceSettingsStore.loadOrCreate(dir)
        assertEquals(VoiceSettings(), s)
        assertTrue(File(dir, VoiceSettingsStore.FILE_NAME).isFile)
        val changed = s.copy(ttsRate = 3, speakReplies = false, micMode = VoiceSettings.MODE_PUSH)
        VoiceSettingsStore.save(dir, changed)
        assertEquals(changed, VoiceSettingsStore.loadOrCreate(dir))
        // Older / partial file still loads; unknown keys ignored.
        File(dir, VoiceSettingsStore.FILE_NAME).writeText("""{"ttsRate":-2,"futureKey":1}""")
        assertEquals(-2, VoiceSettingsStore.loadOrCreate(dir).ttsRate)
        // Corrupt file: defaults in memory, file kept for the owner.
        File(dir, VoiceSettingsStore.FILE_NAME).writeText("{ not json")
        assertEquals(VoiceSettings(), VoiceSettingsStore.loadOrCreate(dir))
        assertEquals("{ not json", File(dir, VoiceSettingsStore.FILE_NAME).readText())
    }

    @Test
    fun configMappingClampsAndHonoursTtsOff() {
        val c = VoiceSettings(ttsRate = 40, confirmMs = 99_999, maxToggleSec = 30).config()
        assertEquals(10, c.ttsRate)
        assertEquals(10_000L, c.confirmMs)
        assertEquals(30_000L, c.maxToggleMs)
        assertTrue(c.speakReplies)
        assertFalse(VoiceSettings(ttsEngine = VoiceSettings.TTS_OFF).config().speakReplies)
        assertFalse(VoiceSettings(speakReplies = false).config().speakReplies)
    }

    @Test
    fun piperRefusesWhileUnpinned() = runBlockingTest {
        val dir = createTempDirectory("vf-piper-").toFile()
        val exe = File(dir, "piper.exe").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val voice = File(dir, "voice.onnx").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        var launched = false
        val piper = PiperTts({ VoiceSettings(piperPath = exe.path, piperVoicePath = voice.path) }, launcher = { launched = true; error("never") })
        assertTrue(piper.check()!!.startsWith("piper_not_ready"))
        assertFailsWith<SpeechToTextException> { piper.speak("hello", 0) }
        assertFalse(launched)
    }

    @Test
    fun voiceCommandParses() {
        assertEquals(DeskCommand.Voice, DeskCommandParser.parse("/voice"))
        assertEquals(DeskCommand.Voice, DeskCommandParser.parse("  /VOICE "))
    }
}
