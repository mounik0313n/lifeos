package com.vaultflow.shared.store

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Desktop SQLCipher-compatible driver via `io.github.willena:sqlite-jdbc`
 * (SQLite3MultipleCiphers, `org.xerial:sqlite-jdbc` excluded).
 *
 * NOTE: Key-in-URL is used for Slice 2 dev passphrase only; H1 must migrate to `PRAGMA key`.
 */
class DesktopDbFactory(
    private val baseDir: File? = null,
) : DbFactory {

    override fun createDriver(dbName: String, passphrase: String): SqlDriver {
        val url = if (dbName == JdbcSqliteDriver.IN_MEMORY) {
            JdbcSqliteDriver.IN_MEMORY
        } else {
            val file = if (baseDir != null) File(baseDir, dbName) else File(dbName)
            file.parentFile?.mkdirs()
            val encodedKey = URLEncoder.encode(passphrase, StandardCharsets.UTF_8)
            val normalizedPath = file.absolutePath.replace('\\', '/')
            "jdbc:sqlite:file:$normalizedPath?cipher=sqlcipher&legacy=4&key=$encodedKey"
        }
        val driver = JdbcSqliteDriver(url)
        VaultFlowDatabase.Schema.create(driver)
        return driver
    }

    /** Opens an existing encrypted DB without re-running schema creation. */
    fun openExisting(file: File, passphrase: String = DEV_DB_PASSPHRASE): SqlDriver {
        val encodedKey = URLEncoder.encode(passphrase, StandardCharsets.UTF_8)
        val normalizedPath = file.absolutePath.replace('\\', '/')
        val url = "jdbc:sqlite:file:$normalizedPath?cipher=sqlcipher&legacy=4&key=$encodedKey"
        return JdbcSqliteDriver(url)
    }

    /** Creates an in-memory DB initialized with [VaultFlowDatabase.Schema] (for tests). */
    fun createInMemoryDatabase(): VaultFlowDatabase =
        VaultFlowDatabase(createDriver(JdbcSqliteDriver.IN_MEMORY))
}
