package com.vaultflow.shared.voice

/** Decoded PCM: 16-bit signed mono samples at [sampleRate]. */
class PcmAudio(val samples: ShortArray, val sampleRate: Int) {
    val durationMs: Long get() = Pcm.durationMs(samples.size, sampleRate)
}

/** Pure PCM helpers (commonMain, no platform audio APIs). */
object Pcm {
    const val STT_SAMPLE_RATE = 16_000

    fun durationMs(samples: Int, sampleRate: Int): Long =
        if (sampleRate <= 0) 0L else samples.toLong() * 1000L / sampleRate

    /** Little-endian 16-bit bytes → samples (odd trailing byte dropped). */
    fun fromLittleEndian(bytes: ByteArray, length: Int = bytes.size): ShortArray {
        val n = length / 2
        return ShortArray(n) { i ->
            ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
        }
    }

    fun toLittleEndian(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Linear-interpolation resample (good enough for speech going into a 16 kHz STT model). */
    fun resample(samples: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        require(fromRate > 0 && toRate > 0) { "sample rates must be positive" }
        if (fromRate == toRate || samples.isEmpty()) return samples
        val outLen = (samples.size.toLong() * toRate / fromRate).toInt().coerceAtLeast(1)
        val step = fromRate.toDouble() / toRate
        return ShortArray(outLen) { i ->
            val pos = i * step
            val i0 = pos.toInt().coerceAtMost(samples.size - 1)
            val i1 = (i0 + 1).coerceAtMost(samples.size - 1)
            val frac = pos - i0
            (samples[i0] * (1 - frac) + samples[i1] * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Root-mean-square level 0..1 (for the recording indicator). */
    fun rms(samples: ShortArray, from: Int = 0, to: Int = samples.size): Double {
        if (to <= from) return 0.0
        var acc = 0.0
        for (i in from until to) {
            val s = samples[i] / 32768.0
            acc += s * s
        }
        return kotlin.math.sqrt(acc / (to - from))
    }
}

/** Minimal RIFF/WAVE codec: writes 16-bit PCM mono; reads 16-bit PCM mono/stereo (downmixed). */
object Wav {
    private const val HEADER = 44

    fun encode(samples: ShortArray, sampleRate: Int): ByteArray {
        val data = Pcm.toLittleEndian(samples)
        val out = ByteArray(HEADER + data.size)
        fun ascii(at: Int, s: String) = s.forEachIndexed { i, c -> out[at + i] = c.code.toByte() }
        fun le32(at: Int, v: Int) {
            out[at] = (v and 0xFF).toByte()
            out[at + 1] = ((v shr 8) and 0xFF).toByte()
            out[at + 2] = ((v shr 16) and 0xFF).toByte()
            out[at + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun le16(at: Int, v: Int) {
            out[at] = (v and 0xFF).toByte()
            out[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        ascii(0, "RIFF")
        le32(4, 36 + data.size)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        le32(16, 16)
        le16(20, 1) // PCM
        le16(22, 1) // mono
        le32(24, sampleRate)
        le32(28, sampleRate * 2)
        le16(32, 2)
        le16(34, 16)
        ascii(36, "data")
        le32(40, data.size)
        data.copyInto(out, HEADER)
        return out
    }

    /** Parses a PCM WAV. Throws [IllegalArgumentException] for anything that is not 16-bit PCM. */
    fun decode(bytes: ByteArray): PcmAudio {
        fun ascii(at: Int, n: Int) = (0 until n).map { bytes[at + it].toInt().toChar() }.joinToString("")
        fun le32(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or ((bytes[at + 3].toInt() and 0xFF) shl 24)
        fun le16(at: Int) = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
        require(bytes.size >= 12 && ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE") { "not a RIFF/WAVE file" }
        var pos = 12
        var channels = 0
        var rate = 0
        var bits = 0
        var format = 0
        while (pos + 8 <= bytes.size) {
            val id = ascii(pos, 4)
            val size = le32(pos + 4)
            val body = pos + 8
            require(size >= 0 && body + size <= bytes.size || id == "data") { "truncated chunk $id" }
            when (id) {
                "fmt " -> {
                    format = le16(body)
                    channels = le16(body + 2)
                    rate = le32(body + 4)
                    bits = le16(body + 14)
                }
                "data" -> {
                    require(format == 1 && bits == 16 && channels in 1..2 && rate > 0) {
                        "unsupported WAV (format=$format bits=$bits channels=$channels)"
                    }
                    val len = minOf(size, bytes.size - body)
                    val interleaved = Pcm.fromLittleEndian(bytes.copyOfRange(body, body + len))
                    val mono = if (channels == 1) {
                        interleaved
                    } else {
                        ShortArray(interleaved.size / 2) { i -> ((interleaved[2 * i] + interleaved[2 * i + 1]) / 2).toShort() }
                    }
                    return PcmAudio(mono, rate)
                }
            }
            pos = body + size + (size and 1)
        }
        throw IllegalArgumentException("no data chunk")
    }
}
