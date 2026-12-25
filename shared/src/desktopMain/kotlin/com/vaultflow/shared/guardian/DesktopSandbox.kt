package com.vaultflow.shared.guardian

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase

/** Guardian sandbox on Desk: a fresh in-memory DB with the full schema per probe. Never the live file. */
object DesktopSandbox {
    fun factory(): suspend () -> SandboxDb = {
        val driver = DesktopDbFactory().createDriver(JdbcSqliteDriver.IN_MEMORY)
        SandboxDb(VaultFlowDatabase(driver)) { driver.close() }
    }
}
