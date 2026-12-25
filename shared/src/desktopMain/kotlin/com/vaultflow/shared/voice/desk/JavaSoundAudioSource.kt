package com.vaultflow.shared.voice.desk

import com.vaultflow.shared.voice.AudioSource
import com.vaultflow.shared.voice.Pcm
import java.io.ByteArrayOutputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Desk microphone via `javax.sound.sampled` (JDK `java.desktop`, no new dependency). Opens the
 * line only while recording, reads 16-bit signed mono PCM in 100 ms chunks into MEMORY (never a
 * file), and closes the device on stop, max length, error or cancellation. Falls back to 48 /
 * 44.1 kHz + resample when the device has no 16 kHz mode. [level] drives the recording indicator.
 */
class JavaSoundAudioSource(
    private val deviceHint: () -> String = { "" },
) : AudioSource {
    private val _level = MutableStateFlow(0.0)
    val level: StateFlow<Double> = _level.asStateFlow()

    override suspend fun record(sampleRate: Int, maxMs: Long, stop: CompletableDeferred<Unit>): ShortArray = withContext(Dispatchers.IO) {
        val (line, rate) = openLine(sampleRate)
        val out = ByteArrayOutputStream()
        try {
            line.start()
            val chunk = ByteArray((rate / 10) * 2) // 100 ms
            val maxBytes = rate.toLong() * 2 * maxMs / 1000
            while (!stop.isCompleted && out.size() < maxBytes && currentCoroutineContext().isActive) {
                val n = line.read(chunk, 0, chunk.size)
                if (n <= 0) break
                out.write(chunk, 0, n)
                _level.value = Pcm.rms(Pcm.fromLittleEndian(chunk, n))
            }
        } finally {
            runCatching { line.stop() }
            runCatching { line.close() }
            _level.value = 0.0
        }
        val pcm = Pcm.fromLittleEndian(out.toByteArray())
        Pcm.resample(pcm, rate, sampleRate)
    }

    private fun openLine(wanted: Int): Pair<TargetDataLine, Int> {
        val mixer = findMixer(deviceHint())
        for (rate in listOf(wanted, 48_000, 44_100)) {
            val fmt = AudioFormat(rate.toFloat(), 16, 1, true, false)
            val info = DataLine.Info(TargetDataLine::class.java, fmt)
            val supported = mixer?.isLineSupported(info) ?: AudioSystem.isLineSupported(info)
            if (!supported) continue
            val line = (mixer?.getLine(info) ?: AudioSystem.getLine(info)) as TargetDataLine
            line.open(fmt, rate / 5 * 2) // 200 ms device buffer
            return line to rate
        }
        error("no 16-bit mono capture format on the selected input")
    }

    companion object {
        /** Names of mixers that can capture (for the settings mic picker). */
        fun inputDevices(): List<String> = runCatching {
            AudioSystem.getMixerInfo().filter { mi ->
                val m = AudioSystem.getMixer(mi)
                m.targetLineInfo.any { it.lineClass == TargetDataLine::class.java }
            }.map { it.name }
        }.getOrDefault(emptyList())

        private fun findMixer(hint: String): Mixer? {
            if (hint.isBlank()) return null
            val mi = AudioSystem.getMixerInfo().firstOrNull { it.name.contains(hint, ignoreCase = true) } ?: return null
            return AudioSystem.getMixer(mi)
        }
    }
}
