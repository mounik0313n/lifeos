package com.vaultflow.shared

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SchemaRepair
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.userVersion
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phone audit 2026-12-26: a DB made by a 2026-12-25 dev build (before the 9/10/11.sqm renumbering) can claim a
 * `user_version` whose migration never created its tables, so the upgrade would skip them; or re-run an ALTER
 * that already happened. The old shapes are rebuilt here from synthetic data only.
 */
class SchemaRepairTest {
    private fun names(d: SqlDriver): Set<String> = d.executeQuery(
        null, "SELECT name FROM sqlite_master WHERE type IN ('table','index')",
        { c -> val s = mutableSetOf<String>(); while (c.next().value) s += c.getString(0)!!; QueryResult.Value(s) }, 0,
    ).value

    private fun columns(d: SqlDriver, table: String): Set<String> = d.executeQuery(
        null, "PRAGMA table_info($table)",
        { c -> val s = mutableSetOf<String>(); while (c.next().value) s += c.getString(1)!!; QueryResult.Value(s) }, 0,
    ).value

    @Test
    fun skippedMigrationTablesAndColumnsAreRepairedOnUpgrade() = runBlockingTest {
        val dir = createTempDirectory("vf-schema-repair-").toFile()
        try {
            val name = "old.db"
            // Old shape: the 7b placeholder build advanced user_version to 12 without H2's 11.sqm tables;
            // later tables (12–17.sqm) never existed and plan_drafts lacks a column a later build added.
            val d1 = DesktopDbFactory(dir).createDriver(name)
            val store = EventStore(VaultFlowDatabase(d1), node = "phone01", clockNowMs = { 1_798_000_000_000L })
            store.append(listOf(Command.CreateItem(Id("synthetic-1"), ItemSnapshot(kind = "task", title = "Synthetic task"))), Actor.USER)
            for (t in SKIPPED_TABLES) d1.execute(null, "DROP TABLE IF EXISTS $t", 0)
            d1.execute(null, "ALTER TABLE plan_drafts DROP COLUMN field_hlc", 0)
            d1.execute(null, "PRAGMA user_version = 12", 0)
            d1.close()

            val factory = DesktopDbFactory(dir)
            val d2 = factory.createDriver(name)
            try {
                val present = names(d2)
                for (t in SKIPPED_TABLES) assertTrue(t in present, "missing after upgrade: $t")
                assertTrue("field_hlc" in columns(d2, "plan_drafts"))
                assertEquals(VaultFlowDatabase.Schema.version, d2.userVersion())
                val report = assertNotNull(factory.lastSchemaReport)
                assertTrue(report.createdTables.containsAll(listOf("local_guardian_state", "local_quarantine")), report.counts())
                assertTrue("plan_drafts.field_hlc" in report.addedColumns, report.counts())
                // Synthetic data survived and the repaired tables take writes.
                val db = VaultFlowDatabase(d2)
                assertEquals("Synthetic task", db.vaultFlowQueries.selectItemById("synthetic-1").executeAsOne().title)
                db.guardianQueries.insertQuarantinedIfAbsent("ev-1", "desk01", 1L, 2L, "{}", 3L)
                assertEquals(1, db.guardianQueries.selectQuarantinedForNode("desk01").executeAsList().size)
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reappliedAlterMigrationIsSkippedNotFatal() = runBlockingTest {
        val dir = createTempDirectory("vf-schema-reapply-").toFile()
        try {
            // A DB that already has 2.sqm's / 4.sqm's columns but claims v2 (renumbered branch): ADD COLUMN repeats.
            val d1 = DesktopDbFactory(dir).createDriver("re.db")
            d1.execute(null, "PRAGMA user_version = 2", 0)
            d1.close()
            val factory = DesktopDbFactory(dir)
            val d2 = factory.createDriver("re.db")
            try {
                assertEquals(VaultFlowDatabase.Schema.version, d2.userVersion())
                val report = assertNotNull(factory.lastSchemaReport)
                assertTrue(report.skippedStatements >= 3, report.counts())
                assertEquals(0, report.repaired, report.counts())
            } finally {
                d2.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repairOnCurrentSchemaIsANoOp() {
        val d = DesktopDbFactory().createDriver(app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver.IN_MEMORY)
        try {
            val report = SchemaRepair.repair(d, VaultFlowDatabase.Schema)
            assertEquals(0, report.repaired, report.counts())
            assertTrue(SchemaRepair.targetStatements(VaultFlowDatabase.Schema).size > 50)
        } finally {
            d.close()
        }
    }

    private companion object {
        val SKIPPED_TABLES = listOf(
            "local_capture_dead_letter", "local_quarantine", "local_chain_anchors", "local_guardian_state", // 11.sqm (H2)
            "ledger", "local_rule_state", "local_rule_nudges", // 12.sqm
            "medications", "med_doses", "wellbeing_limits", "life_cards", "life_logs", // 13.sqm
            "people", "food_logs", "slot_templates", "health_profile", "health_records", // 14–16.sqm
            "ledger_category_override", "money_settings", // 17.sqm
            "ask_requests", // 18.sqm (Ask relay)
        )
    }
}
