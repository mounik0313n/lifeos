package com.vaultflow.shared.backup

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.night.BackupInfo
import com.vaultflow.shared.night.DrillReport
import com.vaultflow.shared.night.NightBackup
import com.vaultflow.shared.night.RecoveryKeyInfo
import com.vaultflow.shared.store.DEV_DB_PASSPHRASE
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.SqlCipherKeys
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.IsoFields
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BackupHead(val node: String, val seq: Long, val hash: String)

/** What a backup contains, measured on the `VACUUM INTO` snapshot itself (stored in `local_backups.manifest`). */
@Serializable
data class BackupManifest(
    val schemaVersion: Long,
    val tables: Map<String, Long>,
    val heads: List<BackupHead>,
    /** True when SQLite3MultipleCiphers kept the dev-passphrase encryption on the `VACUUM INTO` copy. */
    val encryptedCopy: Boolean,
)

@Serializable
private data class BackupSettings(val recipient: String)

/**
 * Desk encrypted backup (ARCHITECTURE §11 job I, §19): `VACUUM INTO` a temp file in the profile →
 * age v1 X25519 ([AgeV1]) → `<profile>/backups/vaultflow-<day>-<ms>.age` → temp deleted → row in device-local
 * `local_backups`. Retention keeps the newest backup per day (7), ISO week (4) and month (6).
 *
 * Keys: an age X25519 identity is generated on first use (age-keygen format) and stored through
 * [BackupIdentityStore]: H1 = DPAPI-wrapped `<profile>/keys/backup-identity.dpapi` (a legacy plaintext
 * `backup-identity.txt` is migrated once, crash-safely); its recipient goes into `backup.json`.
 * Restore drill: decrypt into a sandbox dir, open it, compare per-table row counts + per-node hash-chain
 * heads with the manifest, `PRAGMA integrity_check`, check every head still exists in the live log, delete.
 */
