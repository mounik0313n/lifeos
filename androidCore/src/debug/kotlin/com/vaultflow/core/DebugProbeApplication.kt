package com.vaultflow.core

import android.app.Application
import android.util.Log
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.DbProbe
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Debug-only SQLCipher + FTS5 + JSON probe.
 * Uses a throwaway database deleted immediately after the run.
 * Logs per-step PASS/FAIL lines under VF_DB_PROBE; stack traces only in src/debug.
 */
class DebugProbeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Thread({ runProbe() }, "vf-db-probe").apply {
            isDaemon = true
            start()
        }
    }

    private fun runProbe() {
        val dbName = "vf_probe_tmp.db"
        val dbFile = getDatabasePath(dbName)
        deleteDatabase(dbName)

        var driver: SqlDriver? = null
        var dirOk = false
        var openOk = false
        var writeOk = false
        var fts5Ok = false
        var jsonOk = false
        var headerOk = false
        var cleanupOk = false

        try {
            // 1. Ensure parent databases/ directory exists on fresh installs.
            val parent = dbFile.parentFile
            dirOk = parent != null && (parent.isDirectory || parent.mkdirs())
            Log.i(TAG, "DIR=${status(dirOk)}")

            // 2. Open lazy AndroidSqliteDriver backed by SQLCipher.
            val factory = AndroidDbFactory(this)
            driver = factory.createDriver(dbName)
            openOk = true
            Log.i(TAG, "OPEN=PASS")

            // 3. Force DB creation and a real write BEFORE reading the raw file header
            //    (AndroidSqliteDriver is lazy: the file does not exist until first write).
            val db = VaultFlowDatabase(driver)
            db.vaultFlowQueries.insertCard(
                id = "probe-card-1",
                kind = "probe",
                ref = null,
                severity = "info",
                created_at = 0L,
            )
            val cardCount = db.vaultFlowQueries.selectAllCards().executeAsList().size
            writeOk = cardCount == 1
            Log.i(TAG, "WRITE=${status(writeOk)}")

            // 4. Verify FTS5 and JSON while driver is open.
            val probeReport = DbProbe.runChecks(driver, encryptedHeaderOk = false)
            fts5Ok = probeReport.fts5Ok
            jsonOk = probeReport.jsonOk
            Log.i(TAG, "FTS5=${status(fts5Ok)}")
            Log.i(TAG, "JSON=${status(jsonOk)}")

            // 5. Close driver so SQLCipher flushes/releases the file before reading raw bytes.
            driver.close()
            driver = null

            // 6. Inspect raw first 16 bytes — must NOT be plaintext "SQLite format 3\0".
            val header = dbFile.inputStream().use { inp ->
                ByteArray(16).also { buf ->
                    val read = inp.read(buf)
                    if (read < 16) {
                        Log.e(TAG, "SQLCIPHER_HEADER=FAIL (read=$read bytes, exists=${dbFile.exists()})")
                    }
                }
            }
            headerOk = DbProbe.isEncryptedHeader(header)
            Log.i(TAG, "SQLCIPHER_HEADER=${status(headerOk)}")
        } catch (t: Throwable) {
            // Stack trace logging is strictly in src/debug and contains no user data.
            Log.e(TAG, "EXCEPTION=${t::class.java.name}: ${t.message}", t)
            if (!dirOk) Log.e(TAG, "DIR=FAIL")
            if (!openOk) Log.e(TAG, "OPEN=FAIL")
            if (!writeOk) Log.e(TAG, "WRITE=FAIL")
            if (!fts5Ok) Log.e(TAG, "FTS5=FAIL")
            if (!jsonOk) Log.e(TAG, "JSON=FAIL")
            if (!headerOk) Log.e(TAG, "SQLCIPHER_HEADER=FAIL")
        } finally {
            runCatching { driver?.close() }
            runCatching { deleteDatabase(dbName) }
            cleanupOk = !dbFile.exists()
            Log.i(TAG, "CLEANUP=${status(cleanupOk)}")
            val overallOk = dirOk && openOk && writeOk && fts5Ok && jsonOk && headerOk && cleanupOk
            if (overallOk) {
                Log.i(TAG, "OVERALL=PASS")
            } else {
                Log.e(TAG, "OVERALL=FAIL")
            }
        }
    }

    private fun status(ok: Boolean): String = if (ok) "PASS" else "FAIL"

    companion object {
        private const val TAG = "VF_DB_PROBE"
    }
}
