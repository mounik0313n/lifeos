package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DbProbe
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopDbProbeTest {

    @Test
    fun sqlcipherFts5AndJsonWorkOnWillenaJdbcDriver() = runBlockingTest {
        val tempDir = createTempDirectory("vf-desk-probe-").toFile()
        // Reproduce phone conditions: non-existent nested parent directory (`databases/`).
        val nestedDir = File(tempDir, "nested/databases")
        val dbFile = File(nestedDir, "probe.db")
        assertFalse(nestedDir.exists(), "Precondition: nested parent dir must not exist yet")

        try {
            // Confirm willena's sqlite-jdbc is on the classpath (org.xerial excluded).
            val driverClass = Class.forName("org.sqlite.JDBC")
            val codeSource = driverClass.protectionDomain.codeSource.location.toString()
            println("Desktop SQLite JDBC source: $codeSource")
            assertTrue(
                codeSource.contains("io.github.willena") || codeSource.contains("sqlite-jdbc-3.53.4.0"),
                "Expected io.github.willena:sqlite-jdbc on classpath, got: $codeSource",
            )

            // 1. DIR
            val dirOk = nestedDir.mkdirs() || nestedDir.isDirectory
            assertTrue(dirOk, "DIR=FAIL")
            println("DESK_DB_PROBE: DIR=PASS")

            // 2. OPEN
            val factory = DesktopDbFactory(nestedDir)
            val driver = factory.createDriver("probe.db")
            println("DESK_DB_PROBE: OPEN=PASS")

            // 3. WRITE (force real write before reading header)
            val db = VaultFlowDatabase(driver)
            val store = EventStore(db, node = "desk01", clockNowMs = { 1_798_000_000_000L })
            store.append(
                listOf(Command.CreateItem(Id("d1"), ItemSnapshot(kind = "task", title = "DeskCipher", body = "encrypted"))),
                Actor.USER,
            )
            assertEquals(1, db.vaultFlowQueries.searchItemsFts("encrypted").executeAsList().size)
            println("DESK_DB_PROBE: WRITE=PASS")

            // 4. FTS5 + JSON while driver is open
            val report = DbProbe.runChecks(driver, encryptedHeaderOk = false)
            assertTrue(report.fts5Ok, "FTS5=FAIL")
            assertTrue(report.jsonOk, "JSON=FAIL")
            println("DESK_DB_PROBE: FTS5=PASS")
            println("DESK_DB_PROBE: JSON=PASS")

            // 5. Close driver BEFORE reading raw bytes
            driver.close()

            // 6. SQLCIPHER_HEADER
            val header = dbFile.inputStream().use { inp ->
                ByteArray(16).also { buf -> inp.read(buf) }
            }
            val encryptedOk = DbProbe.isEncryptedHeader(header)
            assertTrue(encryptedOk, "SQLCIPHER_HEADER=FAIL")
            println("DESK_DB_PROBE: SQLCIPHER_HEADER=PASS")

            // 7. CLEANUP
            dbFile.delete()
            assertFalse(dbFile.exists(), "CLEANUP=FAIL")
            println("DESK_DB_PROBE: CLEANUP=PASS")
            println("DESK_DB_PROBE: OVERALL=PASS")
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
