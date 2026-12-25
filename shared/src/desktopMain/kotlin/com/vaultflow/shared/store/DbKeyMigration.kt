package com.vaultflow.shared.store

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.Connection

/**
 * H1 in-place rekey of the Desk database from the Slice 2 dev passphrase to the wrapped raw key.
 *
 * Runs before anything else opens the DB (Desk composition root, inside `openDatabase`). Steps for an
 * un-migrated DB:
 *  1. [Step.KEY_READY]      the wrapped key exists on disk (created + durably written by the provider first);
 *  2. [Step.BACKUP_WRITTEN] `<db>.h1-backup` = byte copy of the dev-key DB, fsynced and verified to open with
 *                           the dev passphrase with the same fingerprint (row counts + per-node hash-chain heads);
 *  3. [Step.REKEYED]        `PRAGMA rekey` to the raw key (SQLite re-encrypts every page in one transaction);
 *  4. [Step.VERIFIED]       reopen with the raw key: fingerprint must equal step 2, else restore the backup;
 *  5. [Step.MARKER_WRITTEN] local marker `h1-migration.json` (status, counts, time; never key material);
 *  6. [Step.BACKUP_DELETED] the backup is deleted, only now.
 *
 * Crash safety: every later run first probes which key opens the DB, so a crash between any two steps leaves a
 * DB that opens with one of the two keys, and the next run finishes (or redoes) the work. If the DB opens with
 * neither key (torn rekey), a verified backup is restored (the broken file is kept as `<db>.h1-failed-<ms>`,
 * never deleted). Nothing unverified is ever deleted. Idempotent: an already-migrated DB is only probed.
 *
 * Cipher settings are unchanged (SQLCipher v4 / `legacy=4`); only the key changes.
 */
