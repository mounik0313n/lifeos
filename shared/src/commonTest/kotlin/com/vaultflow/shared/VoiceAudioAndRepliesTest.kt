package com.vaultflow.shared

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.voice.Pcm
import com.vaultflow.shared.voice.VoiceCaptureOutcome
import com.vaultflow.shared.voice.VoiceReplies
import com.vaultflow.shared.voice.Wav
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDateTime

class VoiceAudioAndRepliesTest {
    private fun ist(y: Int, mo: Int, d: Int, h: Int, mi: Int) = IstTime.toEpochMs(LocalDateTime(y, mo, d, h, mi))
    private val now = ist(2026, 1, 5, 10, 0) // Monday

    @Test
    fun wavRoundTripIsBitExact() {
        val pcm = ShortArray(16_000) { (kotlin.math.sin(it / 8.0) * 12_000).toInt().toShort() }
        val bytes = Wav.encode(pcm, 16_000)
        assertEquals(44 + 32_000, bytes.size)
        assertEquals("RIFF", bytes.copyOfRange(0, 4).decodeToString())
        val back = Wav.decode(bytes)
        assertEquals(16_000, back.sampleRate)
        assertContentEquals(pcm, back.samples)
        assertEquals(1_000L, back.durationMs)
    }

    @Test
    fun wavDecodeDownmixesStereoAndRejectsNonPcm() {
        // Hand-built 16-bit stereo WAV with two frames: (100, 300), (-100, -300).
        val mono = Wav.encode(shortArrayOf(100, 300, -100, -300), 8_000)
        mono[22] = 2 // channels
        mono[32] = 4 // block align
        val stereo = Wav.decode(mono)
        assertContentEquals(shortArrayOf(200, -200), stereo.samples)
        val notPcm = Wav.encode(shortArrayOf(1, 2), 8_000).also { it[20] = 3 } // IEEE float
        assertFailsWith<IllegalArgumentException> { Wav.decode(notPcm) }
        assertFailsWith<IllegalArgumentException> { Wav.decode("not a wav file at all".encodeToByteArray()) }
    }

    @Test
    fun resampleKeepsDurationAndLevel() {
        val src = ShortArray(48_000) { 1_000 }
        val out = Pcm.resample(src, 48_000, 16_000)
        assertEquals(16_000, out.size)
        assertTrue(out.all { it.toInt() == 1_000 })
        assertTrue(Pcm.rms(ShortArray(100) { 16_384 }) in 0.49..0.51)
        assertEquals(0.0, Pcm.rms(ShortArray(0)))
    }

    @Test
    fun captureConfirmationIsBuiltFromStructuredFields() {
        val due = ist(2026, 1, 6, 17, 0)
        val msg = VoiceReplies.captureConfirmation(
            VoiceCaptureOutcome("i1", "reminder", "Remind me to call the plumber", due, hasExplicitTime = true, reminderAt = due),
            now,
        )
        assertEquals("Saved reminder: Remind me to call the plumber, due tomorrow 5 pm, reminder set.", msg)
        assertEquals(
            "Saved task: Pay rent, due Friday.",
            VoiceReplies.captureConfirmation(VoiceCaptureOutcome("i2", "task", "Pay rent", ist(2026, 1, 9, 9, 0), false, null), now),
        )
        assertEquals("Saved note: Idea.", VoiceReplies.captureConfirmation(VoiceCaptureOutcome("i3", "note", "Idea", null, false, null), now))
        assertEquals("Saved. It will appear in a moment.", VoiceReplies.captureConfirmation(VoiceCaptureOutcome("i4", "", "", null, false, null, queued = true), now))
        val long = "x".repeat(200)
        assertTrue(VoiceReplies.captureConfirmation(VoiceCaptureOutcome("i5", "task", long, null, false, null), now).length < 90)
    }

    @Test
    fun spokenWhenCoversTodayTomorrowWeekdayAndDate() {
        assertEquals("today 6:30 pm", VoiceReplies.spokenWhen(ist(2026, 1, 5, 18, 30), true, now))
        assertEquals("tomorrow 9 am", VoiceReplies.spokenWhen(ist(2026, 1, 6, 9, 0), true, now))
        assertEquals("tomorrow 12 pm", VoiceReplies.spokenWhen(ist(2026, 1, 6, 12, 0), true, now))
        assertEquals("Sunday", VoiceReplies.spokenWhen(ist(2026, 1, 11, 12, 0), false, now))
        assertEquals("20 Jan 12 am", VoiceReplies.spokenWhen(ist(2026, 1, 20, 0, 0), true, now))
    }

    @Test
    fun agentReplyPrefersCompanionReplyAndIsBounded() {
        fun r(outcome: String = "completed", reply: String? = null, failure: String? = null, created: Int = 0, queued: Int = 0) =
            AgentRunResult(Id("run"), outcome, emptyList(), List(created) { "c$it" }, List(queued) { "q$it" }, 0, reply, failure)
        assertEquals("Set for 5 pm.", VoiceReplies.agentReply(r(reply = "  Set for 5 pm. ")))
        assertEquals(600, VoiceReplies.agentReply(r(reply = "y".repeat(900))).length)
        assertEquals(AskMessages.MODEL_NOT_RUNNING, VoiceReplies.agentReply(r(outcome = AgentRunResult.OUTCOME_PLANNER_UNAVAILABLE)))
        assertEquals("Done. 1 created, 2 waiting for your approval.", VoiceReplies.agentReply(r(created = 1, queued = 2)))
        assertFalse(VoiceReplies.agentReply(r(outcome = AgentRunResult.OUTCOME_PLANNER_FAILED, failure = "invalid_plan")).isBlank())
    }
}
