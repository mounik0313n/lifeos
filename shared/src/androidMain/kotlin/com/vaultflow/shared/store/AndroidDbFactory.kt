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

    override fun createDriver(dbName: String, passphrase: String): SqlDriver {
        val factory = SupportOpenHelperFactory(passphrase.encodeToByteArray())
        return AndroidSqliteDriver(
            schema = VaultFlowDatabase.Schema,
            context = context,
            name = dbName,
            factory = factory,
        )
    }
}
