package com.vaultflow.shared

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.runBlocking

actual fun createTestDatabase(): VaultFlowDatabase {
    val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    VaultFlowDatabase.Schema.create(driver)
    return VaultFlowDatabase(driver)
}

actual fun runBlockingTest(block: suspend () -> Unit) {
    runBlocking { block() }
}
