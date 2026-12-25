package com.vaultflow.shared

import com.vaultflow.shared.store.VaultFlowDatabase

expect fun createTestDatabase(): VaultFlowDatabase

expect fun runBlockingTest(block: suspend () -> Unit)
