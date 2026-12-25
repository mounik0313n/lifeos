package com.vaultflow.shared.store

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver

/**
 * Unencrypted placeholder driver — blocked until iOS app shell on macOS.
 */
class IosDbFactory : DbFactory {
    override fun createDriver(dbName: String, passphrase: String): SqlDriver {
        return NativeSqliteDriver(
            schema = VaultFlowDatabase.Schema,
            name = dbName,
        )
    }
}