class DeskBackupService(
    private val profileDir: File,
    private val dbFile: File,
    private val database: () -> VaultFlowDatabase,
    private val passphrase: String = DEV_DB_PASSPHRASE,
    private val random: SecureRandom = SecureRandom(),
    /** H1: the live DB's key (Desk passes the DPAPI-wrapped raw key); default = [passphrase]. */
    private val dbKey: () -> DbKey = { DbKey.Passphrase(passphrase) },
    /** H1: wraps the age identity at rest (Desk: DPAPI). null = legacy plaintext file (non-Windows only). */
    identityWrapper: BackupSecretWrapper?,
) : NightBackup {
    val backupDir = File(profileDir, "backups")
    val identity = BackupIdentityStore(profileDir, identityWrapper)
    val identityFile: File get() = identity.location

    init {
        // One-time plaintext -> wrapped migration at composition; failures surface again on first use.
        runCatching { identity.migrate() }
    }
    private val settingsFile = File(profileDir, SETTINGS_FILE)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Synchronized
    fun ensureKeys(nowMs: Long): AgeRecipient {
        identity.migrate()
        if (settingsFile.exists()) {
            runCatching { json.decodeFromString(BackupSettings.serializer(), settingsFile.readText()) }.getOrNull()
                ?.let { return AgeRecipient.parse(it.recipient) }
        }
        val id = if (identity.exists()) {
            AgeIdentity.parseFile(identity.read()).first()
        } else {
            AgeIdentity.generate(random).also { identity.create(it.toIdentityFile(Instant.ofEpochMilli(nowMs).toString())) }
        }
        settingsFile.writeText(json.encodeToString(BackupSettings.serializer(), BackupSettings(id.recipient.encode())))
        return id.recipient
    }

    override suspend fun backup(day: String, nowMs: Long): BackupInfo = withContext(Dispatchers.IO) {
        val recipient = ensureKeys(nowMs)
        val tmpDir = File(backupDir, "tmp").apply { mkdirs() }
        val snapshot = File(tmpDir, "snapshot-$nowMs.db")
        val out = File(backupDir, "vaultflow-$day-$nowMs.age")
        try {
            snapshot.delete()
            rawDriver(dbFile).use { d ->
                d.execute(null, "VACUUM INTO '" + snapshot.absolutePath.replace("'", "''") + "'", 0)
            }
            val manifest = measure(snapshot)
            val partial = File(backupDir, out.name + ".partial")
            snapshot.inputStream().buffered().use { input ->
                partial.outputStream().buffered().use { output -> AgeV1.encrypt(listOf(recipient), input, output, random) }
            }
            if (!partial.renameTo(out)) error("cannot move backup into place")
            val info = BackupInfo("bk-$nowMs", out.name, day, nowMs, out.length(), sha256(out))
            database().nightQueries.insertBackup(
                info.id, info.file, day, nowMs, info.size, info.sha256, recipient.encode(),
                json.encodeToString(BackupManifest.serializer(), manifest),
            )
            applyRetention()
            info
        } finally {
            snapshot.delete()
        }
    }

    override suspend fun restoreDrill(backupId: String?, nowMs: Long): DrillReport = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val q = database().nightQueries
        val row = (backupId?.let { q.selectBackupById(it).executeAsOneOrNull() } ?: q.selectBackups().executeAsList().firstOrNull())
            ?: return@withContext DrillReport(backupId ?: "", ok = false, detail = "no backup")
        val sandbox = File(backupDir, "drill-$nowMs").apply { mkdirs() }
        val report = try {
            drillInto(row.id, File(backupDir, row.file_), row.sha256, row.manifest, sandbox)
        } catch (e: Exception) {
            DrillReport(row.id, ok = false, detail = "error:" + (e::class.simpleName ?: "exception") + ":" + (e.message ?: "").take(120))
        } finally {
            sandbox.deleteRecursively()
        }.copy(ms = (System.nanoTime() - started) / 1_000_000)
        q.recordDrill(if (report.ok) "ok" else "failed", nowMs, report.detail.take(300), row.id)
        report
    }

    private fun drillInto(id: String, file: File, expectedSha: String, manifestJson: String, sandbox: File): DrillReport {
        if (!file.exists()) return DrillReport(id, false, "backup file missing")
        if (sha256(file) != expectedSha) return DrillReport(id, false, "sha256 mismatch")
        if (!identity.exists()) return DrillReport(id, false, "identity file missing")
        val identities = AgeIdentity.parseFile(identity.read())
        val restored = File(sandbox, "restore.db")
        file.inputStream().buffered().use { input ->
            restored.outputStream().buffered().use { output -> AgeV1.decrypt(identities, input, output) }
        }
        val expected = json.decodeFromString(BackupManifest.serializer(), manifestJson)
        val actual = measure(restored)
        val integrity = openSnapshot(restored).use { d -> d.queryString("PRAGMA integrity_check") }
        if (integrity != "ok") return DrillReport(id, false, "integrity_check: ${integrity.take(80)}")
        if (actual.schemaVersion != expected.schemaVersion) return DrillReport(id, false, "schema ${actual.schemaVersion} != ${expected.schemaVersion}")
        val tableMismatch = (expected.tables.keys + actual.tables.keys).sorted().firstOrNull { expected.tables[it] != actual.tables[it] }
        if (tableMismatch != null) {
            return DrillReport(id, false, "count mismatch $tableMismatch: ${actual.tables[tableMismatch]} != ${expected.tables[tableMismatch]}")
        }
        if (actual.heads != expected.heads) return DrillReport(id, false, "chain head mismatch")
        val live = database().nightQueries
        for (h in actual.heads) {
            val e = live.selectEventByNodeSeq(h.node, h.seq).executeAsOneOrNull()
            if (e == null || e.hash != h.hash) return DrillReport(id, false, "head ${h.node}:${h.seq} not in live log")
        }
        return DrillReport(
            id, true,
            "${actual.tables.size} tables, ${actual.tables["events"] ?: 0} events, ${actual.heads.size} chain heads match" +
                if (actual.encryptedCopy) "" else " (snapshot copy unencrypted inside age)",
            tablesCompared = actual.tables.size,
            nodesCompared = actual.heads.size,
        )
    }

    override fun list(): List<BackupInfo> = database().nightQueries.selectBackups().executeAsList().map {
        BackupInfo(it.id, it.file_, it.day, it.created_at, it.size, it.sha256, it.drill_status, it.drill_at, it.drill_detail)
    }

    override fun recoveryKey(): RecoveryKeyInfo = RecoveryKeyInfo(ensureKeys(System.currentTimeMillis()).encode(), identityFile.absolutePath)

    override fun revealIdentity(): String {
        ensureKeys(System.currentTimeMillis())
        return AgeIdentity.parseFile(identity.read()).first().encode()
    }

    /** GFS: keep the newest backup of each of the newest 7 days, 4 ISO weeks and 6 months. */
    private fun applyRetention() {
        val q = database().nightQueries
        val rows = q.selectBackups().executeAsList() // newest first
        val keep = mutableSetOf<String>()
        fun keepNewest(limit: Int, bucket: (LocalDate) -> String) {
            val seen = LinkedHashSet<String>()
            for (r in rows) {
                val d = runCatching { LocalDate.parse(r.day) }.getOrNull() ?: continue
                val b = bucket(d)
                if (b in seen) continue
                if (seen.size >= limit) break
                seen += b
                keep += r.id
            }
        }
        keepNewest(KEEP_DAILY) { it.toString() }
        keepNewest(KEEP_WEEKLY) { "${it.get(IsoFields.WEEK_BASED_YEAR)}-W${it.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)}" }
        keepNewest(KEEP_MONTHLY) { "${it.year}-${it.monthValue}" }
        for (r in rows) {
            if (r.id in keep) continue
            File(backupDir, r.file_).delete()
            q.markBackupRemoved(r.id)
        }
    }

    private fun measure(db: File): BackupManifest {
        val (driver, encrypted) = openSnapshotWithMode(db)
        // One transaction = one JDBC connection: outside a transaction JdbcSqliteDriver opens a new
        // connection (and SQLCipher re-runs its KDF) for every statement.
        return driver.use { d -> object : TransacterImpl(d) {}.transactionWithResult {
            val version = d.queryLong("PRAGMA user_version")
            val tables = d.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
            val counts = tables.associateWith { t -> d.queryLong("SELECT COUNT(*) FROM \"" + t.replace("\"", "\"\"") + "\"") }
            val heads = mutableListOf<BackupHead>()
            d.executeQuery(
                null,
                "SELECT e.node, e.seq, e.hash FROM events e WHERE e.seq = (SELECT MAX(x.seq) FROM events x WHERE x.node = e.node) ORDER BY e.node",
                { c ->
                    while (c.next().value) heads += BackupHead(c.getString(0)!!, c.getLong(1)!!, c.getString(2)!!)
                    QueryResult.Unit
                },
                0,
            )
            BackupManifest(version, counts, heads, encrypted)
        } }
    }

    private fun openSnapshot(db: File): SqlDriver = openSnapshotWithMode(db).first

    /** Opens a snapshot read-only-in-practice: dev passphrase first, plain SQLite if the copy is unencrypted. */
    private fun openSnapshotWithMode(db: File): Pair<SqlDriver, Boolean> {
        val keyed = rawDriver(db)
        if (runCatching { keyed.queryLong("SELECT COUNT(*) FROM sqlite_master") }.isSuccess) return keyed to true
        keyed.close()
        val plain = JdbcSqliteDriver("jdbc:sqlite:file:" + db.absolutePath.replace('\\', '/'))
        // Throws if neither works; close first so the sandbox / temp file can be deleted on Windows.
        runCatching { plain.queryLong("SELECT COUNT(*) FROM sqlite_master") }.onFailure { plain.close() }.getOrThrow()
        return plain to false
    }

    /** H1: key in connection properties, never in the URL ([SqlCipherKeys]). */
    private fun rawDriver(file: File): SqlDriver = JdbcSqliteDriver(SqlCipherKeys.url(file), SqlCipherKeys.properties(dbKey()))

    private fun SqlDriver.queryLong(sql: String): Long =
        executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    private fun SqlDriver.queryString(sql: String): String =
        executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getString(0) ?: "" else "") }, 0).value

    private fun SqlDriver.queryStrings(sql: String): List<String> =
        executeQuery(null, sql, { c ->
            val out = mutableListOf<String>()
            while (c.next().value) out += c.getString(0) ?: ""
            QueryResult.Value(out)
        }, 0).value

    companion object {
        /** Legacy plaintext identity file (pre-H1); migrated into [BackupIdentityStore.WRAPPED_FILE]. */
        const val IDENTITY_FILE = BackupIdentityStore.PLAIN_FILE
        const val SETTINGS_FILE = "backup.json"
        const val KEEP_DAILY = 7
        const val KEEP_WEEKLY = 4
        const val KEEP_MONTHLY = 6

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
