package com.vaultflow.shared.store

import android.content.Context
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

class AndroidDbFactory(
    private val context: Context,
) : DbFactory {

    init {
        System.loadLibrary("sqlcipher")
    }

    override fun createDriver(dbName: String, passphrase: String): SqlDriver = createDriver(dbName, passphrase.encodeToByteArray())

    /** H1: [passphraseBytes] is the dev passphrase or the raw-key form `x'<hex>'` from [AndroidDbKeyMigration]. */
    fun createDriver(dbName: String, passphraseBytes: ByteArray): SqlDriver {
        val factory = SupportOpenHelperFactory(passphraseBytes)
        // AndroidSqliteDriver delegates schema versioning to SupportSQLiteOpenHelper
        // using VaultFlowDatabase.Schema.version (PRAGMA user_version):
        // onCreate runs only when version == 0; onUpgrade runs when oldVersion < newVersion.
        return AndroidSqliteDriver(
            schema = VaultFlowDatabase.Schema,
            context = context,
            name = dbName,
            factory = factory,
        )
    }
}
