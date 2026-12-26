package com.vaultflow.shared.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File

/**
 * Desktop SQLCipher-compatible driver via `io.github.willena:sqlite-jdbc`
 * (SQLite3MultipleCiphers, `org.xerial:sqlite-jdbc` excluded).
 *
 * Schema version is tracked via `PRAGMA user_version`:
 * - 0 -> `Schema.create(driver)` then set `PRAGMA user_version = Schema.version`
 * - `< Schema.version` -> `Schema.migrate(driver, current, Schema.version)` then update `user_version`
 * - `== Schema.version` -> open as-is (safe on reopen).
 *
 * H1: the key is passed in connection properties ([SqlCipherKeys]), never in the JDBC URL. Callers pick
 * the key: the String overloads keep the Slice 2 dev-passphrase behaviour (tests, selftests, 9b restore
 * drills); the Desk composition root passes the DPAPI-wrapped [DbKey.Raw] (see `DbKeyMigration`).
 */
class DesktopDbFactory(
    private val baseDir: File? = null,
) : DbFactory {

    override fun createDriver(dbName: String, passphrase: String): SqlDriver =
        createDriver(dbName, DbKey.Passphrase(passphrase))

    /** Opens (creating if needed) [dbName] under [baseDir] with [key]. */
    fun createDriver(dbName: String, key: DbKey): SqlDriver {
        if (dbName == JdbcSqliteDriver.IN_MEMORY) {
            return JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { ensureSchemaVersion(it) }
        }
        val file = if (baseDir != null) File(baseDir, dbName) else File(dbName)
        file.parentFile?.mkdirs()
        return openFile(file, key)
    }

    /** Opens an existing encrypted DB without re-running schema creation. */
    fun openExisting(file: File, passphrase: String = DEV_DB_PASSPHRASE): SqlDriver =
        openExisting(file, DbKey.Passphrase(passphrase))

    /** Same as [openExisting] with an explicit [key] (H1 raw key or a passphrase). */
    fun openExisting(file: File, key: DbKey): SqlDriver = openFile(file, key)

    private fun openFile(file: File, key: DbKey): SqlDriver {
        // File DBs reuse idle connections: with a passphrase every SQLCipher open re-derives the key (~90 ms).
        val driver = PooledSqliteDriver(SqlCipherKeys.url(file), SqlCipherKeys.properties(key))
        try {
            ensureSchemaVersion(driver)
        } catch (t: Throwable) {
            driver.close() // never leak a half-opened handle (Windows keeps the file locked)
            throw SqlCipherKeys.redact(t, key)
        }
        return driver
    }

    /** What the last migration through this factory repaired (null = no migration ran). */
    @Volatile
    var lastSchemaReport: SchemaRepair.Report? = null
        private set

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
                    // Tolerant migrations + presence check: a renumbered dev build's skipped tables are applied.
                    val schema = RepairingSchema(VaultFlowDatabase.Schema)
                    schema.migrate(driver, currentVersion, targetVersion)
                    lastSchemaReport = schema.lastReport
                    driver.execute(null, "PRAGMA user_version = $targetVersion", 0)
                }
            }
        }
    }
}
