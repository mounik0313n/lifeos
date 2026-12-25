package com.vaultflow.shared.voice

import kotlinx.coroutines.CompletableDeferred

/**
 * Slice 10 (Desk voice, ARCHITECTURE §16) boundary contracts. Every implementation is local and
 * offline: Desk uses whisper.cpp (`WhisperCppStt`, subprocess), Windows SAPI (`SapiTts`, JNA COM)
 * and `javax.sound.sampled` (`JavaSoundAudioSource`). Audio is never retained (§16).
 */

/** What speech-to-text produced. [text] is user content: never log it (lengths only). */
data class Transcript(
    val text: String,
    /** ISO 639-1 code as detected by the engine (`en`, `hi`, ...), or `""` if unknown. */
    val language: String,
    /** Mean token probability in 0..1 when the engine reports one. */
    val confidence: Double? = null,
    /** Length of the input audio. */
    val audioMs: Long = 0L,
    /** Wall time spent transcribing (incl. process start + model load for subprocess engines). */
    val processingMs: Long = 0L,
)

/** A typed, content-free failure ([code] is safe to log and show). */
class SpeechToTextException(val code: String, message: String = code) : Exception(message)

interface SpeechToText {
    /** Transcribes 16-bit signed mono PCM. Throws [SpeechToTextException] with a content-free code. */
    suspend fun transcribe(pcm16: ShortArray, sampleRate: Int): Transcript
}

interface TextToSpeech {
    /** Speaks [text] and suspends until done or [stop]ped. [rate] is -10..10 (0 = normal). */
    suspend fun speak(text: String, rate: Int = 0)

    /** Interrupts any speech now (Esc / new recording). Safe to call from any thread. */
    fun stop()
}

/**
 * Microphone boundary (fake in tests / selftest; `javax.sound.sampled` on Desk). Records 16-bit
 * mono PCM at [sampleRate] until [stop] completes or [maxMs] elapses, then returns the samples.
 * Cancelling the calling coroutine closes the device and discards the audio.
 */
interface AudioSource {
    suspend fun record(sampleRate: Int, maxMs: Long, stop: CompletableDeferred<Unit>): ShortArray
}

/** Content-free voice log line sink (IDs, codes, durations, lengths only). */
fun interface VoiceLog {
    fun log(line: String)
}
