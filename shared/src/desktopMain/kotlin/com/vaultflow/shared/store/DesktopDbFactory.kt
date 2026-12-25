package com.vaultflow.shared.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Desktop SQLCipher-compatible driver via `io.github.willena:sqlite-jdbc`
 * (SQLite3MultipleCiphers, `org.xerial:sqlite-jdbc` excluded).
 *
 * Schema version is tracked via `PRAGMA user_version`:
 * - 0 -> `Schema.create(driver)` then set `PRAGMA user_version = Schema.version`
 * - `< Schema.version` -> `Schema.migrate(driver, current, Schema.version)` then update `user_version`
 * - `== Schema.version` -> open as-is (safe on reopen).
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
        // File DBs reuse idle connections: every SQLCipher open re-derives the key (~90 ms).
        val driver = if (url == JdbcSqliteDriver.IN_MEMORY) JdbcSqliteDriver(url) else PooledSqliteDriver(url)
        try {
            ensureSchemaVersion(driver)
        } catch (t: Throwable) {
            driver.close() // never leak a half-opened handle (Windows keeps the file locked)
            throw t
        }
        return driver
    }

    /** Opens an existing encrypted DB without re-running schema creation. */
    fun openExisting(file: File, passphrase: String = DEV_DB_PASSPHRASE): SqlDriver {
        val encodedKey = URLEncoder.encode(passphrase, StandardCharsets.UTF_8)
        val normalizedPath = file.absolutePath.replace('\\', '/')
        val url = "jdbc:sqlite:file:$normalizedPath?cipher=sqlcipher&legacy=4&key=$encodedKey"
        val driver = PooledSqliteDriver(url)
        try {
            ensureSchemaVersion(driver)
        } catch (t: Throwable) {
            driver.close() // never leak a half-opened handle (Windows keeps the file locked)
            throw t
        }
        return driver
    }

    /** Creates an in-memory DB initialized with [VaultFlowDatabase.Schema] (for tests). */
    fun createInMemoryDatabase(): VaultFlowDatabase =
        VaultFlowDatabase(createDriver(JdbcSqliteDriver.IN_MEMORY))

    private fun ensureSchemaVersion(driver: SqlDriver) {
        val currentVersion = driver.executeQuery(
            identifier = null,
            sql = "PRAGMA user_version",
            mapper = { cursor ->
                val v = if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L
                QueryResult.Value(v)
            },
            parameters = 0,
        ).value
        val targetVersion = VaultFlowDatabase.Schema.version
        when {
            currentVersion == 0L -> {
                VaultFlowDatabase.Schema.create(driver)
                driver.execute(null, "PRAGMA user_version = $targetVersion", 0)
            }
            currentVersion < targetVersion -> {
                // One transaction: a crash mid-migration rolls back ALTERs and user_version together,
                // so the next open re-runs a clean migration instead of hitting "duplicate column".
                // (A raw "BEGIN" is not honoured by the JDBC driver's auto-commit mode; use SQLDelight's Transacter.)
                VaultFlowDatabase(driver).transaction {
                    VaultFlowDatabase.Schema.migrate(driver, currentVersion, targetVersion)
                    driver.execute(null, "PRAGMA user_version = $targetVersion", 0)
                }
            }
        }
    }
}
