package com.vaultflow.shared

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.PlanBlockSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.RecordSignalCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Migrations on populated file DBs:
 * - 2.sqm (v2 → v3): every existing row survives, `plan_blocks` gains `title`/`field_hlc`/`deleted`,
 *   and the planning tables work. The v2 shape is rebuilt explicitly (old `plan_blocks` columns,
 *   no planning or Slice 6 tables, user_version 2); the factory then runs 2.sqm AND 3.sqm.
 * - 3.sqm (v3 → v4, Slice 6): adds `signals`, `local_nudges`, `local_nudge_mutes`; no row changes.
 */
class DesktopDbMigrationTest {
    private fun userVersion(driver: SqlDriver): Long = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) },
        parameters = 0,
    ).value

    @Test
    fun v2DatabaseMigratesToV3KeepingAllRows() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate.db"

            // Build a v2 database with real data.
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(listOf(Command.CreateItem(Id("keep-1"), ItemSnapshot(kind = "task", title = "Survives migration"))), Actor.USER)
            val eventsBefore = store1.readAllRawEvents().size
            for (t in listOf("fixed_events", "checkins", "plan_days", "plan_blocks") + SLICE6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(
                null,
                "CREATE TABLE plan_blocks (id TEXT PRIMARY KEY NOT NULL, day TEXT NOT NULL, start_at INTEGER NOT NULL, " +
                    "end_at INTEGER NOT NULL, item_id TEXT, kind TEXT NOT NULL, locked INTEGER NOT NULL DEFAULT 0, reason TEXT)",
                0,
            )
            d1.execute(null, "INSERT INTO plan_blocks VALUES ('old-b', '2026-12-24', 1, 2, 'keep-1', 'task', 1, 'legacy')", 0)
            d1.execute(null, "PRAGMA user_version = 2", 0)
            d1.close()

            // Reopen → factory migrates 2 → 4 (2.sqm then 3.sqm).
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
                assertSlice6TablesWork(db, store2)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun v3DatabaseMigratesToV4KeepingAllRowsAndAddsSignals() = runBlockingTest {
        val dir = createTempDirectory("vf-desk-migrate3-").toFile()
        try {
            val factory = DesktopDbFactory(dir)
            val name = "migrate3.db"
            val d1 = factory.createDriver(name)
            val store1 = EventStore(VaultFlowDatabase(d1), node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store1.append(
                listOf(
                    Command.CreateItem(Id("keep-3"), ItemSnapshot(kind = "task", title = "Survives v4")),
                    Command.ProposePlan("2026-12-25", "manual", listOf(PlanBlockSnapshot("plan:2026-12-25:keep-3", "2026-12-25", 10, 20, "keep-3", "task", "Survives v4")), emptyList(), emptyList()),
                ),
                Actor.USER,
            )
            val eventsBefore = store1.readAllRawEvents()
            for (t in SLICE6_TABLES) d1.execute(null, "DROP TABLE $t", 0)
            d1.execute(null, "PRAGMA user_version = 3", 0)
            d1.close()

            val d2 = factory.createDriver(name)
            try {
                assertEquals(4L, userVersion(d2))
                val db = VaultFlowDatabase(d2)
                assertEquals("Survives v4", db.vaultFlowQueries.selectItemById("keep-3").executeAsOne().title)
                assertEquals(1, db.vaultFlowQueries.selectActivePlanBlocksForDay("2026-12-25").executeAsList().size)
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

    private companion object {
        val SLICE6_TABLES = listOf("signals", "local_nudges", "local_nudge_mutes")
    }
}
