package com.vaultflow.shared.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.events.ChainVerificationResult
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import kotlinx.serialization.json.JsonPrimitive

data class EventStoreProbeReport(
    val appendOk: Boolean,
    val undoRedoKeepsEditOk: Boolean,
    val replayEqualsLiveOk: Boolean,
    val chainVerifyOk: Boolean,
)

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

    /**
     * Runs synthetic EventStore checks against [db] for the Android debug probe.
     * Leaves the created & edited item (`probe-item-1`, title `"Edited"`) in [db] so the caller
     * can close + reopen the database and assert persistence (`REOPEN_KEEPS_DATA`).
     */
    suspend fun runEventStoreChecks(
        db: VaultFlowDatabase,
        node: String = "phone01",
    ): EventStoreProbeReport {
        var clock = 1_798_000_000_000L
        val store = EventStore(db, node = node, clockNowMs = { ++clock })
        val itemId = Id("probe-item-1")

        val createEv = runCatching {
            val res = store.append(
                listOf(Command.CreateItem(itemId, ItemSnapshot(kind = "task", title = "Original", body = "probe body"))),
                Actor.USER,
            ).single()
            (res as? AppendOutcome.Applied)?.event
        }.getOrNull()

        val editOk = createEv != null && runCatching {
            val res = store.append(
                listOf(
                    Command.UpdateItem(
                        itemId = itemId,
                        changes = mapOf("title" to FieldChange(JsonPrimitive("Original"), JsonPrimitive("Edited"))),
                    ),
                ),
                Actor.USER,
            ).single()
            res is AppendOutcome.Applied
        }.getOrDefault(false)

        val appendOk = createEv != null && editOk

        val undoRedoOk = if (createEv != null && editOk) {
            runCatching {
                val undoRes = store.append(listOf(Command.Undo(createEv.id)), Actor.USER).single()
                val undoEv = (undoRes as? AppendOutcome.Applied)?.event ?: return@runCatching false
                val redoRes = store.append(listOf(Command.Undo(undoEv.id)), Actor.USER).single()
                val row = db.vaultFlowQueries.selectItemById(itemId.value).executeAsOneOrNull()
                redoRes is AppendOutcome.Applied && row != null && row.deleted == 0L && row.title == "Edited"
            }.getOrDefault(false)
        } else {
            false
        }

        val replayOk = runCatching {
            val liveItems = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            val liveFts = db.vaultFlowQueries.searchItemsFts("probe").executeAsList()
            val liveReminders = db.vaultFlowQueries.selectAllReminders().executeAsList()
            store.rebuildProjections()
            val replayItems = db.vaultFlowQueries.selectAllNonPlaceholderItems().executeAsList()
            val replayFts = db.vaultFlowQueries.searchItemsFts("probe").executeAsList()
            val replayReminders = db.vaultFlowQueries.selectAllReminders().executeAsList()
            liveItems == replayItems && liveFts == replayFts && liveReminders == replayReminders
        }.getOrDefault(false)

        val chainOk = runCatching {
            store.verifyHashChain() is ChainVerificationResult.Valid
        }.getOrDefault(false)

        return EventStoreProbeReport(
            appendOk = appendOk,
            undoRedoKeepsEditOk = undoRedoOk,
            replayEqualsLiveOk = replayOk,
            chainVerifyOk = chainOk,
        )
    }
}
