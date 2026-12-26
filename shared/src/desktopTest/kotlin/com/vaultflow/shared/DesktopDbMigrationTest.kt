package com.vaultflow.shared

import kotlin.test.assertFalse
import kotlin.test.assertFails
import com.vaultflow.shared.store.DEV_DB_PASSPHRASE
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.MemoryCommand
import com.vaultflow.shared.events.EpisodeRecordedPayload
import com.vaultflow.shared.events.SUMMARIZER_DETERMINISTIC
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.RecordLedgerEntryCommand
import com.vaultflow.shared.events.LedgerEntryRecordedPayload
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Migrations 2.sqm (v2 → v3), 3.sqm (v3 → v4, Slice 5a) and 4.sqm (v4 → v5, Slice 8c) on a populated file DB:
 * every existing row survives, `plan_blocks` gains `title`/`field_hlc`/`deleted` with defaults, `action_queue`
 * gains `field_hlc`, and the new planning tables (incl. goals / projects / habits / habit_checkins /
 * plan_block_progress) accept event-sourced writes.
 * The v2 shape is rebuilt explicitly (old `plan_blocks` columns, no planning tables, user_version 2).
 * 5.sqm (v5 → v6, Slice 6) adds `signals`, `local_nudges`, `local_nudge_mutes` and the `ev_saga`
 * index; every older shape here also lacks the Slice 6 tables, so each test runs it too.
 * 6.sqm (v6 → v7, Slice 9a) adds `local_vec_map`, `local_reflex_heads`, `local_reflex_log` and the synced
 * `clarify_cards` read model (CREATE IF NOT EXISTS only).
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
            for (t in listOf("fixed_events", "checkins", "plan_days", "plan_blocks") + SLICE_5A_TABLES + SLICE_6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(
                null,
                "CREATE TABLE plan_blocks (id TEXT PRIMARY KEY NOT NULL, day TEXT NOT NULL, start_at INTEGER NOT NULL, " +
                    "end_at INTEGER NOT NULL, item_id TEXT, kind TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, reason TEXT)",
                0,
            )
            d1.execute(null, "INSERT INTO plan_blocks VALUES ('old-b', '2026-12-24', 1, 2, 'keep-1', 'task', 1, 'legacy')", 0)
            // v2 action_queue shape (no field_hlc; added by 4.sqm).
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
                assertEquals(EXPECTED_SCHEMA_VERSION, VaultFlowDatabase.Schema.version)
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
                assertSlice5aTablesWork(db, store2)
                assertSlice6TablesWork(db, store2)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v3DatabaseMigratesToV4KeepingAllRows() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate4-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate4.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(
                listOf(
                    Command.CreateItem(Id("keep-4"), ItemSnapshot(kind = "task", title = "Survives v4")),
                    Command.ProposePlan("2026-12-25", "manual", listOf(PlanBlockSnapshot("plan:2026-12-25:keep-4", "2026-12-25", 10, 20, "keep-4", "task", "Survives v4")), emptyList(), emptyList()),
                ),
                Actor.USER,
            )
            val eventsBefore = store1.readAllRawEvents().size
            for (t in SLICE_5A_TABLES + SLICE_6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            downgradeActionQueueToV4(d1)
            d1.execute(null, "PRAGMA user_version = 3", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v4", db.vaultFlowQueries.selectItemById("keep-4").executeAsOne().title)
                assertEquals(1, db.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-25").executeAsList().size)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents().size)
                assertSlice5aTablesWork(db, store2)
                assertSlice6TablesWork(db, store2)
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
            // v2 shape, but with `field_hlc` already present: 2.sqm's first ALTER succeeds, a later migration fails.
            d1.execute(
                null,
                "CREATE TABLE plan_blocks (id TEXT PRIMARY KEY NOT NULL, day TEXT NOT NULL, start_at INTEGER NOT NULL, " +
                    "end_at INTEGER NOT NULL, item_id TEXT, kind TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, reason TEXT, " +
                    "field_hlc TEXT NOT NULL DEFAULT '{}')",
                0,
            )
            // A re-applied ADD COLUMN is now skipped (SchemaRepair), so the hard failure comes later: 4.sqm's ALTER
            // on `action_queue`, made a VIEW here ("cannot add a column to a view"), after 2.sqm's ALTERs succeeded.
            d1.execute(null, "DROP TABLE action_queue", 0)
            d1.execute(null, "CREATE VIEW action_queue AS SELECT 1 AS id", 0)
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

    @Test
    fun v4DatabaseMigratesToV5KeepingActionQueueRows() = runBlockingTest {
        // Slice 8c 4.sqm: action_queue gains field_hlc (status LWW by HLC); queued rows survive.
        val dir = createTempDirectory("vf-desk-migrate5-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate5.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(
                listOf(
                    Command.CreateItem(Id("keep-5"), ItemSnapshot(kind = "task", title = "Survives v5")),
                    Command.QueueAction(Id("act-5"), "run-5", "s1", "archive_item", "{\"id\":\"keep-5\"}", "archive_item(id=keep-5)", "HIGH", 1_798_172_800_000L, listOf(CapSource.USER)),
                ),
                Actor.USER,
            )
            val eventsBefore = store1.readAllRawEvents().size
            downgradeActionQueueToV4(d1)
            for (t in SLICE_6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 4", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                val row = db.vaultFlowQueries.selectActionQueueById("act-5").executeAsOne()
                assertEquals(listOf("needs_approval", "{}", "archive_item"), listOf(row.status, row.field_hlc, row.tool))
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents().size)
                store2.append(listOf(Command.DecideAction(Id("act-5"), "rejected")), Actor.USER)
                assertEquals("rejected", db.vaultFlowQueries.selectActionQueueById("act-5").executeAsOne().status)
                assertEquals("Survives v5", db.vaultFlowQueries.selectItemById("keep-5").executeAsOne().title)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v5DatabaseMigratesToV6KeepingAllRowsAndAddsSignals() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate6-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate6.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(
                listOf(
                    Command.CreateItem(Id("keep-6"), ItemSnapshot(kind = "task", title = "Survives v6")),
                    Command.ProposePlan("2026-12-25", "manual", listOf(PlanBlockSnapshot("plan:2026-12-25:keep-6", "2026-12-25", 10, 20, "keep-6", "task")), emptyList(), emptyList()),
                    GoalsCommand.CreateGoal(Id("g-6"), GoalSnapshot("Kept goal")),
                    Command.QueueAction(Id("act-6"), "run-6", "s1", "archive_item", "{\"id\":\"keep-6\"}", "archive_item(id=keep-6)", "HIGH", 1_798_172_800_000L, listOf(CapSource.USER)),
                ),
                Actor.USER,
            )
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE_6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "DROP INDEX ev_saga", 0)
            d1.execute(null, "PRAGMA user_version = 5", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v6", db.vaultFlowQueries.selectItemById("keep-6").executeAsOne().title)
                assertEquals(1, db.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-25").executeAsList().size)
                assertEquals(1, db.goalsQueries.selectVisibleGoals().executeAsList().size)
                assertEquals("needs_approval", db.vaultFlowQueries.selectActionQueueById("act-6").executeAsOne().status)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                assertSlice6TablesWork(db, store2)
                // Signals are a rebuildable read model; the device-local budget is not wiped.
                store2.rebuildProjections()
                assertEquals(1, db.workQueries.selectAllSignals().executeAsList().size)
                assertEquals(1L, db.workQueries.countNudgesForDay("2026-12-25").executeAsOne())
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v6DatabaseMigratesToV7KeepingAllRowsAndAddsRetrievalTables() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate7-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate7.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(
                listOf(
                    Command.CreateItem(Id("keep-7"), ItemSnapshot(kind = "task", title = "Survives v7")),
                    GoalsCommand.CreateGoal(Id("g-7"), GoalSnapshot("Kept goal 7")),
                ),
                Actor.USER,
            )
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE_9A_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 6", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v7", db.vaultFlowQueries.selectItemById("keep-7").executeAsOne().title)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                // Device-local tables accept rows; synced clarify_cards is event-sourced and rebuildable.
                db.retrievalQueries.upsertVec("item", "keep-7", "m@256", 1L, "h", byteArrayOf(0, 0, -128, 63), 1L)
                db.retrievalQueries.upsertReflexHead("kind", "hash1024", 1L, "[\"task\"]", byteArrayOf(0, 0, 0, 0), 1.0, 0.97, 0.7, "{}", 1L)
                db.retrievalQueries.insertReflexLog("0123456789abcdef", "kind", 0.5, "fallback", 1L, 1L)
                store2.append(
                    listOf(com.vaultflow.shared.store.ClarifyCommand.Request(Id("cc-7"), "keep-7", "kind", "Is this a task, a note or a reminder?", listOf("task", "note"))),
                    Actor.USER,
                )
                assertEquals(1, db.retrievalQueries.selectOpenClarifyCards().executeAsList().size)
                store2.rebuildProjections()
                assertEquals(1, db.retrievalQueries.selectOpenClarifyCards().executeAsList().size, "clarify_cards rebuilt from events")
                assertEquals(1L, db.retrievalQueries.countVecForModel("item", "m@256").executeAsOne(), "local_vec_map survives rebuild")
                assertEquals(1L, db.retrievalQueries.countReflexLog().executeAsOne(), "local_reflex_log survives rebuild")
                assertEquals(1, db.retrievalQueries.selectAllReflexHeads().executeAsList().size, "local_reflex_heads survives rebuild")
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v7DatabaseMigratesToV8KeepingAllRowsAndAddsMemoryAndNightTables() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate8-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate8.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-8"), ItemSnapshot(kind = "task", title = "Survives v8"))), Actor.USER)
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE_9B_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 7", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v8", db.vaultFlowQueries.selectItemById("keep-8").executeAsOne().title)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                store2.append(
                    listOf(
                        MemoryCommand.RecordEpisode(
                            Id("ep-migrate"),
                            EpisodeRecordedPayload("2026-12-25", "[auto] synthetic", listOf("keep-8"), listOf("keep-8"), 0.5, summarizer = SUMMARIZER_DETERMINISTIC),
                            listOf(CapSource.USER),
                        ),
                    ),
                    Actor.SYSTEM,
                )
                assertEquals(1, db.memoryQueries.selectVisibleEpisodes().executeAsList().size)
                db.nightQueries.insertNightRunIfAbsent("night:2026-12-25", "2026-12-25", "selftest", 1_798_000_200_000L)
                db.nightQueries.upsertMorningPack("2026-12-26", 1_798_000_300_000L, "lite", "[]")
                // Episodes are a rebuildable read model; device-local night tables are never wiped.
                store2.rebuildProjections()
                assertEquals(1, db.memoryQueries.selectVisibleEpisodes().executeAsList().size)
                assertEquals("lite", db.nightQueries.selectMorningPack("2026-12-26").executeAsOne().kind)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v8DatabaseMigratesToV9KeepingAllRowsAndAddsPlanDrafts() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate10-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate10.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-9"), ItemSnapshot(kind = "task", title = "Survives v9"))), Actor.USER)
            val eventsBefore = store1.readAllRawEvents()
            d1.execute(null, "DROP TABLE plan_drafts", 0)
            d1.execute(null, "PRAGMA user_version = 8", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v9", db.vaultFlowQueries.selectItemById("keep-9").executeAsOne().title)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                store2.append(
                    listOf(
                        com.vaultflow.shared.store.BrainToolCommand.ProposeDraft(
                            Id("draft-9"),
                            com.vaultflow.shared.events.PlanDraftSnapshot(
                                "2026-12-25", "day",
                                listOf(PlanBlockSnapshot("plan:2026-12-25:keep-9", "2026-12-25", 1_798_000_200_000L, 1_798_002_000_000L, "keep-9", "task")),
                            ),
                            listOf(CapSource.USER),
                        ),
                    ),
                    Actor.USER,
                )
                assertEquals(1, db.brainToolsQueries.selectOpenPlanDraftsFromDay("2026-12-25").executeAsList().size)
                store2.rebuildProjections()
                assertEquals(1, db.brainToolsQueries.selectOpenPlanDraftsFromDay("2026-12-25").executeAsList().size, "plan_drafts rebuilt from events")
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v9DatabaseMigratesToLatestKeepingAllRowsAndAddsSelfUpdateTables() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate9c-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate9c.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-9c"), ItemSnapshot(kind = "task", title = "Survives v9c"))), Actor.USER)
            VaultFlowDatabase(d1).retrievalQueries.upsertReflexHead("kind", "hash1024", 3L, "[\"task\"]", byteArrayOf(0, 0, 0, 0), 1.0, 0.97, 0.7, "{}", 1L)
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE_9C_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 9", 0) // 8d (8.sqm) applied, 9c (9.sqm) not yet
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(VaultFlowDatabase.Schema.version, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v9c", db.vaultFlowQueries.selectItemById("keep-9c").executeAsOne().title)
                assertEquals(3L, db.retrievalQueries.selectAllReflexHeads().executeAsList().single().version, "9a device-local heads kept")
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                val sq = db.selfUpdateQueries
                sq.upsertBrainBlob("h1", byteArrayOf(1, 2), 1L)
                sq.insertShadowLog("v-8", "hash", 1L, 1L, 10L, 1L)
                sq.upsertAgentRequest("hash", "synthetic", "[\"USER\"]", 1L)
                sq.upsertEvalCase("rej:a", "regression:planner", "a", "not_reproduced", "rej", 1L)
                sq.upsertEvalBaseline("golden:k", "[]", 5L, 1L, 1L)
                store2.append(
                    listOf(
                        com.vaultflow.shared.store.SelfUpdateCommand.Propose(
                            Id("v-8"),
                            com.vaultflow.shared.events.BrainVersionProposedPayload("planner_prompt", "planner", "*", null, "h", "{}", "owner_edit", "pending", "candidate"),
                        ),
                        com.vaultflow.shared.store.SelfUpdateCommand.ChangeStage(Id("v-8"), "candidate", "rejected", "gates_fail:golden"),
                    ),
                    Actor.USER,
                )
                assertEquals("rejected", sq.selectBrainVersionById("v-8").executeAsOne().stage)
                store2.rebuildProjections()
                assertEquals("rejected", sq.selectBrainVersionById("v-8").executeAsOne().stage, "brain_versions rebuilt from events")
                assertEquals(1, sq.selectAllStageHistory().executeAsList().size)
                assertEquals(1L, sq.selectShadowStats("v-8").executeAsOne().n, "local_shadow_log survives rebuild")
                assertEquals("synthetic", sq.selectAgentRequest("hash").executeAsOne().request)
                assertEquals(1L, sq.countEvalCasesOfSuite("regression:planner").executeAsOne())
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun previousVersionMigratesToLatestKeepingAllRowsAndAddsSyncTables() = runBlockingTest {
        // Slice 7b: local_sync_identity + local_sync_peer_secrets (device-local, additive).
        val dir = createTempDirectory("vf-desk-migrate-sync-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate-sync.db"
            val d1 = factory.createDriver(name)
            val db1 = VaultFlowDatabase(d1)
            val store1 = EventStore(db1, node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-sync"), ItemSnapshot(kind = "task", title = "Survives sync migration"))), Actor.USER)
            db1.vaultFlowQueries.upsertSyncPeer("n_oldpeer", "ab".repeat(32), null, 4L, 1L)
            val eventsBefore = store1.readAllRawEvents()
            for (t in listOf("local_sync_identity", "local_sync_peer_secrets")) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 10", 0) // 9c applied, Desk sync (10.sqm) not yet
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(EXPECTED_SCHEMA_VERSION, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives sync migration", db.vaultFlowQueries.selectItemById("keep-sync").executeAsOne().title)
                assertEquals(4L, db.vaultFlowQueries.selectSyncPeerByNode("n_oldpeer").executeAsOne().last_ack_seq)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                val ring = com.vaultflow.shared.sync.SyncKeyring(db, "desk01", { 1_798_000_100_000L })
                val pub = ring.staticPublicHex()
                assertEquals(pub, ring.staticPublicHex(), "identity is created once and reused")
                ring.storePairedPeer("n_newpeer", "cd".repeat(32), com.vaultflow.shared.sync.SyncKeyring.randomPsk(), "192.168.1.9:47811")
                store2.rebuildProjections()
                assertEquals(listOf("n_newpeer"), ring.pairedPeers().map { it.node }, "sync tables survive rebuildProjections()")
                assertEquals(pub, ring.staticPublicHex())
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v11DatabaseMigratesToLatestKeepingAllRowsAndAddsGuardianTables() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate-h2-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate-h2.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-h2"), ItemSnapshot(kind = "task", title = "Survives H2"))), Actor.USER)
            VaultFlowDatabase(d1).guardianQueries.upsertHealthOk("EVENT_STORE", 1L, "{}") // local_health predates H2
            val eventsBefore = store1.readAllRawEvents()
            for (t in H2_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 11", 0) // Desk sync (10.sqm) applied, H2 (11.sqm) not yet
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(EXPECTED_SCHEMA_VERSION, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives H2", db.vaultFlowQueries.selectItemById("keep-h2").executeAsOne().title)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                assertEquals(1, db.guardianQueries.selectAllHealth().executeAsList().size)
                val g = db.guardianQueries
                g.upsertDeadLetter(item_id = "dl-1", capture_id = "c-1", raw = "synthetic", source = "desk", caps = "[]", captured_at = 1L, last_err = "persist_failed:X", failed_at = 2L)
                g.insertQuarantinedIfAbsent("ev-q", "peer", 1L, 9L, "{}", 3L)
                g.upsertChainAnchor("desk01", 1L, "h", 4L)
                g.putGuardianState("last_deep_at", "5", 5L)
                g.insertIncident("inc-1", "fp", "EVENT_STORE", "error", 6L)
                // Device-local Guardian tables survive a projection rebuild.
                store2.rebuildProjections()
                assertEquals(1L, g.countDeadLetters().executeAsOne())
                assertEquals(1, g.selectQuarantinedForNode("peer").executeAsList().size)
                assertEquals(1, g.selectOpenIncidents().executeAsList().size)
                assertEquals("5", g.selectGuardianState("last_deep_at").executeAsOne().value_)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun assertSlice6TablesWork(db: VaultFlowDatabase, store: EventStore) {
        store.append(
            listOf(
                RecordSignalCommand(
                    signalId = Id("sig-migrate"),
                    source = "desk.work_sensor",
                    kind = "work.activity",
                    at = 1_798_000_200_000L,
                    data = JsonObject(mapOf("app" to JsonPrimitive("code"), "seconds" to JsonPrimitive(30), "minutes" to JsonPrimitive(0.5))),
                    ttlUntil = 1_799_000_000_000L,
                ),
            ),
            Actor.SYSTEM,
        )
        assertEquals(1, db.workQueries.selectAllSignals().executeAsList().size)
        db.workQueries.insertNudge("n1", "2026-12-25", "drift", "youtube", null, 1L)
        db.workQueries.muteNudgeKey("reddit", 1L)
        assertEquals(1L, db.workQueries.countNudgesForDay("2026-12-25").executeAsOne())
        assertEquals(listOf("reddit"), db.workQueries.selectNudgeMutes().executeAsList().map { it.nudge_key })
    }

    /** Rebuilds `action_queue` in its pre-4.sqm shape (no `field_hlc`), keeping every row. */
    private fun downgradeActionQueueToV4(d: SqlDriver) {
        d.execute(
            null,
            "CREATE TABLE action_queue_v4 (id TEXT PRIMARY KEY NOT NULL, run_id TEXT NOT NULL, plan_step TEXT NOT NULL, tool TEXT NOT NULL, " +
                "args TEXT NOT NULL, caps TEXT NOT NULL, diff TEXT NOT NULL, risk TEXT NOT NULL, status TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, decided_at INTEGER, expires_at INTEGER NOT NULL)",
            0,
        )
        d.execute(
            null,
            "INSERT INTO action_queue_v4 SELECT id, run_id, plan_step, tool, args, caps, diff, risk, status, created_at, decided_at, expires_at FROM action_queue",
            0,
        )
        d.execute(null, "DROP TABLE action_queue", 0)
        d.execute(null, "ALTER TABLE action_queue_v4 RENAME TO action_queue", 0)
    }

    private suspend fun assertSlice5aTablesWork(db: VaultFlowDatabase, store: EventStore) {
        store.append(
            listOf(
                GoalsCommand.CreateGoal(Id("g-m"), GoalSnapshot("Migrated goal")),
                GoalsCommand.CreateProject(Id("p-m"), ProjectSnapshot("Migrated project", goalId = "g-m")),
                GoalsCommand.CreateHabit(Id("h-m"), HabitSnapshot("Migrated habit")),
                GoalsCommand.SetHabitCheckin("h-m", "2026-12-25", before = false, after = true),
                GoalsCommand.UpdateBlockProgress("plan:2026-12-25:x", mapOf("skips" to com.vaultflow.shared.events.FieldChange(null, kotlinx.serialization.json.JsonPrimitive(1L)))),
            ),
            Actor.USER,
        )
        val g = db.goalsQueries
        assertEquals(1, g.selectVisibleGoals().executeAsList().size)
        assertEquals(listOf("p-m"), g.selectGoalLinkedProjectIds().executeAsList())
        assertEquals(1, g.selectVisibleHabits().executeAsList().size)
        assertEquals(listOf("2026-12-25"), g.selectDoneHabitDays("h-m").executeAsList())
        assertEquals(1L, g.selectBlockProgress("plan:2026-12-25:x").executeAsOne().skips)
    }

    @Test
    fun v12DatabaseMigratesToV13KeepingAllRowsAndAddsLedgerAndRuleState() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate13-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate13.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-9"), ItemSnapshot(kind = "task", title = "Survives v9"))), Actor.USER)
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE_10_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 12", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(EXPECTED_SCHEMA_VERSION, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v9", db.vaultFlowQueries.selectItemById("keep-9").executeAsOne().title)
                val store2 = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_100_000L })
                assertEquals(eventsBefore, store2.readAllRawEvents())
                store2.append(
                    listOf(
                        RecordLedgerEntryCommand(
                            Id("led-migrate"),
                            LedgerEntryRecordedPayload(1_798_000_050_000L, 12_300L, "debit", "Demo Shop", source = "upi.gpay", rawRef = "sig-x"),
                            listOf(CapSource.notif("com.google.android.apps.nbu.paisa.user")),
                        ),
                    ),
                    Actor.SYSTEM,
                )
                db.connectorsQueries.upsertRuleState("upi_large_debit", 1_798_000_060_000L, 1)
                store2.rebuildProjections()
                assertEquals(12_300L, db.connectorsQueries.selectAllLedger().executeAsList().single().amount_paise)
                assertEquals(1L, db.connectorsQueries.selectRuleState("upi_large_debit").executeAsOne().fires)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
    private companion object {
        val SLICE_5A_TABLES = listOf("goals", "projects", "habits", "habit_checkins", "plan_block_progress")
        val SLICE_6_TABLES = listOf("signals", "local_nudges", "local_nudge_mutes")
        val SLICE_9A_TABLES = listOf("local_vec_map", "local_reflex_heads", "local_reflex_log", "clarify_cards")
        val SLICE_10_TABLES = listOf("ledger", "local_rule_state", "local_rule_nudges")
        val SLICE_9B_TABLES = listOf("episodes", "facts", "local_night_runs", "local_morning_pack", "local_backups")
        val SLICE_9C_TABLES = listOf(
            "brain_versions", "brain_stage_history", "local_brain_blobs", "local_eval_cases", "local_eval_baselines",
            "local_shadow_log", "local_agent_requests",
        )

        val H2_TABLES = listOf("local_capture_dead_letter", "local_quarantine", "local_chain_anchors", "local_guardian_state")

        /** Schema version after the latest migration (Slice 10: 12.sqm migrates 12 -> 13). Bump with every new .sqm. */
        const val EXPECTED_SCHEMA_VERSION = 20L // 10 = sync, 11 = H2, 12 = Slice 10 rules/ledger, 13 = life areas, 14 = takeout people, 15 = food + slot templates, 16 = health profile, 17 = money view, 18 = ask relay, 19 = day reviews
    }
}
