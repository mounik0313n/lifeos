package com.vaultflow.core

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.vaultflow.shared.capture.ShareIntake
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * P0-3 "Share to Saathi". The ONLY exported entry for another app's text: inbound share of `text/plain`
 * (manifest filter), no UI beyond a short toast. The text is cleaned and capped by [ShareIntake] and goes
 * through the normal capture path as source `share` with UNTRUSTED caps ([ShareIntake.CAPS]): it becomes a
 * plain Inbox task, never planner context, never a reminder; links are stored as text and never opened.
 * Starts nothing (no outbound intents).
 */
class ShareReceiverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cleaned = if (ShareIntake.accepts(intent?.action, intent?.type)) {
            ShareIntake.sanitize(intent.getCharSequenceExtra(Intent.EXTRA_TEXT), intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT))
        } else {
            null
        }
        val app = application as VaultFlowApplication
        if (cleaned == null || !app.ensureUnlockedInit()) {
            Log.i(TAG, "SHARE_IGNORED accepted=${cleaned != null}")
            toast(S.SHARE_EMPTY.of(UiLang.EN))
            finish()
            return
        }
        lifecycleScope.launch {
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    // Wait (bounded) for the DB so the capture is persisted before this short-lived activity ends.
                    withTimeoutOrNull(DB_WAIT_MS) { app.runtime.awaitReady() }
                    app.runtime.submitCapture(raw = cleaned, source = ShareIntake.SOURCE, caps = ShareIntake.CAPS)
                }
            }.onFailure { Log.w(TAG, "SHARE_FAILED err=${it::class.simpleName}") }.getOrNull()
            val lang = withContext(Dispatchers.IO) {
                runCatching { ReminderReceiver.uiLang(app.runtime.awaitReady().database) }.getOrDefault(UiLang.EN)
            }
            Log.i(TAG, "SHARE_SAVED item_id=${ok?.itemId?.value} queued=${ok?.isQueued} chars=${cleaned.length}")
            toast(if (ok != null) S.SHARE_SAVED.of(lang) else S.SHARE_EMPTY.of(lang))
            finish()
        }
    }

    private fun toast(msg: String) = Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        const val TAG = "VF_SHARE"
        const val DB_WAIT_MS = 8_000L
    }
}
