package com.vaultflow.shared

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DEV_DB_PASSPHRASE
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse

/**
 * Migrations 2.sqm + 3.sqm (schema v2 → v4) on a populated file DB: every existing row survives,
 * `plan_blocks` gains `title`/`field_hlc`/`deleted` with defaults, and the new planning tables work.
 * The v2 shape is rebuilt explicitly (old `plan_blocks` columns, no planning tables, user_version 2).
 */
class DesktopDbMigrationTest {
    private fun userVersion(driver: SqlDriver): Long = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) },
        parameters = 0,
    ).value

    @Test
    fun v2DatabaseMigratesToLatestKeepingAllRows() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate.db"

            // Build a v2 database with real data.
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-1"), ItemSnapshot(kind = "task", title = "Survives migration"))), Actor.USER)
            val eventsBefore = store1.readAllRawEvents().size
            for (t in listOf("fixed_events", "checkins", "plan_days", "plan_blocks")) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(
                null,
                "CREATE TABLE plan_blocks (id TEXT PRIMARY KEY NOT NULL, day TEXT NOT NULL, start_at INTEGER NOT NULL, " +
                    "end_at INTEGER NOT NULL, item_id TEXT, kind TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, reason TEXT)",
                0,
            )
            d1.execute(null, "INSERT INTO plan_blocks VALUES ('old-b', '2026-12-24', 1, 2, 'keep-1', 'task', 1, 'legacy')", 0)
            // v2 action_queue shape (no field_hlc; added by 3.sqm).
            d1.execute(null, "DROP TABLE action_queue", 0)
            d1.execute(
                null,
                "CREATE TABLE action_queue (id TEXT PRIMARY KEY NOT NULL, run_id TEXT NOT NULL, plan_step TEXT NOT NULL, tool TEXT NOT NULL, " +
                    "args TEXT NOT NULL, caps TEXT NOT NULL, diff TEXT NOT NULL, risk TEXT NOT NULL, status TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, decided_at INTEGER, expires_at INTEGER NOT NULL)",
                0,
            )
            d1.execute(null, "INSERT INTO action_queue VALUES ('old-a', 'r1', 's1', 'reschedule', '{}', '[\"USER\"]', 'd', 'MEDIUM', 'needs_approval', 5, NULL, 9)", 0)
            d1.execute(null, "PRAGMA user_version = 2", 0)
            d1.close()

            // Reopen → factory migrates 2 → 3.
            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                assertEquals(4L, VaultFlowDatabase.Schema.version)
                val db = VaultFlowDatabase(d2)
                val q = db.vaultFlowQueries
                assertEquals("Survives migration", q.selectItemById("keep-1").executeAsOne().title)
                val old = q.selectPlanBlockById("old-b").executeAsOne()
                assertEquals(listOf("2026-12-24", "keep-1", "legacy", "", "{}"), listOf(old.day, old.item_id, old.reason, old.title, old.field_hlc))
                assertEquals(1L, old.locked)
                assertEquals(0L, old.deleted)
                val oldAction = q.selectActionQueueById("old-a").executeAsOne()
                assertEquals(listOf("needs_approval", "{}"), listOf(oldAction.status, oldAction.field_hlc))

                // New tables accept event-sourced writes.
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents().size)
                store2.append(
                    listOf(
                        Command.ProposePlan("2026-12-25", "manual", listOf(PlanBlockSnapshot("plan:2026-12-25:keep-1", "2026-12-25", 10, 20, "keep-1", "task", "Survives migration")), emptyList(), emptyList()),
                        Command.RecordCheckin(Id("ck-1"), "energy", 4, 1_798_000_100_000L),
                    ),
                    Actor.USER,
                )
                assertEquals(1, q.selectActivePlanBlocksForDay("2026-12-25").executeAsList().size)
                assertEquals(1, q.selectAllCheckins().executeAsList().size)
                assertEquals(1, q.selectAllPlanDays().executeAsList().size)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
    @Test
    fun failedMigrationRollsBackCompletely() = runBlockingTest {
        // Audit #21: migrations used to run outside a transaction; a failure half-way left the DB unopenable.
        val dir = createTempDirectory("vf-desk-migrate-fail-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "broken.db"
            val d1 = factory.createDriver(name)
            for (t in listOf("fixed_events", "checkins", "plan_days", "plan_blocks")) d1.execute(null, "DROP TABLE $t", 0)
            // v2 shape, but with `field_hlc` already present: 2.sqm's first ALTER succeeds, a later one fails.
            d1.execute(
                null,
                "CREATE TABLE plan_blocks (id TEXT PRIMARY KEY NOT NULL, day TEXT NOT NULL, start_at INTEGER NOT NULL, " +
                    "end_at INTEGER NOT NULL, item_id TEXT, kind TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, reason TEXT, " +
                    "field_hlc TEXT NOT NULL DEFAULT '{}')",
                0,
            )
            d1.execute(null, "PRAGMA user_version = 2", 0)
            d1.close()

            assertFails { factory.createDriver(name).close() }

            // Raw open (no migration) to inspect what the failed attempt left behind.
            val key = java.net.URLEncoder.encode(DEV_DB_PASSPHRASE, Charsets.UTF_8)
            val path = java.io.File(dir, name).absolutePath.replace('\\', '/')
            val d2 = JdbcSqliteDriver("jdbc:sqlite:file:$path?cipher=sqlcipher&legacy=4&key=$key")
            try {
                assertEquals(2L, userVersion(d2), "user_version must stay 2 after a failed migration")
                val cols = d2.executeQuery(
                    identifier = null,
                    sql = "PRAGMA table_info(plan_blocks)",
                    mapper = { c ->
                        val out = mutableListOf<String>()
                        while (c.next().value) out += c.getString(1).orEmpty()
                        QueryResult.Value(out)
                    },
                    parameters = 0,
                ).value
                assertFalse("title" in cols, "the ALTER that succeeded before the failure must be rolled back: $cols")
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
