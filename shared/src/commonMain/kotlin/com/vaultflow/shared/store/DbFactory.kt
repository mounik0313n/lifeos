package com.vaultflow.shared.store

import app.cash.sqldelight.db.SqlDriver

/**
 * Fixed development passphrase for Slice 2–10.
 * Hardening phase H1 replaces this with Keystore/StrongBox (Android) and DPAPI/Keychain (Desk).
 */
const val DEV_DB_PASSPHRASE: String = "vaultflow-dev-passphrase-slice2"

interface DbFactory {
    fun createDriver(
        dbName: String,
        passphrase: String = DEV_DB_PASSPHRASE,
    ): SqlDriver

    fun createDatabase(
        dbName: String,
        passphrase: String = DEV_DB_PASSPHRASE,
    ): VaultFlowDatabase = VaultFlowDatabase(createDriver(dbName, passphrase))
}
