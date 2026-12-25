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
import java.io.RandomAccessFile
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
    /**
     * True only for legacy (pre audit 2026-12-26 #1) backups whose snapshot kept the live SQLCipher key. Since the fix
     * the snapshot is decrypted before age encryption (always false): age is the only layer.
     */
    val encryptedCopy: Boolean,
)

@Serializable
private data class BackupSettings(val recipient: String)

/**
 * Desk encrypted backup (ARCHITECTURE §11 job I, §19): `VACUUM INTO` a temp file in the profile →
 * `PRAGMA rekey = ''` on that temp copy (plain SQLite) → age v1 X25519 ([AgeV1]) →
 * `<profile>/backups/vaultflow-<day>-<ms>.age` → temp overwritten + deleted → row in device-local `local_backups`.
 * Retention keeps the newest backup per day (7), ISO week (4) and month (6).
 *
 * Audit 2026-12-26 #1: the snapshot inside the `.age` used to stay keyed with the DPAPI-bound DB key, so no other
 * machine could ever open it. Now age is the ONLY layer: `age -d -i identity.txt x.age > x.db` gives a standard
 * SQLite file. Chosen over "put the raw DB key inside the age payload" because recovery then needs only the age
 * identity and stock tools (no custom container format, no SQLCipher build), and the live key never leaves DPAPI.
 * Cost: a plaintext temp file exists in the profile for the seconds age encryption takes; it is zero-overwritten and
 * deleted right after, and any leftover from a crash is wiped at the next backup / start.
 *
 * Keys: an age X25519 identity is generated on first use (age-keygen format) and stored through
 * [BackupIdentityStore]: H1 = DPAPI-wrapped `<profile>/keys/backup-identity.dpapi` (a legacy plaintext
 * `backup-identity.txt` is migrated once, crash-safely). The recipient is ALWAYS derived from that identity;
 * `backup.json` is a mirror and a mismatch fails loudly (audit #18: never back up to a key the owner does not hold).
 * Restore drill: decrypt into a sandbox dir with the age identity ONLY, open it as plain SQLite (never the live key),
 * compare per-table row counts + per-node hash-chain heads with the manifest, `PRAGMA integrity_check`, check every
 * head still exists in the live log, wipe.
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
        runCatching { wipeStaleSnapshots() }
    }
    private val settingsFile = File(profileDir, SETTINGS_FILE)
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    /**
     * The backup recipient, derived from the identity (audit #18). Throws [IllegalStateException] when `backup.json`
     * names a different recipient, or names one while the identity is missing: backing up to it would produce files
     * nobody on this profile can decrypt (and a fresh identity would silently orphan every older backup).
     */
    @Synchronized
    fun ensureKeys(nowMs: Long): AgeRecipient {
        identity.migrate()
        val configured = if (settingsFile.exists()) {
            runCatching { json.decodeFromString(BackupSettings.serializer(), settingsFile.readText()).recipient.trim() }.getOrNull()
        } else {
            null
        }
        if (!identity.exists()) {
            check(configured == null) {
                "backup recipient in $SETTINGS_FILE has no backup identity on this profile: restore the identity (recovery key) or remove $SETTINGS_FILE"
            }
            identity.create(AgeIdentity.generate(random).toIdentityFile(Instant.ofEpochMilli(nowMs).toString()))
        }
        val recipient = AgeIdentity.parseFile(identity.read()).first().recipient
        val expected = recipient.encode()
        if (configured == null) {
            settingsFile.writeText(json.encodeToString(BackupSettings.serializer(), BackupSettings(expected)))
        } else {
            check(configured == expected) {
                "backup recipient in $SETTINGS_FILE does not match the backup identity's public key: refusing to back up"
            }
        }
        return recipient
    }

    override suspend fun backup(day: String, nowMs: Long): BackupInfo = withContext(Dispatchers.IO) {
        val recipient = ensureKeys(nowMs)
        val tmpDir = File(backupDir, "tmp").apply { mkdirs() }
        val snapshot = File(tmpDir, "$SNAPSHOT_PREFIX$nowMs.db")
        val out = File(backupDir, "vaultflow-$day-$nowMs.age")
        try {
            wipeStaleSnapshots()
            rawDriver(dbFile).use { d ->
                d.execute(null, "VACUUM INTO '" + snapshot.absolutePath.replace("'", "''") + "'", 0)
            }
            // Audit #1: drop the live (DPAPI-bound) key from the copy, so only the age identity is needed to restore.
            decryptInPlace(snapshot)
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
            wipe(snapshot)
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
            sandbox.listFiles().orEmpty().forEach(::wipe) // plaintext restore copy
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
        // Audit #1: identity only. A snapshot that does not open as plain SQLite is a legacy keyed copy: it would only
        // ever open on this profile, so it is reported as NOT restorable instead of being opened with the live key.
        val plain = runCatching { openPlain(restored) }.getOrNull()
            ?: return DrillReport(id, false, "snapshot is not plain SQLite (legacy keyed backup: not restorable elsewhere)")
        plain.close()
        val actual = measure(restored)
        val integrity = openPlain(restored).use { d -> d.queryString("PRAGMA integrity_check") }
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
                " (opened with the age identity only)",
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

    /** Measures a PLAIN snapshot (never opened with the live key). */
    private fun measure(db: File): BackupManifest {
        val driver = openPlain(db)
        val encrypted = false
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

    /** Opens [db] as plain SQLite (no key). Throws if it is not a plain database; closes first (Windows file locks). */
    private fun openPlain(db: File): SqlDriver {
        val plain = JdbcSqliteDriver("jdbc:sqlite:file:" + db.absolutePath.replace('\\', '/'))
        runCatching { plain.queryLong("SELECT COUNT(*) FROM sqlite_master") }.onFailure { plain.close() }.getOrThrow()
        return plain
    }

    /** `PRAGMA rekey = ''` with the live key on the temp copy: SQLite3MultipleCiphers rewrites every page unencrypted. */
    private fun decryptInPlace(snapshot: File) {
        SqlCipherKeys.connect(snapshot, dbKey()).use { c ->
            c.createStatement().use { it.execute("PRAGMA rekey = ''") }
        }
    }

    /** Best-effort secure delete of a plaintext temp file (+ its journal): zero-overwrite, sync, delete. */
    private fun wipe(file: File) {
        for (f in listOf(file, File(file.path + "-journal"), File(file.path + "-wal"), File(file.path + "-shm"))) {
            if (!f.exists()) continue
            runCatching {
                RandomAccessFile(f, "rw").use { raf ->
                    val zeros = ByteArray(64 * 1024)
                    var left = raf.length()
                    raf.seek(0)
                    while (left > 0) {
                        val n = minOf(left, zeros.size.toLong()).toInt()
                        raf.write(zeros, 0, n)
                        left -= n
                    }
                    raf.fd.sync()
                }
            }
            f.delete()
        }
    }

    /** A crash between `VACUUM INTO` and the final wipe can leave a plaintext snapshot behind: wipe it. */
    private fun wipeStaleSnapshots() {
        File(backupDir, "tmp").listFiles().orEmpty().filter { it.name.startsWith(SNAPSHOT_PREFIX) }.forEach(::wipe)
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
        private const val SNAPSHOT_PREFIX = "snapshot-"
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
