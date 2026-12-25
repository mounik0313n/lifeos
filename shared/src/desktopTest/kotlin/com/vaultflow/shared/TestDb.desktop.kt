package com.vaultflow.shared

import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.runBlocking

actual fun createTestDatabase(): VaultFlowDatabase =
    DesktopDbFactory().createInMemoryDatabase()

actual fun runBlockingTest(block: suspend () -> Unit) {
    runBlocking { block() }
}
