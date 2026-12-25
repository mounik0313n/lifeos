package com.vaultflow.shared

import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.events.EventHasher
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.RawEventRecord
import com.vaultflow.shared.export.ExportOptions
import com.vaultflow.shared.export.ExportService
import com.vaultflow.shared.export.ReadableExportBuilder
import com.vaultflow.shared.export.SensitiveClass
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.money.MoneyService
import com.vaultflow.shared.money.PayeeCategorizer
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Readable export (product review pick #5) on a real SQLCipher file DB: synthetic data → ExportService on a
 * SEPARATE connection → temp folder. Row counts, RFC 4180 + BOM, events.jsonl hashes recompute, sensitive
 * data out by default, no local_* / secrets, safe paths.
 */
class ExportServiceTest {
    private val tmp = Files.createTempDirectory("vf-export-test").toFile()
    private val profile = File(tmp, "profile").apply { mkdirs() }
    private val out = File(tmp, "out").apply { mkdirs() }
    private val dbFile = File(profile, "vaultflow.db")
    private val now = 1_798_300_000_000L
    private val gpay = "com.google.android.apps.nbu.paisa.user"

    @AfterTest
    fun cleanup() {
        tmp.deleteRecursively()
    }

    private fun seed(): Pair<VaultFlowDatabase, app.cash.sqldelight.db.SqlDriver> = runBlocking {
        val driver = DesktopDbFactory(baseDir = profile).createDriver("vaultflow.db")
        val db = VaultFlowDatabase(driver)
        var clock = now
        val store = EventStore(db, node = "desk01", clockNowMs = { clock++ })
        store.append(
            listOf(
                Command.CreateItem(Id("it-1"), ItemSnapshot(kind = "task", title = "పాలు కొనాలి, \"urgent\"", body = "line1\nline2")),
                Command.CreateItem(Id("it-2"), ItemSnapshot(kind = "note", title = "Synthetic note", dueAt = now + 3_600_000)),
                Command.CreateItem(Id("it-3"), ItemSnapshot(kind = "note", title = "Synthetic lab result", sensitivity = "health")),
                GoalsCommand.CreateGoal(Id("g-1"), GoalSnapshot(title = "Synthetic goal")),
                GoalsCommand.CreateHabit(Id("h-1"), HabitSnapshot(title = "Synthetic walk")),
            ),
            Actor.USER,
        )
        val svc = ConnectorService(db, store, { clock }, connectors = emptyList())
        svc.onNotification(RawNotification(gpay, "₹250 paid to Demo Cafe", "Paid via UPI", clock, "k1"))
        val money = MoneyService(db, store)
        money.categorize(db.connectorsQueries.selectAllLedger().executeAsList().single().id, PayeeCategorizer.GROCERIES)
        // Device-local secrets that must never leave.
        db.connectorsQueries.upsertRuleState("synthetic-rule", now, 1)
        db to driver
    }

    private fun service() = ExportService(openDriver = { DesktopDbFactory().openExisting(dbFile) }, forbiddenRoots = listOf(profile))

    private fun dataRows(f: File): Int = ReadableCsv.parse(f.readText(Charsets.UTF_8)).size - 1

    @Test
    fun csvRowCountsMatchTablesAndSensitiveDataIsOutByDefault() {
        val (db, driver) = seed()
        try {
            val r = service().export(out, ExportOptions(), now)
            val names = r.folder.listFiles()!!.map { it.name }.toSet()
            assertTrue(r.folder.name.startsWith("vaultflow-export-"))
            for (f in listOf("items.csv", "goals.csv", "projects.csv", "plan_blocks.csv", "reminders.csv", "habits.csv", "checkins.csv", "events.jsonl", "README.txt")) {
                assertTrue(f in names, "missing $f in $names")
            }
            // Non-sensitive items only (the health item is left out), goals / habits exact.
            assertEquals(2, dataRows(File(r.folder, "items.csv")))
            assertEquals(r.report.files["items.csv"], 2)
            assertEquals(db.goalsQueries.selectVisibleGoals().executeAsList().size, dataRows(File(r.folder, "goals.csv")))
            assertEquals(db.goalsQueries.selectVisibleHabits().executeAsList().size, dataRows(File(r.folder, "habits.csv")))
            // Money tables and the money signal are out by default.
            assertFalse("ledger.csv" in names || "ledger_category_override.csv" in names || "money_settings.csv" in names)
            val everything = r.folder.listFiles()!!.joinToString("\n") { it.readText(Charsets.UTF_8) }
            assertFalse(everything.contains("Demo Cafe"), "money payee leaked")
            assertFalse(everything.contains("Synthetic lab result"), "health item leaked")
            assertTrue(r.report.excludedRows >= 2, "health item + money signal rows")
            assertTrue(r.report.excludedEvents >= 3)
            // No device-local or secret tables, ever.
            assertTrue(names.none { it.startsWith("local_") || it.contains("secret") || it.contains("key") || it.contains("fts") || it.contains("vec") })
            assertTrue(r.report.skipped.keys.any { it == "local_sync_peer_secrets" })
            assertTrue(File(r.folder, "README.txt").readText().contains("NOT encrypted"))

            // RFC 4180 + BOM: Telugu, comma, quotes and newline survive a parse.
            val items = File(r.folder, "items.csv").readText(Charsets.UTF_8)
            assertTrue(items.startsWith("\uFEFF"))
            val rows = ReadableCsv.parse(items)
            val header = rows.first()
            val it1 = rows.single { it[0] == "it-1" }
            assertEquals("పాలు కొనాలి, \"urgent\"", it1[header.indexOf("title")])
            assertEquals("line1\nline2", it1[header.indexOf("body")])
            assertTrue("due_at_ist" in header)
            assertEquals(ReadableExportBuilder.istText(now + 3_600_000), rows.single { it[0] == "it-2" }[header.indexOf("due_at_ist")])
        } finally {
            driver.close()
        }
    }

    /** Final audit 2026-12-26: medication names, doses, coach cards and workout logs stay out unless Health is ticked. */
    @Test
    fun medicationsDosesAndWorkoutLogsAreHealthDataOutByDefault() {
        val (db, driver) = seed()
        try {
            runBlocking {
                var clock = now + 10_000
                val store = EventStore(db, node = "desk01", clockNowMs = { clock++ })
                val life = com.vaultflow.shared.life.LifeService(db, store, { clock }, deviceAffinity = "desk")
                val med = life.addMedication(com.vaultflow.shared.life.MedicationInput("Synthmedzol", "5 mg", "08:00"))
                val medId = (med as com.vaultflow.shared.life.LifeResult.Ok).id
                store.append(listOf(com.vaultflow.shared.store.LifeCommand.RecordDose(medId, now - 60_000, taken = true, at = now)), Actor.USER)
                life.logWorkout("gym", 45)
            }
            val r = service().export(out, ExportOptions(), now)
            val names = r.folder.listFiles()!!.map { it.name }.toSet()
            for (f in listOf("medications.csv", "med_doses.csv", "life_logs.csv", "life_cards.csv")) assertFalse(f in names, "$f exported with Health unticked")
            val everything = r.folder.listFiles()!!.joinToString("\n") { it.readText(Charsets.UTF_8) }
            assertFalse(everything.contains("Synthmedzol"), "medication name leaked")
            assertFalse(everything.contains("\"type\":\"dose.taken\""), "dose event leaked")
            assertFalse(everything.contains("\"type\":\"life.log.added\""), "workout log event leaked")
            val withHealth = service().export(out, ExportOptions(include = setOf(SensitiveClass.HEALTH)), now)
            val hNames = withHealth.folder.listFiles()!!.map { it.name }.toSet()
            assertTrue("medications.csv" in hNames && "med_doses.csv" in hNames && "life_logs.csv" in hNames, hNames.toString())
            assertTrue(File(withHealth.folder, "medications.csv").readText(Charsets.UTF_8).contains("Synthmedzol"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun eventsJsonlHashesRecomputeAndCountsMatch() {
        val (_, driver) = seed()
        try {
            val all = service().export(out, ExportOptions(include = SensitiveClass.entries.toSet()), now)
            val lines = File(all.folder, "events.jsonl").readLines(Charsets.UTF_8).filter { it.isNotBlank() }
            val total = driver.executeQuery(null, "SELECT COUNT(*) FROM events", { c -> app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getLong(0)!! else 0L) }, 0).value
            assertEquals(total.toInt(), lines.size, "everything ticked → every event exported")
            assertEquals(0, all.report.excludedEvents)
            for (l in lines) {
                val o = Json.parseToJsonElement(l).jsonObject
                fun s(k: String) = o[k]?.jsonPrimitive?.let { if (it.isString) it.content else null }
                val rec = RawEventRecord(
                    id = s("id")!!, hlc = s("hlc")!!, node = s("node")!!, seq = o["seq"]!!.jsonPrimitive.long, v = o["v"]!!.jsonPrimitive.long.toInt(),
                    type = s("type")!!, entity = s("entity")!!, entityId = s("entity_id")!!, payloadBytes = s("payload_utf8")!!.encodeToByteArray(),
                    actor = s("actor")!!, caps = s("caps"), undoOf = s("undo_of"), sagaId = s("saga_id"), hash = s("hash")!!, prevHash = s("prev_hash"),
                )
                assertEquals(rec.hash, EventHasher.compute(rec), "hash must recompute for ${rec.type}")
            }
            // Money ticked → ledger exported with the user's category correction.
            assertEquals(1, dataRows(File(all.folder, "ledger.csv")))
            assertEquals(1, dataRows(File(all.folder, "ledger_category_override.csv")))
        } finally {
            driver.close()
        }
    }

    @Test
    fun noSecretBytesAndSafePaths() {
        val (db, driver) = seed()
        try {
            val r = service().export(out, ExportOptions(include = SensitiveClass.entries.toSet()), now)
            val bytes = r.folder.listFiles()!!.joinToString("\n") { it.readText(Charsets.UTF_8) }
            assertFalse(bytes.contains("synthetic-rule"), "local_rule_state is device-local")
            assertFalse(bytes.contains(com.vaultflow.shared.store.DEV_DB_PASSPHRASE), "no DB passphrase in any file")
            // Export into the profile is refused; a bad file name is refused.
            assertFailsWith<IOException> { service().export(profile, ExportOptions(), now) }
            assertFailsWith<IOException> { service().export(File(profile, "sub").apply { mkdirs() }, ExportOptions(), now) }
            assertFailsWith<IOException> { ExportService.writeInside(r.folder, "../evil.csv", "x") }
            assertFailsWith<IOException> { ExportService.writeInside(r.folder, "..\\evil.csv", "x") }
            assertFailsWith<IOException> { ExportService.writeInside(r.folder, "C:/evil.csv", "x") }
            assertFailsWith<IOException> { ExportService.writeInside(r.folder, "items.csv", "overwrite") }
            assertFalse(File(out, "evil.csv").exists())
            assertEquals("a_b_c", ReadableExportBuilder.safeFileName("../A b/c"))
            // Two exports never collide.
            val second = service().export(out, ExportOptions(), now)
            assertTrue(second.folder != r.folder && second.folder.parentFile.canonicalFile == out.canonicalFile)
        } finally {
            driver.close()
        }
    }
}

/** Minimal RFC 4180 reader for the tests (quoted fields, doubled quotes, CR/LF inside quotes). */
internal object ReadableCsv {
    fun parse(text: String): List<List<String>> {
        val t = text.removePrefix("\uFEFF")
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val f = StringBuilder()
        var q = false
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (q) {
                if (c == '"') {
                    if (i + 1 < t.length && t[i + 1] == '"') { f.append('"'); i++ } else q = false
                } else f.append(c)
            } else when (c) {
                '"' -> q = true
                ',' -> { row.add(f.toString()); f.clear() }
                '\r' -> {}
                '\n' -> { row.add(f.toString()); f.clear(); rows.add(row); row = mutableListOf() }
                else -> f.append(c)
            }
            i++
        }
        if (f.isNotEmpty() || row.isNotEmpty()) { row.add(f.toString()); rows.add(row) }
        return rows
    }
}
