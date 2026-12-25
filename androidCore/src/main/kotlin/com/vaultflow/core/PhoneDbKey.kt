package com.vaultflow.core

import android.content.Context
import android.util.Log
import com.vaultflow.shared.store.AndroidDbKeyMigration
import com.vaultflow.shared.store.AndroidKeystoreDbKeyProvider

/** H1 phone: opens the DB key once per process (Keystore-wrapped raw key; dev DB rekeyed in place). */
class PhoneDbKey(private val context: Context) {
    @Volatile private var outcome: AndroidDbKeyMigration.Outcome? = null
    private var provider: AndroidKeystoreDbKeyProvider? = null

    @Synchronized
    fun open(dbName: String): AndroidDbKeyMigration.Outcome {
        val p = AndroidKeystoreDbKeyProvider(context).also { provider = it }
        return AndroidDbKeyMigration.run(context, dbName, p).also {
            outcome = it
            Log.i("VF_SECURITY", "DB_KEY $it protection=${p.protection}") // status + counts only, never key material
        }
    }

    fun statusLine(): String = outcome?.let { "$it protection=${provider?.protection}" } ?: "status=NOT_OPENED"
}
