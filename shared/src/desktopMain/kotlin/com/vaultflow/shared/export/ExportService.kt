package com.vaultflow.shared.export

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.store.DbKey
import com.vaultflow.shared.store.DesktopDbFactory
import java.io.File
import java.io.IOException

/** Result of one export: the new folder and what went into it. */
data class ExportResult(val folder: File, val report: ExportReport)

/**
 * Desk "Export my data" (product review pick #5): writes [ReadableExportBuilder] output into a NEW folder
 * `vaultflow-export-YYYYMMDD-HHmmss` inside the folder the owner picked. Plaintext on purpose (the UI warns).
 * - Every file name comes from [ReadableExportBuilder.safeFileName] (`[a-z0-9_]` + fixed suffix) and is checked
 *   to resolve inside the new folder (no traversal, no absolute paths, no overwrite).
 * - Refuses a target inside [forbiddenRoots] (the VaultFlow profile: keys, DB, backups live there).
 */
class ExportService(
    private val openDriver: () -> SqlDriver,
    private val forbiddenRoots: List<File> = emptyList(),
) {
    fun export(parent: File, options: ExportOptions, nowMs: Long): ExportResult {
        val parentDir = parent.canonicalFile
        if (!parentDir.isDirectory) throw IOException("Pick an existing folder")
        for (root in forbiddenRoots) {
            val r = root.canonicalFile
            if (parentDir == r || parentDir.path.startsWith(r.path + File.separator)) {
                throw IOException("Pick a folder outside the ${com.vaultflow.shared.AppBrand.NAME} profile")
            }
        }
        val folder = newFolder(parentDir, nowMs)
        val driver = openDriver()
        try {
            // One read transaction = one connection + one consistent snapshot for every file.
            val report = object : TransacterImpl(driver) {}.transactionWithResult {
                ReadableExportBuilder(driver).export(options, { name, text -> writeInside(folder, name, text) }, nowMs)
            }
            return ExportResult(folder, report)
        } finally {
            runCatching { driver.close() }
        }
    }

    private fun newFolder(parent: File, nowMs: Long): File {
        val base = "vaultflow-export-" + stamp(nowMs)
        for (i in 0 until 100) {
            val f = File(parent, if (i == 0) base else "$base-$i")
            if (f.mkdir()) return f
        }
        throw IOException("Could not create the export folder")
    }

    companion object {
        /** Desk: a separate read connection on the profile DB with the live key; the profile itself is forbidden. */
        fun forProfile(profileDir: File, dbFile: File, key: () -> DbKey): ExportService =
            ExportService(openDriver = { DesktopDbFactory().openExisting(dbFile, key()) }, forbiddenRoots = listOf(profileDir))

        private val ALLOWED = Regex("""[a-z0-9_]{1,64}\.(csv|jsonl|txt)|README\.txt""")

        /** Writes one file; refuses any name that is not a plain allowed file name resolving inside [folder]. */
        fun writeInside(folder: File, name: String, text: String) {
            if (!ALLOWED.matches(name)) throw IOException("refused export file name")
            val dir = folder.canonicalFile
            val target = File(dir, name).canonicalFile
            if (target.parentFile != dir) throw IOException("refused export path")
            if (target.exists()) throw IOException("refused to overwrite an existing file")
            target.writeText(text, Charsets.UTF_8)
        }

        /** `YYYYMMDD-HHmmss` in IST. */
        fun stamp(nowMs: Long): String =
            ReadableExportBuilder.istText(nowMs).replace("-", "").replace(":", "").replace(" ", "-")
    }
}
