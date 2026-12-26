package com.vaultflow.shared.store

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter

/**
 * Upgrade robustness (phone audit 2026-12-26). Migration files were renumbered on 2026-12-25 while branches
 * merged (9c self-update 8 → 9, 7b sync 10 + a comment-only 11 placeholder, three parallel 3.sqm). A debug
 * build from that day can leave a DB whose `user_version` claims a migration that never created its tables,
 * so the next upgrade SKIPS it, or re-runs an ALTER that already happened ("duplicate column").
 *
 * [RepairingSchema] wraps the generated schema for every platform driver:
 *  - migrations run through [TolerantMigrationDriver]: a CREATE that already exists or an ADD COLUMN that
 *    already happened is skipped instead of failing the whole upgrade;
 *  - after migrating, [SchemaRepair.repair] compares the DB with the target schema by table/index presence
 *    and columns and applies only what is missing (tables, virtual tables, indexes, columns). Never drops.
 * Runs inside the platform's migration transaction, so it is all-or-nothing with `user_version`.
 */
class RepairingSchema(
    private val delegate: SqlSchema<QueryResult.Value<Unit>>,
) : SqlSchema<QueryResult.Value<Unit>> {
    /** What the last [migrate] repaired (null = no migration ran in this process). */
    var lastReport: SchemaRepair.Report? = null
        private set

    override val version: Long get() = delegate.version

    override fun create(driver: SqlDriver): QueryResult.Value<Unit> = delegate.create(driver)

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.Value<Unit> {
        val tolerant = TolerantMigrationDriver(driver)
        delegate.migrate(tolerant, oldVersion, newVersion, *callbacks)
        lastReport = SchemaRepair.repair(driver, delegate).copy(skippedStatements = tolerant.skipped)
        return QueryResult.Unit
    }
}

object SchemaRepair {
    data class Report(
        val createdTables: List<String> = emptyList(),
        val createdIndexes: List<String> = emptyList(),
        val addedColumns: List<String> = emptyList(),
        val skippedStatements: Int = 0,
    ) {
        val repaired: Int get() = createdTables.size + createdIndexes.size + addedColumns.size

        /** Names and counts only (schema object names, never row content). */
        fun counts(): String = "repaired=$repaired tables=${createdTables.size} indexes=${createdIndexes.size} " +
            "columns=${addedColumns.size} skipped=$skippedStatements"
    }

    private val CREATE_TABLE = Regex("""^\s*CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"]?(\w+)[`"]?\s*\(""", RegexOption.IGNORE_CASE)
    private val CREATE_VIRTUAL = Regex("""^\s*CREATE\s+VIRTUAL\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"]?(\w+)""", RegexOption.IGNORE_CASE)
    private val CREATE_INDEX = Regex("""^\s*CREATE\s+(UNIQUE\s+)?INDEX\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"]?(\w+)[`"]?\s+ON\s+[`"]?(\w+)""", RegexOption.IGNORE_CASE)
    private val CREATE_OTHER = Regex("""^\s*CREATE\s+(?:TEMP\s+|TEMPORARY\s+)?(TRIGGER|VIEW)\s+(?:IF\s+NOT\s+EXISTS\s+)?[`"]?(\w+)""", RegexOption.IGNORE_CASE)
    private val INSERT_INTO = Regex("""^\s*INSERT\s+(?:OR\s+\w+\s+)?INTO\s+[`"]?(\w+)""", RegexOption.IGNORE_CASE)
    private const val REF = "__vf_schema_ref"

    /** The target schema's statements, in creation order (recorded, never executed). */
    fun targetStatements(schema: SqlSchema<QueryResult.Value<Unit>>): List<String> =
        RecordingDriver().also { schema.create(it) }.statements

    /** Applies whatever [schema] defines that [driver]'s DB lacks. Idempotent; a clean DB gets an empty report. */
    fun repair(driver: SqlDriver, schema: SqlSchema<QueryResult.Value<Unit>>): Report {
        val existing = objectNames(driver)
        val tables = mutableListOf<String>()
        val indexes = mutableListOf<String>()
        val columns = mutableListOf<String>()
        val created = mutableSetOf<String>()
        for (sql in targetStatements(schema)) {
            val t = CREATE_TABLE.find(sql)
            val v = CREATE_VIRTUAL.find(sql)
            val i = CREATE_INDEX.find(sql)
            val o = CREATE_OTHER.find(sql)
            val ins = INSERT_INTO.find(sql)
            when {
                v != null -> v.groupValues[1].let { name ->
                    if (name !in existing) { driver.execute(null, sql, 0); tables += name; created += name }
                }
                t != null -> t.groupValues[1].let { name ->
                    if (name !in existing) {
                        driver.execute(null, sql, 0)
                        tables += name
                        created += name
                    } else {
                        columns += addMissingColumns(driver, name, sql, t.range.last)
                    }
                }
                i != null -> i.groupValues[2].let { name ->
                    // A UNIQUE index can fail on rows written by an older shape: skip it rather than brick the vault.
                    if (name !in existing && runCatching { driver.execute(null, sql, 0) }.isSuccess) indexes += name
                }
                o != null -> o.groupValues[2].let { name ->
                    if (name !in existing) runCatching { driver.execute(null, sql, 0) }
                }
                ins != null -> if (ins.groupValues[1] in created) driver.execute(null, sql, 0) // seed rows of a new table
            }
        }
        return Report(tables, indexes, columns)
    }

