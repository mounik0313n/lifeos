package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DbKeyMigration
import com.vaultflow.shared.store.DbKeyMigration.Status
import com.vaultflow.shared.store.DbKeyMigration.Step
import com.vaultflow.shared.store.DbKeyProvider
import com.vaultflow.shared.store.DbKeyUnavailableException
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.SqlCipherKeys
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.Dispatchers

/**
 * H1: SQLCipher raw-key mode + in-place dev-passphrase → wrapped raw key migration (DbKeyMigration).
 * All DBs live in temp dirs with synthetic events; the key provider is an in-memory fake (DPAPI itself is
 * tested in desk: DpapiKeyProviderTest).
 */
class DbKeyMigrationTest {
    /** In-memory stand-in for DPAPI: "wrapped" = stored copy; can be told to fail unwrap. */
    private class FakeKeyProvider(var failUnwrap: Boolean = false, var failCreate: Boolean = false) : DbKeyProvider {
        var stored: ByteArray? = null
        var creates = 0
        override val protection = "fake (test)"
        override fun hasKey() = stored != null
        override fun loadOrCreateKey(): ByteArray {
            stored?.let {
                if (failUnwrap) throw IllegalStateException("unwrap failed")
                return it.copyOf()
            }
            if (failCreate) throw IllegalStateException("cannot write key")
            creates++
            return ByteArray(32).also(SecureRandom()::nextBytes).also { stored = it.copyOf() }
        }
    }

    private class Crash(step: Step) : RuntimeException("simulated crash after $step")

    private lateinit var dir: File
    private val dbFile get() = File(dir, "vaultflow.db")
    private val marker get() = File(dir, "keys/h1-migration.json")

    @BeforeTest
    fun setUp() {
        dir = createTempDirectory("vf-h1-").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun seedDevDb(captures: Int = 25) = runBlockingTest {
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db") // Slice 2 dev passphrase
        try {
            val store = EventStore(VaultFlowDatabase(driver), node = "n_h1test", clockNowMs = { 1_766_565_000_000L }, ioDispatcher = Dispatchers.IO)
            val h = CaptureHandler(store, clockNowMs = { 1_766_565_000_000L })
            repeat(captures) { h.capture("synthetic task $it tomorrow", source = "test", caps = listOf(CapSource.USER)) }
        } finally {
            driver.close()
        }
    }

    private fun migration(provider: DbKeyProvider, afterStep: (Step) -> Unit = {}) =
        DbKeyMigration(dbFile, provider, marker, afterStep = afterStep)

    private fun opens(key: DbKey): Boolean = runCatching { DbKeyMigration.fingerprint(dbFile, key) }.isSuccess

    private fun rawOf(p: FakeKeyProvider) = DbKey.Raw(assertNotNull(p.stored))

    // ---- raw key mode ----

    @Test
    fun rawKeyOpensWrongKeyAndDevAndPlainSqliteRefuse() {
        val key = DbKey.Raw(ByteArray(32) { (it * 7 + 3).toByte() })
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db", key)
        driver.execute(null, "INSERT INTO cards(id, kind, ref, severity, created_at) VALUES('c1','k',NULL,'info',1)", 0)
        driver.close()

        assertTrue(opens(key))
        val wrong = DbKey.Raw(ByteArray(32) { (it * 7 + 4).toByte() })
        assertFalse(opens(wrong), "a wrong raw key must not open the DB")
        assertFalse(opens(DbKey.DEV), "the dev passphrase must not open a raw-key DB")
        assertFalse(runCatching { java.sql.DriverManager.getConnection(SqlCipherKeys.url(dbFile)).use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM sqlite_master").next() } } }.isSuccess,
            "an unencrypted SQLite open must fail")
        val header = dbFile.readBytes().copyOf(16).toString(Charsets.ISO_8859_1)
        assertFalse(header.startsWith("SQLite format 3"), "file must not carry the plain SQLite header")
        // reopen through the factory keeps data
        val again = DesktopDbFactory(dir).openExisting(dbFile, key)
        val n = again.executeQuery(null, "SELECT count(*) FROM cards", { c -> c.next(); app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)) }, 0).value
        again.close()
        assertEquals(1L, n)
    }

    @Test
    fun secretsNeverAppearInExceptionsOrLogs() {
        val key = DbKey.Raw(ByteArray(32) { (it + 100).toByte() })
        DesktopDbFactory(dir).createDriver("vaultflow.db", key).close()
        val wrong = DbKey.Raw(ByteArray(32) { (it + 1).toByte() })
        val out = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        System.setOut(PrintStream(out, true))
        System.setErr(PrintStream(out, true))
        val messages = mutableListOf<String>()
        try {
            for (k in listOf(wrong, DbKey.DEV)) {
                val t = runCatching { DesktopDbFactory(dir).openExisting(dbFile, k).close() }.exceptionOrNull()
                    ?: fail("wrong key must fail")
                var c: Throwable? = t
                while (c != null) {
                    messages += c.toString()
                    messages += c.stackTraceToString()
                    c = c.cause
                }
            }
            // URL and the properties carry the key only in Properties, never in the URL string
            assertFalse(SqlCipherKeys.url(dbFile).contains("key", ignoreCase = true))
            messages += key.toString() + DbKey.DEV.toString()
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
        }
        val all = messages.joinToString("\n") + out.toString(Charsets.UTF_8)
        for (secret in listOf(key.hex(), wrong.hex(), DbKey.DEV.value)) {
            assertFalse(all.contains(secret, ignoreCase = true), "a secret leaked into an exception / log")
        }
        // the redactor itself
        val leaky = IllegalStateException("near \"x'${wrong.hex()}'\": syntax error")
        val red = SqlCipherKeys.redact(leaky, wrong)
        assertFalse(red.toString().contains(wrong.hex()))
        assertTrue(red.toString().contains("<redacted>"))
    }

