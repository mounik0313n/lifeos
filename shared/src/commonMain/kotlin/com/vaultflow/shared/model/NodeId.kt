package com.vaultflow.shared.model

import org.kotlincrypto.random.CryptoRand

/**
 * Device-local per-install node id generator & validator.
 * Allowed charset: `[a-zA-Z0-9_]+` so fixed-width HLC parsing and sync payloads stay unambiguous.
 */
object NodeId {
    private val VALID_REGEX = Regex("^[a-zA-Z0-9_]+$")
    private const val HEX_CHARS = "0123456789abcdef"

    fun isValid(value: String): Boolean = value.isNotEmpty() && VALID_REGEX.matches(value)

    fun generate(): String {
        val bytes = ByteArray(6)
        CryptoRand.nextBytes(bytes)
        val hex = buildString(12) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
        return "n_$hex"
    }
}