    /** Builds the target shape as a TEMP table, then ADDs every column the real table lacks. */
    private fun addMissingColumns(driver: SqlDriver, table: String, sql: String, openParen: Int): List<String> {
        val refSql = "CREATE TEMP TABLE $REF (" + sql.substring(openParen + 1)
        if (runCatching { driver.execute(null, "DROP TABLE IF EXISTS temp.$REF", 0); driver.execute(null, refSql, 0) }.isFailure) {
            return emptyList()
        }
        try {
            val have = columnsOf(driver, "main", table).map { it.name.lowercase() }.toSet()
            val added = mutableListOf<String>()
            for (c in columnsOf(driver, "temp", REF)) {
                if (c.name.lowercase() in have || c.pk) continue // a missing PRIMARY KEY column cannot be added in place
                val def = buildString {
                    append("ALTER TABLE ").append(table).append(" ADD COLUMN ").append(c.name)
                    if (c.type.isNotBlank()) append(' ').append(c.type)
                    // NOT NULL needs a default on ADD COLUMN; without one the column is added nullable.
                    if (c.default != null) {
                        if (c.notNull) append(" NOT NULL")
                        append(" DEFAULT ").append(c.default)
                    }
                }
                driver.execute(null, def, 0)
                added += "$table.${c.name}"
            }
            return added
        } finally {
            driver.execute(null, "DROP TABLE IF EXISTS temp.$REF", 0)
        }
    }

    private data class Column(val name: String, val type: String, val notNull: Boolean, val default: String?, val pk: Boolean)

    private fun columnsOf(driver: SqlDriver, schemaName: String, table: String): List<Column> = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA $schemaName.table_info($table)",
        mapper = { c: SqlCursor ->
            val out = mutableListOf<Column>()
            while (c.next().value) {
                out += Column(
                    name = c.getString(1).orEmpty(),
                    type = c.getString(2).orEmpty(),
                    notNull = (c.getLong(3) ?: 0L) != 0L,
                    default = c.getString(4),
                    pk = (c.getLong(5) ?: 0L) != 0L,
                )
            }
            QueryResult.Value(out.toList())
        },
        parameters = 0,
    ).value

    private fun objectNames(driver: SqlDriver): Set<String> = driver.executeQuery(
        identifier = null,
        sql = "SELECT name FROM sqlite_master WHERE type IN ('table', 'index', 'view', 'trigger')",
        mapper = { c: SqlCursor ->
            val out = mutableSetOf<String>()
            while (c.next().value) c.getString(0)?.let { out += it }
            QueryResult.Value(out.toSet())
        },
        parameters = 0,
    ).value
}

/** `PRAGMA user_version` (also forces a lazily-opening driver, e.g. Android's, to open and migrate now). */
fun SqlDriver.userVersion(): Long = executeQuery(
    identifier = null,
    sql = "PRAGMA user_version",
    mapper = { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) },
    parameters = 0,
).value

/** Migration-time driver: skips a CREATE that already exists and an ADD COLUMN that already happened. */
internal class TolerantMigrationDriver(private val d: SqlDriver) : SqlDriver by d {
    var skipped: Int = 0
        private set

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = try {
        d.execute(identifier, sql, parameters, binders)
    } catch (e: Exception) {
        if (!isAlreadyApplied(sql, e)) throw e
        skipped++
        QueryResult.Value(0L)
    }

    private fun isAlreadyApplied(sql: String, e: Exception): Boolean {
        val msg = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString(" ").lowercase()
        val head = sql.trimStart().take(40).uppercase()
        return (head.startsWith("CREATE") && "already exists" in msg) ||
            (head.startsWith("ALTER TABLE") && "duplicate column" in msg)
    }
}

/** Records the statements [SqlSchema.create] would run; executes nothing. */
private class RecordingDriver : SqlDriver {
    val statements = mutableListOf<String>()

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        statements += sql
        return QueryResult.Value(0L)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = throw UnsupportedOperationException("schema recording runs no queries")

    override fun newTransaction(): QueryResult<Transacter.Transaction> = throw UnsupportedOperationException("schema recording")
    override fun currentTransaction(): Transacter.Transaction? = null
    override fun addListener(vararg queryKeys: String, listener: Query.Listener) = Unit
    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) = Unit
    override fun notifyListeners(vararg queryKeys: String) = Unit
    override fun close() = Unit
}
