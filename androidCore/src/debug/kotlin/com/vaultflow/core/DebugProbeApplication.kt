package com.vaultflow.core

import android.content.Context
import android.os.StrictMode
import android.os.UserManager
import android.util.Log
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.DbProbe
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.runBlocking

/**
 * Debug-only SQLCipher + FTS5 + JSON + EventStore probe.
 * Uses a throwaway database deleted immediately after the run.
 * Logs per-step PASS/FAIL lines under VF_DB_PROBE; stack traces only in src/debug.
 */
class DebugProbeApplication : VaultFlowApplication() {
    override fun onCreate() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .penaltyLog()
                .build(),
        )
        super.onCreate()
        val um = getSystemService(Context.USER_SERVICE) as UserManager
        if (!um.isUserUnlocked) {
            Log.i(TAG, "SKIPPED_LOCKED_BOOT")
            return
        }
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
        var appendOk = false
        var undoRedoOk = false
        var replayOk = false
        var chainOk = false
        var reopenOk = false
        var headerOk = false
        var cleanupOk = false

        try {
            val parent = dbFile.parentFile
            dirOk = parent != null && (parent.isDirectory || parent.mkdirs())
            Log.i(TAG, "DIR=${status(dirOk)}")

            val factory = AndroidDbFactory(this)
            driver = factory.createDriver(dbName)
            openOk = true
            Log.i(TAG, "OPEN=PASS")

            val db = VaultFlowDatabase(driver)
            db.vaultFlowQueries.insertCard(
                id = "probe-card-1",
                kind = "probe",
                ref = null,
                severity = "info",
                created_at = 0L,
            )
            writeOk = db.vaultFlowQueries.selectAllCards().executeAsList().size == 1
            Log.i(TAG, "WRITE=${status(writeOk)}")

            val probeReport = DbProbe.runChecks(driver, encryptedHeaderOk = false)
            fts5Ok = probeReport.fts5Ok
            jsonOk = probeReport.jsonOk
            Log.i(TAG, "FTS5=${status(fts5Ok)}")
            Log.i(TAG, "JSON=${status(jsonOk)}")

            val evReport = runBlocking { DbProbe.runEventStoreChecks(db) }
            appendOk = evReport.appendOk
            undoRedoOk = evReport.undoRedoKeepsEditOk
            replayOk = evReport.replayEqualsLiveOk
            chainOk = evReport.chainVerifyOk
            Log.i(TAG, "APPEND=${status(appendOk)}")
            Log.i(TAG, "UNDO_REDO_KEEPS_EDIT=${status(undoRedoOk)}")
            Log.i(TAG, "REPLAY_EQUALS_LIVE=${status(replayOk)}")
            Log.i(TAG, "CHAIN_VERIFY=${status(chainOk)}")

            // Close and reopen the probe DB to verify persistence across reopen.
            driver.close()
            driver = null

            val reopenedDriver = factory.createDriver(dbName)
            driver = reopenedDriver
            val reopenedItem = VaultFlowDatabase(reopenedDriver)
                .vaultFlowQueries
                .selectItemById("probe-item-1")
                .executeAsOneOrNull()
            reopenOk = reopenedItem != null && reopenedItem.title == "Edited"
            Log.i(TAG, "REOPEN_KEEPS_DATA=${status(reopenOk)}")

            driver.close()
            driver = null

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
            Log.e(TAG, "EXCEPTION=${t::class.java.name}: ${t.message}", t)
            if (!dirOk) Log.e(TAG, "DIR=FAIL")
            if (!openOk) Log.e(TAG, "OPEN=FAIL")
            if (!writeOk) Log.e(TAG, "WRITE=FAIL")
            if (!fts5Ok) Log.e(TAG, "FTS5=FAIL")
            if (!jsonOk) Log.e(TAG, "JSON=FAIL")
            if (!appendOk) Log.e(TAG, "APPEND=FAIL")
            if (!undoRedoOk) Log.e(TAG, "UNDO_REDO_KEEPS_EDIT=FAIL")
            if (!replayOk) Log.e(TAG, "REPLAY_EQUALS_LIVE=FAIL")
            if (!chainOk) Log.e(TAG, "CHAIN_VERIFY=FAIL")
            if (!reopenOk) Log.e(TAG, "REOPEN_KEEPS_DATA=FAIL")
            if (!headerOk) Log.e(TAG, "SQLCIPHER_HEADER=FAIL")
        } finally {
            runCatching { driver?.close() }
            runCatching { deleteDatabase(dbName) }
            cleanupOk = !dbFile.exists()
            Log.i(TAG, "CLEANUP=${status(cleanupOk)}")
            val overallOk = dirOk && openOk && writeOk && fts5Ok && jsonOk &&
                appendOk && undoRedoOk && replayOk && chainOk && reopenOk && headerOk && cleanupOk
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
