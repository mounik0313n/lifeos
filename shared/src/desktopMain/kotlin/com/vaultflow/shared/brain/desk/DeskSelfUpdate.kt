package com.vaultflow.shared.brain.desk

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.brain.selfupdate.SelfUpdateConfig
import com.vaultflow.shared.brain.selfupdate.SelfUpdateWiring
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Slice 9c Desk wiring for the self-update pipeline: each safety scenario gets a fresh in-memory
 * SQLCipher-driver sandbox (the previous one is closed), latency is real monotonic time, and stages
 * advance hourly until Night Mind "H" (9b) takes over.
 */
object DeskSelfUpdate {
    const val ADVANCE_EVERY_MS = 3_600_000L

    fun wiring(config: SelfUpdateConfig = SelfUpdateConfig(), autoAdvanceEveryMs: Long? = ADVANCE_EVERY_MS): SelfUpdateWiring {
        var last: SqlDriver? = null
        val lock = Any()
        return SelfUpdateWiring(
            sandboxFactory = {
                synchronized(lock) {
                    last?.close()
                    val d = DesktopDbFactory().createDriver(JdbcSqliteDriver.IN_MEMORY)
                    last = d
                    VaultFlowDatabase(d)
                }
            },
            latencyClock = { System.nanoTime() / 1_000_000L },
            config = config,
            autoAdvanceEveryMs = autoAdvanceEveryMs,
        )
    }
}
