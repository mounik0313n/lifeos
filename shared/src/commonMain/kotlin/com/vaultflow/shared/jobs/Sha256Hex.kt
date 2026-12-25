package com.vaultflow.shared.jobs

import org.kotlincrypto.hash.sha2.SHA256

/** Lowercase hex SHA-256 of UTF-8 [text] (deterministic ids / idempotency keys; no opt-in stdlib API). */
fun sha256Hex(text: String): String {
    val digest = SHA256().digest(text.encodeToByteArray())
    val hex = "0123456789abcdef"
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xFF
            append(hex[v ushr 4])
            append(hex[v and 0x0F])
        }
    }
}
