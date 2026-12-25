package com.vaultflow.shared.model

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable
import org.kotlincrypto.random.CryptoRand

@Serializable
@JvmInline
value class Id(val value: String) {
    init {
        require(value.isNotBlank()) { "Id must not be blank" }
    }

    override fun toString(): String = value

    companion object {
        private const val HEX = "0123456789abcdef"

        /** Generates a time-ordered UUIDv7 in commonMain using a CSPRNG. */
        fun uuidv7(timestampMs: Long): Id {
            require(timestampMs in 0L..0x0000_FFFF_FFFF_FFFFL) {
                "timestampMs out of 48-bit UUIDv7 range: $timestampMs"
            }
            val bytes = ByteArray(16)
            CryptoRand.nextBytes(bytes)

            // 48-bit big-endian Unix epoch milliseconds
            bytes[0] = ((timestampMs ushr 40) and 0xFFL).toByte()
            bytes[1] = ((timestampMs ushr 32) and 0xFFL).toByte()
            bytes[2] = ((timestampMs ushr 24) and 0xFFL).toByte()
            bytes[3] = ((timestampMs ushr 16) and 0xFFL).toByte()
            bytes[4] = ((timestampMs ushr 8) and 0xFFL).toByte()
            bytes[5] = (timestampMs and 0xFFL).toByte()

            // Version 7 (0b0111xxxx)
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
            // Variant 1 (0b10xxxxxx)
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()

            return Id(formatUuid(bytes))
        }

        private fun formatUuid(bytes: ByteArray): String {
            val out = CharArray(36)
            var outIdx = 0
            for (i in 0 until 16) {
                if (i == 4 || i == 6 || i == 8 || i == 10) {
                    out[outIdx++] = '-'
                }
                val b = bytes[i].toInt() and 0xFF
                out[outIdx++] = HEX[b ushr 4]
                out[outIdx++] = HEX[b and 0x0F]
            }
            return out.concatToString()
        }
    }
}