    // ---- migration ----

    @Test
    fun devToWrappedMigrationKeepsAllRowsEventsAndHashHead() {
        seedDevDb()
        val before = DbKeyMigration.fingerprint(dbFile, DbKey.DEV)
        assertTrue(before.events >= 50, "synthetic seed: ${before.events} events")
        val p = FakeKeyProvider()

        val out = migration(p).run()
        assertEquals(Status.MIGRATED, out.status)
        assertIs<DbKey.Raw>(out.key)
        assertEquals(before, out.fingerprint, "row counts per table + per-node heads must be unchanged")
        assertEquals(before, DbKeyMigration.fingerprint(dbFile, rawOf(p)))
        assertFalse(opens(DbKey.DEV), "dev passphrase must no longer open the DB")
        assertFalse(File(dir, "vaultflow.db.h1-backup").exists(), "verified backup is deleted")
        assertTrue(marker.readText().contains("\"status\":\"MIGRATED\""))
        assertFalse(marker.readText().contains(rawOf(p).hex()))

        // The app path: the runtime opens it through the factory and keeps appending (seq continues).
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db", out.key)
        runBlockingTest {
            val store = EventStore(VaultFlowDatabase(driver), node = "n_h1test", clockNowMs = { 1_766_565_100_000L }, ioDispatcher = Dispatchers.IO)
            CaptureHandler(store, clockNowMs = { 1_766_565_100_000L }).capture("after rekey", source = "test", caps = listOf(CapSource.USER))
            val seqs = store.readAllRawEvents().filter { it.node == "n_h1test" }.map { it.seq }.sorted()
            assertEquals((0L until seqs.size).toList(), seqs, "gapless per-node seq across the rekey")
        }
        driver.close()
    }

    @Test
    fun secondRunIsIdempotent() {
        seedDevDb(5)
        val p = FakeKeyProvider()
        val first = migration(p).run()
        assertEquals(Status.MIGRATED, first.status)
        val bytes = dbFile.readBytes()
        val second = migration(p).run()
        assertEquals(Status.ALREADY_MIGRATED, second.status)
        assertEquals(first.fingerprint, second.fingerprint)
        assertTrue(bytes.contentEquals(dbFile.readBytes()), "an already-migrated DB is only probed, never rewritten")
        assertEquals(1, p.creates, "the key is created once")
    }

    @Test
    fun freshProfileGetsRawKeyFromTheStart() {
        val p = FakeKeyProvider()
        val out = migration(p).run()
        assertEquals(Status.FRESH_RAW_KEY, out.status)
        DesktopDbFactory(dir).createDriver("vaultflow.db", out.key).close()
        assertTrue(opens(out.key))
        assertFalse(opens(DbKey.DEV))
        assertEquals(Status.ALREADY_MIGRATED, migration(p).run().status)
    }

    @Test
    fun crashAfterEachStepIsRecoverable() {
        for (step in Step.entries) {
            tearDown()
            setUp()
            seedDevDb(8)
            val before = DbKeyMigration.fingerprint(dbFile, DbKey.DEV)
            val p = FakeKeyProvider()
            assertFailsWith<Crash>("step $step") { migration(p) { if (it == step) throw Crash(it) }.run() }
            assertTrue(opens(DbKey.DEV) || opens(rawOf(p)), "after a crash at $step the DB opens with one of the two keys")

            val out = migration(p).run()
            assertTrue(out.status == Status.MIGRATED || out.status == Status.ALREADY_MIGRATED, "step $step → ${out.status}")
            assertEquals(before, DbKeyMigration.fingerprint(dbFile, rawOf(p)), "data intact after crash at $step")
            assertFalse(File(dir, "vaultflow.db.h1-backup").exists(), "backup gone after recovery from $step")
            assertEquals(Status.ALREADY_MIGRATED, migration(p).run().status)
        }
    }

