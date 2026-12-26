package com.vaultflow.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vaultflow.shared.datatools.StarterAdd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * DEBUG-ONLY Settings → Data hooks for `scripts/phone-test.ps1` (DUMP-protected, `src/debug` only).
 * Logs COUNTS only (VF_DEBUG), never titles:
 *   TEST_DATA_SCAN     TESTDATA count=N
 *   TEST_DATA_REMOVE   TESTDATA removed=N reminders=R blocks=B
 *   STARTER_ADD        STARTER added=N | STARTER already=1
 *   STARTER_REMOVE     STARTER removed=N blocks=B
 */
class DebugDataReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as VaultFlowApplication
        val action = intent.action?.substringAfterLast('.') ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (!app.ensureUnlockedInit()) {
                    Log.w(TAG, "$action=SKIPPED_LOCKED")
                    return@launch
                }
                val runtime = withTimeout(20_000) { app.awaitComposition() }.runtime
                val tools = runtime.dataTools()
                when (action) {
                    "TEST_DATA_SCAN" -> Log.i(TAG, "TESTDATA count=${tools.scanTestData().count}")
                    "TEST_DATA_REMOVE" -> tools.removeTestData().let { Log.i(TAG, "TESTDATA removed=${it.items} reminders=${it.reminders} blocks=${it.blocks}") }
                    "STARTER_ADD" -> when (val r = tools.addStarter()) {
                        is StarterAdd.Added -> { runtime.replanToday(); Log.i(TAG, "STARTER added=${r.counts.total}") }
                        StarterAdd.AlreadyAdded -> Log.i(TAG, "STARTER already=1")
                    }
                    "STARTER_REMOVE" -> tools.removeStarter().let { Log.i(TAG, "STARTER removed=${it.undone} blocks=${it.blocks}") }
                }
                runtime.refreshStateAwait()
            } catch (e: Exception) {
                Log.w(TAG, "$action=FAIL reason=${e::class.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "VF_DEBUG"
    }
}
