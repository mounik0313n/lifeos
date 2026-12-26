package com.vaultflow.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.engines.DirectBootReconciler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.store.AndroidDbFactory
import com.vaultflow.shared.store.DbState
import com.vaultflow.shared.store.DbOpenFailedException
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.userVersion

/**
 * First-start timings and failures under VF_APP (phone audit 2026-12-26): key migration ms, DB open + migrate ms,
 * re-arm ms, then START_DONE or START_FAILED. Class names, counts and ms only, never content or key material.
 */
class StartTimings {
    private val t0 = SystemClock.elapsedRealtime()
    @Volatile private var keyMs = -1L
    @Volatile private var migrateMs = -1L
    @Volatile private var rearmMs = -1L

    fun <T> key(block: () -> T): T = timed({ keyMs = it }, block)

    /** Opens the driver and forces the (lazy) open so migration + schema repair run, and are timed, here. */
    fun openDb(factory: AndroidDbFactory, driver: () -> SqlDriver): VaultFlowDatabase {
        val before = SystemClock.elapsedRealtime()
        val opened = driver() // runs [key] inside
        opened.userVersion()
        migrateMs = SystemClock.elapsedRealtime() - before - keyMs.coerceAtLeast(0)
        Log.i(TAG, "DB_OPEN keyMs=$keyMs migrateMs=$migrateMs ${factory.lastSchemaReport?.counts() ?: "no_migration"}")
        return VaultFlowDatabase(opened)
    }

    suspend fun rearm(block: suspend () -> Unit) {
        val s = SystemClock.elapsedRealtime()
        block()
        rearmMs = SystemClock.elapsedRealtime() - s
    }

    fun stepFailed(step: String, t: Throwable) = Log.e(TAG, "START_STEP_FAILED step=$step ${reason(t)}")

    fun failed(stage: String, t: Throwable) = Log.e(TAG, "START_FAILED stage=$stage ${reason(t)} totalMs=${SystemClock.elapsedRealtime() - t0}")

    fun done() = Log.i(TAG, "START_DONE keyMs=$keyMs migrateMs=$migrateMs rearmMs=$rearmMs totalMs=${SystemClock.elapsedRealtime() - t0}")

    private inline fun <T> timed(set: (Long) -> Unit, block: () -> T): T {
        val s = SystemClock.elapsedRealtime()
        try { return block() } finally { set(SystemClock.elapsedRealtime() - s) }
    }

    companion object {
        const val TAG = "VF_APP"

        fun reason(t: Throwable): String {
            var root = t // unwrap DbOpenFailedException (and any coroutine stack-trace-recovery copy of it)
            while (root is DbOpenFailedException) root = root.cause ?: break
            return "reason=${root::class.simpleName}" + (root.cause?.let { " cause=${it::class.simpleName}" } ?: "")
        }

        fun uncaught(t: Throwable) = Log.e(TAG, "UNCAUGHT ${reason(t)}")
    }
}

/** Direct-boot hand-over (fires/actions recorded before unlock) + full re-arm. */
object DirectBootRearm {
    suspend fun run(context: Context, ready: DbState.Ready, engine: ReminderEngine) {
        val dps = DirectBootAlarmStore(context)
        val fires = dps.loadPendingFires()
        val actions = dps.loadPendingActions()
        if (fires.isNotEmpty() || actions.isNotEmpty()) {
            DirectBootReconciler.reconcile(
                engine = engine,
                lastFiredLookup = { id -> ready.database.vaultFlowQueries.selectReminderById(id).executeAsOneOrNull()?.last_fired },
                fires = fires,
                actions = actions,
            )
            dps.clearPendingFires()
            dps.clearPendingActions()
        }
        engine.rearmAll(System.currentTimeMillis())
    }
}