    @Test
    fun tornRekeyIsRecoveredFromTheVerifiedBackup() {
        seedDevDb(8)
        val before = DbKeyMigration.fingerprint(dbFile, DbKey.DEV)
        val p = FakeKeyProvider()
        // Simulate a crash in the middle of PRAGMA rekey: backup written, then the DB file is torn.
        assertFailsWith<Crash> {
            migration(p) { step ->
                if (step == Step.BACKUP_WRITTEN) {
                    RandomAccessFile(dbFile, "rw").use { f ->
                        f.seek(0)
                        f.write(ByteArray(4096) { 0x5A })
                    }
                    throw Crash(step)
                }
            }.run()
        }
        assertFalse(opens(DbKey.DEV))
        assertFalse(opens(rawOf(p)))

        val out = migration(p).run()
        assertEquals(Status.RECOVERED_FROM_BACKUP, out.status)
        assertEquals(before, DbKeyMigration.fingerprint(dbFile, rawOf(p)))
        assertTrue(dir.listFiles().orEmpty().any { it.name.startsWith("vaultflow.db.h1-failed-") }, "the torn file is kept, never deleted")
    }

    @Test
    fun staleVerifiedBackupIsNeverRestoredOverNewerData() {
        seedDevDb(4)
        val p = FakeKeyProvider()
        // crash after MARKER_WRITTEN: migration verified, only the backup delete is missing
        assertFailsWith<Crash> { migration(p) { if (it == Step.MARKER_WRITTEN) throw Crash(it) }.run() }
        val backup = File(dir, "vaultflow.db.h1-backup")
        assertTrue(backup.exists())
        // the app writes more events with the raw key before the next start
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db", rawOf(p))
        runBlockingTest {
            val store = EventStore(VaultFlowDatabase(driver), node = "n_h1test", clockNowMs = { 1_766_565_200_000L }, ioDispatcher = Dispatchers.IO)
            CaptureHandler(store, clockNowMs = { 1_766_565_200_000L }).capture("newer", source = "test", caps = listOf(CapSource.USER))
        }
        driver.close()
        val newer = DbKeyMigration.fingerprint(dbFile, rawOf(p))
        val out = migration(p).run()
        assertEquals(Status.ALREADY_MIGRATED, out.status)
        assertEquals(newer, DbKeyMigration.fingerprint(dbFile, rawOf(p)), "newer data kept")
        assertFalse(backup.exists())
    }

    @Test
    fun unreadableWrappedKeyIsNeverReplaced() {
        seedDevDb(3)
        val p = FakeKeyProvider()
        migration(p).run()
        val original = rawOf(p).hex()
        p.failUnwrap = true
        assertFailsWith<DbKeyUnavailableException> { migration(p).run() }
        assertEquals(original, rawOf(p).hex(), "the stored key must not be regenerated")
        p.failUnwrap = false
        assertEquals(Status.ALREADY_MIGRATED, migration(p).run().status)
    }

    @Test
    fun keyCreationFailureLeavesTheDevDbUntouched() {
        seedDevDb(3)
        val before = DbKeyMigration.fingerprint(dbFile, DbKey.DEV)
        val bytes = dbFile.readBytes()
        val out = migration(FakeKeyProvider(failCreate = true)).run()
        assertEquals(Status.FAILED_KEPT_DEV, out.status)
        assertEquals(DbKey.DEV.mode, out.key.mode)
        assertTrue(bytes.contentEquals(dbFile.readBytes()))
        assertEquals(before, DbKeyMigration.fingerprint(dbFile, DbKey.DEV))
    }

    @Test
    fun nightBackupAndRestoreDrillWorkOnTheRawKeyedDb() = runBlockingTest {
        // 9b × H1: after the rekey the age backup (VACUUM INTO) and the restore drill must use the wrapped key.
        seedDevDb(6)
        val p = FakeKeyProvider()
        val out = migration(p).run()
        assertEquals(Status.MIGRATED, out.status)
        val driver = DesktopDbFactory(dir).createDriver("vaultflow.db", out.key)
        try {
            val db = VaultFlowDatabase(driver)
            val backup = com.vaultflow.shared.backup.DeskBackupService(dir, dbFile, { db }, dbKey = { out.key }, identityWrapper = FakeBlobWrapper())
            val info = backup.backup("2026-12-25", 1_766_565_300_000L)
            assertTrue(File(dir, "backups/${info.file}").length() > 0)
            val drill = backup.restoreDrill(info.id, 1_766_565_301_000L)
            assertTrue(drill.ok, "restore drill on the raw-keyed DB: ${drill.detail}")
        } finally {
            driver.close()
        }
    }

    @Test
    fun rawKeyOpensMuchFasterThanThePassphraseKdf() {
        seedDevDb(3)
        fun timeOpens(key: DbKey): Double {
            val samples = (1..5).map {
                val t0 = System.nanoTime()
                SqlCipherKeys.connect(dbFile, key).use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM events").next() } }
                (System.nanoTime() - t0) / 1e6
            }
            return samples.sorted()[2]
        }
        val dev = timeOpens(DbKey.DEV)
        val p = FakeKeyProvider()
        migration(p).run()
        val raw = timeOpens(rawOf(p))
        println("H1_OPEN_TIMING dev_passphrase_median_ms=${"%.1f".format(dev)} raw_key_median_ms=${"%.1f".format(raw)}")
        assertTrue(raw * 5 < dev, "raw key ($raw ms) should be far faster than the KDF ($dev ms)")
    }
}
