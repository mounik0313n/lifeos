package com.vaultflow.shared

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.backup.AgeIdentity
import com.vaultflow.shared.backup.AgeV1
import com.vaultflow.shared.backup.DeskBackupService
import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.security.SecureRandom
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers

/**
 * Audit 2026-12-26 #1 / #18: a Desk backup must be restorable on ANOTHER machine with only the `.age` file and the
 * age identity (no DPAPI-bound DB key), the drill must prove exactly that, and a `backup.json` recipient that is not
 * the identity's public key must fail loudly. Synthetic data only; everything lives in a temp profile.
 */
class BackupPortabilityTest {
    private lateinit var dir: File
    private val dbFile get() = File(dir, "vaultflow.db")
    private val t0 = 1_766_565_000_000L

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("vf-bk-port-").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** A raw random 256-bit key: the stand-in for the DPAPI-wrapped key that exists only on this profile. */
    private val liveKey = DbKey.Raw(ByteArray(32).also(SecureRandom()::nextBytes))

    private fun <T> withLiveDb(block: suspend (VaultFlowDatabase) -> T): T {
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db", liveKey)
        return try {
            var out: T? = null
            runBlockingTest {
                val db = VaultFlowDatabase(driver)
                val store = EventStore(db, node = "n_bkport", clockNowMs = { t0 }, ioDispatcher = Dispatchers.IO)
                val h = CaptureHandler(store, clockNowMs = { t0 })
                if (db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().isEmpty()) {
                    repeat(7) { h.capture("synthetic chore $it tomorrow", source = "test", caps = listOf(CapSource.USER)) }
                }
                out = block(db)
            }
            @Suppress("UNCHECKED_CAST")
            out as T
        } finally {
            driver.close()
        }
    }

    private fun countEvents(plainDb: File): Long {
        val d = JdbcSqliteDriver("jdbc:sqlite:file:" + plainDb.absolutePath.replace('\\', '/'))
        return try {
            d.executeQuery(null, "SELECT COUNT(*) FROM events", { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: -1L else -1L) }, 0).value
        } finally {
            d.close()
        }
    }

    @Test
    fun ageBackupOpensWithOnlyTheIdentityNoLiveKey() {
        val (file, identityText, events) = withLiveDb { db ->
            val svc = DeskBackupService(dir, dbFile, { db }, dbKey = { liveKey }, identityWrapper = FakeBlobWrapper())
            val info = svc.backup("2026-12-25", t0 + 1_000)
            Triple(File(svc.backupDir, info.file), svc.revealIdentity(), db.vaultFlowQueries.selectAllEventsOrderedByHlc().executeAsList().size.toLong())
        }
        // "Another machine": only the .age bytes and the recovery identity string. No DPAPI blob, no live key.
        val elsewhere = createTempDirectory("vf-bk-elsewhere-").toFile()
        try {
            val restored = File(elsewhere, "restored.db")
            file.inputStream().buffered().use { input ->
                restored.outputStream().buffered().use { out -> AgeV1.decrypt(listOf(AgeIdentity.parse(identityText)), input, out) }
            }
            assertEquals(events, countEvents(restored), "restored snapshot must open as plain SQLite with only the age identity")
            assertTrue(events > 0)
        } finally {
            elsewhere.deleteRecursively()
        }
        // No plaintext snapshot is left behind in the profile.
        assertTrue(File(dir, "backups/tmp").listFiles().orEmpty().none { it.name.startsWith("snapshot-") })
    }

    @Test
    fun restoreDrillNeverUsesTheLiveKey() {
        withLiveDb { db ->
            var keyUsable = true
            val svc = DeskBackupService(
                dir, dbFile, { db },
                dbKey = { check(keyUsable) { "drill touched the live DB key" }; liveKey },
                identityWrapper = FakeBlobWrapper(),
            )
            val info = svc.backup("2026-12-25", t0 + 1_000)
            keyUsable = false // from here on, any use of the live key fails the drill
            val drill = svc.restoreDrill(info.id, t0 + 2_000)
            assertTrue(drill.ok, "drill must open the snapshot with the age identity only: ${drill.detail}")
            assertTrue(drill.nodesCompared >= 1 && drill.tablesCompared > 1, drill.toString())
        }
    }

    @Test
    fun recipientNotMatchingTheIdentityFailsLoudly() {
        withLiveDb { db ->
            val svc = DeskBackupService(dir, dbFile, { db }, dbKey = { liveKey }, identityWrapper = FakeBlobWrapper())
            svc.backup("2026-12-24", t0 + 1_000) // creates identity + backup.json
            // backup.json edited / stale: points at a key the owner does not hold.
            val foreign = AgeIdentity.generate(SecureRandom()).recipient.encode()
            File(dir, DeskBackupService.SETTINGS_FILE).writeText("""{"recipient":"$foreign"}""")
            val before = svc.backupDir.listFiles().orEmpty().count { it.name.endsWith(".age") }
            val err = assertFailsWith<IllegalStateException> { svc.backup("2026-12-25", t0 + 2_000) }
            assertTrue(err.message.orEmpty().contains("recipient"), err.message)
            assertEquals(before, svc.backupDir.listFiles().orEmpty().count { it.name.endsWith(".age") }, "no backup to a foreign key")
        }
    }
}
