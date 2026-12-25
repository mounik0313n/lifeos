package com.vaultflow.shared.store

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import org.sqlite.mc.SQLiteMCSqlCipherConfig

/**
 * SQLCipher key plumbing for the desktop driver (`io.github.willena:sqlite-jdbc` = SQLite3MultipleCiphers).
 *
 * H1: the key is no longer part of the JDBC URL. It travels in the connection [Properties] built by
 * `SQLiteMCSqlCipherConfig`, which runs `PRAGMA cipher/legacy/... ; PRAGMA key` on every new connection.
 * Cipher settings stay SQLCipher v4 (`legacy=4`: 4096-byte pages, HMAC-SHA512, PBKDF2-SHA512 256000 for
 * passphrases), exactly what the old `?cipher=sqlcipher&legacy=4&key=` URL used, so existing dev DBs open.
 * A [DbKey.Raw] key uses SQLCipher raw-key mode (`x'<hex>'`, salt read from the file): no KDF.
 */
object SqlCipherKeys {
    /** The JDBC URL for [file]: path only, never a key. */
    fun url(file: File): String = "jdbc:sqlite:file:" + file.absolutePath.replace('\\', '/')

    fun properties(key: DbKey): Properties {
        val cfg = SQLiteMCSqlCipherConfig.getV4Defaults()
        when (key) {
            is DbKey.Passphrase -> cfg.withKey(key.value)
            is DbKey.Raw -> {
                val b = key.bytes()
                try {
                    cfg.withRawUnsaltedKey(b)
                } finally {
                    b.fill(0)
                }
            }
        }
        return cfg.build().toProperties()
    }

    /** Opens one raw JDBC connection (callers close it). Exceptions are [redact]ed. */
    fun connect(file: File, key: DbKey): Connection = try {
        DriverManager.getConnection(url(file), properties(key))
    } catch (t: Throwable) {
        throw redact(t, key)
    }

    /** `PRAGMA rekey` value for [key] (SQL literal). Never log it. */
    internal fun rekeyLiteral(key: DbKey): String = when (key) {
        is DbKey.Passphrase -> "'" + key.value.replace("'", "''") + "'"
        is DbKey.Raw -> "\"x'" + key.hex() + "'\""
    }

    /**
     * Returns [t] unchanged when no secret of [keys] appears in its message chain; otherwise an
     * [IllegalStateException] whose message has every secret replaced by `<redacted>` (stack kept, cause dropped).
     */
    fun redact(t: Throwable, vararg keys: DbKey): Throwable {
        val secrets = keys.flatMap { secretsOf(it) }.filter { it.length >= 4 }
        if (secrets.isEmpty()) return t
        var leaked = false
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        while (cur != null && parts.size < 8) {
            var msg = "${cur::class.simpleName}: ${cur.message}"
            for (s in secrets) {
                if (msg.contains(s, ignoreCase = true)) {
                    leaked = true
                    msg = msg.replace(s, "<redacted>", ignoreCase = true)
                }
            }
            parts += msg
            cur = cur.cause
        }
        if (!leaked) return t
        return IllegalStateException("SQLCipher error (secret redacted): " + parts.joinToString(" <- ")).also {
            it.stackTrace = t.stackTrace
        }
    }

    private fun secretsOf(key: DbKey): List<String> = when (key) {
        is DbKey.Passphrase -> listOf(key.value, java.net.URLEncoder.encode(key.value, Charsets.UTF_8))
        is DbKey.Raw -> listOf(key.hex())
    }
}