class DbKeyMigration(
    private val dbFile: File,
    private val keyProvider: DbKeyProvider,
    private val markerFile: File,
    private val clockNowMs: () -> Long = { System.currentTimeMillis() },
    private val devKey: DbKey = DbKey.DEV,
    /** Test hook: called after each completed step; throwing simulates a crash right there. */
    private val afterStep: (Step) -> Unit = {},
) {
    enum class Step { KEY_READY, BACKUP_WRITTEN, REKEYED, VERIFIED, MARKER_WRITTEN, BACKUP_DELETED }

    enum class Status {
        /** No DB yet: it will be created with the raw key. */
        FRESH_RAW_KEY,
        /** DB already opens with the raw key (nothing to do). */
        ALREADY_MIGRATED,
        /** This run rekeyed dev passphrase → raw key. */
        MIGRATED,
        /** The DB was unreadable after an interrupted rekey; the verified backup was restored and migrated. */
        RECOVERED_FROM_BACKUP,
        /** A rekey attempt started (marker only; a crash leaves this so the next run re-verifies). */
        IN_PROGRESS,
        /** Migration failed safely; the DB still uses the dev passphrase (see [Outcome.detail]). */
        FAILED_KEPT_DEV,
    }

    /** Row counts per table + per-node hash-chain heads. Contains no user content beyond counts/hashes. */
    data class Fingerprint(val events: Long, val heads: String, val tableRows: Map<String, Long>) {
        val totalRows: Long get() = tableRows.values.sum()
    }

    class Outcome(
        val key: DbKey,
        val status: Status,
        val fingerprint: Fingerprint?,
        val detail: String,
        val tookMs: Long,
    ) {
        override fun toString(): String =
            "Outcome(status=$status, key=${key.mode}, events=${fingerprint?.events}, rows=${fingerprint?.totalRows}, detail=$detail, ms=$tookMs)"
    }

    val backupFile: File get() = File(dbFile.parentFile, dbFile.name + BACKUP_SUFFIX)

    fun run(): Outcome = runOnce(allowRecovery = true, start = clockNowMs())

    private fun runOnce(allowRecovery: Boolean, start: Long): Outcome {
        if (!dbFile.exists()) {
            if (backupFile.exists() && opens(backupFile, devKey)) {
                // A crash in the middle of a restore: put the verified backup back first.
                copyDurably(backupFile, dbFile)
                return runOnce(allowRecovery, start)
            }
            val raw = DbKey.Raw(keyProvider.loadOrCreateKey().wiped())
            afterStep(Step.KEY_READY)
            writeMarker(Status.FRESH_RAW_KEY, null, "new database created with the raw key")
            return Outcome(raw, Status.FRESH_RAW_KEY, null, "new database", clockNowMs() - start)
        }

        val stored: DbKey.Raw? = if (keyProvider.hasKey()) {
            try {
                DbKey.Raw(keyProvider.loadOrCreateKey().wiped())
            } catch (t: Throwable) {
                // Never replace an unreadable wrapped key. A DB still on the dev key keeps working on it.
                if (opens(dbFile, devKey)) return keptDev(start, "wrapped key unreadable (${t::class.simpleName}); still on the dev key")
                throw DbKeyUnavailableException("the wrapped database key cannot be unwrapped (${t::class.simpleName})", t)
            }
        } else {
            null
        }

        if (stored != null && opens(dbFile, stored)) {
            val fp = fingerprint(dbFile, stored)
            if (backupFile.exists()) {
                if (markerStatus() in VERIFIED_STATUSES) {
                    // Verified earlier; only the delete did not happen (crash / file lock). The app may have
                    // written since, so never compare against (or restore) this stale backup.
                    deleteBackup()
                    return Outcome(stored, Status.ALREADY_MIGRATED, fp, "already migrated; stale backup removed", clockNowMs() - start)
                }
                // Crash after REKEYED, before MARKER_WRITTEN: nothing has used the DB since. Verify, then finish.
                val bak = fingerprintOrNull(backupFile, devKey)
                if (bak == null) {
                    writeMarker(Status.MIGRATED, fp, "migrated; backup kept (could not verify it)")
                    return Outcome(stored, Status.MIGRATED, fp, "migrated; backup kept (could not verify it)", clockNowMs() - start)
                }
                if (bak != fp) {
                    if (!allowRecovery) {
                        return Outcome(stored, Status.MIGRATED, fp, "backup kept: fingerprint mismatch", clockNowMs() - start)
                    }
                    restoreBackup()
                    return runOnce(allowRecovery = false, start = start).asRecovered()
                }
                afterStep(Step.VERIFIED)
                writeMarker(Status.MIGRATED, fp, "finished an interrupted migration")
                afterStep(Step.MARKER_WRITTEN)
                deleteBackup()
                afterStep(Step.BACKUP_DELETED)
                return Outcome(stored, Status.MIGRATED, fp, "finished an interrupted migration", clockNowMs() - start)
            }
            if (!markerFile.exists()) writeMarker(Status.ALREADY_MIGRATED, fp, "database already uses the raw key")
            return Outcome(stored, Status.ALREADY_MIGRATED, fp, "already migrated", clockNowMs() - start)
        }

        if (opens(dbFile, devKey)) return migrateFromDev(stored, start)

        // Opens with neither key: an interrupted rekey. Only a backup that opens with the dev key can help.
        if (allowRecovery && backupFile.exists() && opens(backupFile, devKey)) {
            restoreBackup()
            return runOnce(allowRecovery = false, start = start).asRecovered()
        }
        throw DbKeyUnavailableException(
            "${dbFile.name} opens with neither the wrapped key nor the dev passphrase" +
                if (stored == null) " (no wrapped key stored)" else "",
        )
    }

    private fun migrateFromDev(stored: DbKey.Raw?, start: Long): Outcome {
        // 1. key durably stored BEFORE any byte of the DB changes.
        val raw = stored ?: try {
            DbKey.Raw(keyProvider.loadOrCreateKey().wiped())
        } catch (t: Throwable) {
            return keptDev(start, "cannot create the wrapped key (${t::class.simpleName})")
        }
        afterStep(Step.KEY_READY)
        writeMarker(Status.IN_PROGRESS, null, "rekey started")

        // 2. verified backup.
        val source = fingerprint(dbFile, devKey) // also rolls back any hot journal before the copy
        if (backupFile.exists()) backupFile.delete() // stale copy of an attempt that never rekeyed
        copyDurably(dbFile, backupFile)
        val bak = runCatching { fingerprint(backupFile, devKey) }.getOrNull()
        if (bak != source) {
            backupFile.delete() // our own copy, and it is the bad one; the DB itself is untouched
            return keptDev(start, "backup copy did not verify")
        }
        afterStep(Step.BACKUP_WRITTEN)

        // 3. rekey in place.
        try {
            SqlCipherKeys.connect(dbFile, devKey).use { c ->
                c.createStatement().use { it.execute("PRAGMA rekey = ${SqlCipherKeys.rekeyLiteral(raw)}") }
            }
        } catch (t: Throwable) {
            val redacted = SqlCipherKeys.redact(t, devKey, raw)
            if (!opens(dbFile, devKey) || fingerprintOrNull(dbFile, devKey) != source) restoreBackup()
            return keptDev(start, "rekey failed (${redacted::class.simpleName})")
        }
        afterStep(Step.REKEYED)

        // 4. verify with the new key.
        val after = fingerprintOrNull(dbFile, raw)
        if (after != source) {
            restoreBackup()
            return keptDev(start, "rekeyed database did not verify; backup restored")
        }
        afterStep(Step.VERIFIED)

        // 5. marker, 6. delete backup.
        writeMarker(Status.MIGRATED, after, "rekeyed from the dev passphrase")
        afterStep(Step.MARKER_WRITTEN)
        deleteBackup()
        afterStep(Step.BACKUP_DELETED)
        return Outcome(raw, Status.MIGRATED, after, "rekeyed from the dev passphrase", clockNowMs() - start)
    }

    private fun keptDev(start: Long, detail: String): Outcome {
        val fp = fingerprintOrNull(dbFile, devKey)
        runCatching { writeMarker(Status.FAILED_KEPT_DEV, fp, detail) }
        return Outcome(devKey, Status.FAILED_KEPT_DEV, fp, detail, clockNowMs() - start)
    }

    private fun Outcome.asRecovered(): Outcome =
        if (status == Status.MIGRATED || status == Status.ALREADY_MIGRATED) {
            runCatching { writeMarker(Status.RECOVERED_FROM_BACKUP, fingerprint, "restored the verified backup, then migrated") }
            Outcome(key, Status.RECOVERED_FROM_BACKUP, fingerprint, "restored the verified backup, then migrated", tookMs)
        } else {
            this
        }

    /** Keeps the unreadable DB as `<db>.h1-failed-<ms>` and copies the verified backup back in place. */
    private fun restoreBackup() {
        check(backupFile.exists()) { "no backup to restore" }
        if (dbFile.exists()) {
            val failed = File(dbFile.parentFile, "${dbFile.name}.h1-failed-${clockNowMs()}")
            Files.move(dbFile.toPath(), failed.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        File(dbFile.parentFile, dbFile.name + "-journal").takeIf { it.exists() }?.let { j ->
            Files.move(j.toPath(), File(j.parentFile, j.name + ".h1-failed-${clockNowMs()}").toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        copyDurably(backupFile, dbFile)
    }

    /** Not fatal when the delete fails: the migration is verified (marker written); the next start retries. */
    private fun deleteBackup() {
        if (backupFile.exists()) backupFile.delete()
    }

    /** Status recorded by the last run, or null (no / unreadable marker). */
    fun markerStatus(): Status? {
        if (!markerFile.exists()) return null
        val text = runCatching { markerFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val name = Regex("\"status\":\"([A-Z_]+)\"").find(text)?.groupValues?.get(1) ?: return null
        return Status.entries.firstOrNull { it.name == name }
    }

    private fun writeMarker(status: Status, fp: Fingerprint?, detail: String) {
        markerFile.parentFile?.mkdirs()
        val json = buildString {
            append("{\"status\":\"").append(status.name).append('"')
            append(",\"at\":").append(clockNowMs())
            fp?.let {
                append(",\"events\":").append(it.events)
                append(",\"rows\":").append(it.totalRows)
            }
            append(",\"detail\":\"").append(detail.replace("\"", "'")).append("\"}")
        }
        val tmp = File(markerFile.parentFile, markerFile.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(json.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        Files.move(tmp.toPath(), markerFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun opens(file: File, key: DbKey): Boolean = runCatching {
        SqlCipherKeys.connect(file, key).use { c -> c.scalarLong("SELECT count(*) FROM sqlite_master") }
    }.isSuccess

    private fun fingerprintOrNull(file: File, key: DbKey): Fingerprint? = runCatching { fingerprint(file, key) }.getOrNull()

    private fun ByteArray.wiped(): ByteArray {
        val copy = copyOf()
        fill(0)
        return copy
    }

    companion object {
        const val BACKUP_SUFFIX = ".h1-backup"
        private val VERIFIED_STATUSES = setOf(Status.MIGRATED, Status.ALREADY_MIGRATED, Status.RECOVERED_FROM_BACKUP)

        fun fingerprint(file: File, key: DbKey): Fingerprint = SqlCipherKeys.connect(file, key).use { c -> fingerprint(c) }

        fun fingerprint(c: Connection): Fingerprint {
            val tables = mutableListOf<String>()
            c.createStatement().use { s ->
                s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { r ->
                    while (r.next()) tables += r.getString(1)
                }
            }
            val rows = tables.associateWith { t -> c.scalarLong("SELECT count(*) FROM \"" + t.replace("\"", "\"\"") + "\"") }
            val events = if ("events" in tables) c.scalarLong("SELECT count(*) FROM events") else 0L
            val heads = if ("events" in tables) {
                c.createStatement().use { s ->
                    s.executeQuery(
                        "SELECT e.node, e.seq, e.hash FROM events e " +
                            "JOIN (SELECT node, max(seq) AS m FROM events GROUP BY node) h ON e.node = h.node AND e.seq = h.m " +
                            "ORDER BY e.node",
                    ).use { r ->
                        buildString {
                            while (r.next()) append(r.getString(1)).append(':').append(r.getLong(2)).append(':').append(r.getString(3)).append(';')
                        }
                    }
                }
            } else {
                ""
            }
            return Fingerprint(events, heads, rows)
        }

        private fun Connection.scalarLong(sql: String): Long = createStatement().use { s ->
            s.executeQuery(sql).use { r -> if (r.next()) r.getLong(1) else 0L }
        }

        private fun copyDurably(from: File, to: File) {
            val tmp = File(to.parentFile, to.name + ".tmp")
            Files.copy(from.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            FileOutputStream(tmp, true).use { it.fd.sync() }
            Files.move(tmp.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
