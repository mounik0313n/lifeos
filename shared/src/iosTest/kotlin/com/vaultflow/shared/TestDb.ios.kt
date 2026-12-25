package com.vaultflow.shared

import com.vaultflow.shared.store.IosDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.runBlocking

actual fun createTestDatabase(): VaultFlowDatabase =
    IosDbFactory().createDatabase("test-vaultflow.db")

actual fun runBlockingTest(block: suspend () -> Unit) {
    runBlocking { block() }
}
