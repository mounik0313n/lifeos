package com.vaultflow.shared.store

/**
 * The secret that opens the SQLCipher database (ARCHITECTURE §2.4, hardening phase H1).
 *
 * - [Passphrase]: the fixed Slice 2 dev passphrase (or a test passphrase). SQLCipher runs its KDF on it
 *   at every connection open (~100 ms on Desk, ~400 ms on the phone).
 * - [Raw]: a random 256-bit key used in SQLCipher raw-key mode (`x'<64 hex>'`): no KDF, opens in ~2 ms.
 *   H1 stores it only wrapped (Desk: Windows DPAPI; Android Keystore later).
 *
 * `toString()` never prints the secret, so a key that ends up in a log line or exception stays redacted.
 */
sealed class DbKey {
    /** Short, secret-free label for UI / logs. */
    abstract val mode: String

    class Passphrase(val value: String) : DbKey() {
        override val mode: String get() = "passphrase (KDF)"
        override fun toString(): String = "DbKey.Passphrase(<redacted>)"
    }

    class Raw(bytes: ByteArray) : DbKey() {
        private val key: ByteArray = bytes.copyOf()

        init {
            require(key.size == RAW_KEY_BYTES) { "raw key must be $RAW_KEY_BYTES bytes" }
        }

        override val mode: String get() = "raw 256-bit key (no KDF)"

        /** A copy of the key bytes; callers should [ByteArray.fill] it with 0 after use. */
        fun bytes(): ByteArray = key.copyOf()

        /** Lower-case hex of the key (for the `x'…'` raw-key pragma). Never log it. */
        fun hex(): String = buildString(RAW_KEY_BYTES * 2) {
            for (b in key) {
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }

        override fun toString(): String = "DbKey.Raw(<redacted>)"
    }

    companion object {
        const val RAW_KEY_BYTES: Int = 32
        private const val HEX = "0123456789abcdef"

        /** The Slice 2 dev passphrase (in git history: H1 rekeys every DB away from it). */
        val DEV: Passphrase get() = Passphrase(DEV_DB_PASSPHRASE)
    }
}

/**
 * Source of the device's wrapped database key (H1). Implementations: `DpapiKeyProvider` (Desk, Windows
 * DPAPI CurrentUser scope). Android Keystore / macOS Keychain are later work.
 *
 * Contract:
 * - [loadOrCreateKey] returns the stored key, or creates, wraps and DURABLY stores a new random key first
 *   (the raw key is never written to disk unwrapped).
 * - A stored key that cannot be unwrapped throws [DbKeyUnavailableException]; it is NEVER silently replaced
 *   (a new key would make an already-rekeyed database unreadable).
 */
interface DbKeyProvider {
    /** Secret-free description, e.g. "Windows DPAPI (CurrentUser)". */
    val protection: String

    /** True when a wrapped key is already stored. */
    fun hasKey(): Boolean

    fun loadOrCreateKey(): ByteArray
}

/** The database key is missing or cannot be unwrapped. The message never contains key material. */
class DbKeyUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)
