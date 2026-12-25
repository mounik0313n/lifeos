package com.vaultflow.shared.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver

data class DbProbeReport(
    val encryptedHeaderOk: Boolean,
    val fts5Ok: Boolean,
    val jsonOk: Boolean,
) {
    val allPassed: Boolean get() = encryptedHeaderOk && fts5Ok && jsonOk

    fun toLogLines(): List<String> = listOf(
        "SQLCIPHER_HEADER=${if (encryptedHeaderOk) "PASS" else "FAIL"}",
        "FTS5=${if (fts5Ok) "PASS" else "FAIL"}",
        "JSON=${if (jsonOk) "PASS" else "FAIL"}",
        "OVERALL=${if (allPassed) "PASS" else "FAIL"}",
    )
}

object DbProbe {
    private val PLAINTEXT_SQLITE_MAGIC = "SQLite format 3\u0000".encodeToByteArray()

    fun isEncryptedHeader(first16Bytes: ByteArray): Boolean {
        if (first16Bytes.size < PLAINTEXT_SQLITE_MAGIC.size) return false
        return !first16Bytes.copyOfRange(0, 16).contentEquals(PLAINTEXT_SQLITE_MAGIC)
    }

    fun runChecks(
        driver: SqlDriver,
        encryptedHeaderOk: Boolean,
    ): DbProbeReport {
        val db = VaultFlowDatabase(driver)
        val queries = db.vaultFlowQueries

        val fts5Ok = runCatching {
            val optEnabled = driver.executeQuery(
                identifier = null,
                sql = "SELECT sqlite_compileoption_used('ENABLE_FTS5')",
                mapper = { cursor ->
                    val v = if (cursor.next().value) cursor.getLong(0) else 0L
                    QueryResult.Value(v)
                },
                parameters = 0,
            ).value
            queries.insertItemFts("probe-1", "VaultFlow probe title", "synthetic encrypted search body")
            val matches = queries.searchItemsFts("encrypted").executeAsList()
            queries.deleteItemFtsById("probe-1")
            (optEnabled == 1L || matches.isNotEmpty()) && matches.any { it.id == "probe-1" }
        }.getOrDefault(false)

        val jsonOk = runCatching {
            val extracted = driver.executeQuery(
                identifier = null,
                sql = "SELECT json_extract(json_object('k', 'ok', 'n', 42), '\$.k')",
                mapper = { cursor ->
                    val v = if (cursor.next().value) cursor.getString(0) else null
                    QueryResult.Value(v)
                },
                parameters = 0,
            ).value
            extracted == "ok"
        }.getOrDefault(false)

        return DbProbeReport(
            encryptedHeaderOk = encryptedHeaderOk,
            fts5Ok = fts5Ok,
            jsonOk = jsonOk,
        )
    }
}
