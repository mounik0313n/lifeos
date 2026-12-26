package com.vaultflow.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * §10 "Stop suggesting this" on a rules nudge: mutes the rule in [com.vaultflow.shared.rules.RulesEngine]
 * (device-local mute; the engine skips muted rules) and clears the notification. Not exported; reached
 * only through the nudge's own immutable PendingIntent.
 */
class NudgeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        val ruleId = intent.getStringExtra(EXTRA_RULE) ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION, 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                stopSuggesting(context.applicationContext, ruleId, notificationId)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_STOP = "com.vaultflow.core.action.NUDGE_STOP"
        private const val EXTRA_RULE = "rule_id"
        private const val EXTRA_NOTIFICATION = "notification_id"

        fun stopIntent(context: Context, ruleId: String, notificationId: Int): PendingIntent {
            val intent = Intent(context, NudgeActionReceiver::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_RULE, ruleId)
                .putExtra(EXTRA_NOTIFICATION, notificationId)
            return PendingIntent.getBroadcast(context, notificationId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        /** Shared with the debug harness (NUDGE_STOP). Returns true when the rule is now muted. */
        suspend fun stopSuggesting(context: Context, ruleId: String, notificationId: Int?): Boolean {
            val app = context.applicationContext as VaultFlowApplication
            val composition = withTimeoutOrNull(20_000) { app.awaitComposition() } ?: return false
            val rules = composition.rules // null = the rules engine failed to start (VF_APP ENGINE id=rules)
            val muted = rules != null && runCatching {
                rules.mute(ruleId)
                rules.isMuted(ruleId)
            }.getOrDefault(false)
            if (notificationId != null) NotificationManagerCompat.from(context).cancel(notificationId)
            runCatching { composition.runtime.refreshState() }
            Log.i("VF_RULES", "NUDGE_STOP rule=$ruleId muted=$muted") // id only
            return muted
        }
    }
}
