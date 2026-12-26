package com.vaultflow.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import com.vaultflow.shared.rules.NudgeSink
import com.vaultflow.shared.rules.RuleNudge

/** Rules nudges → a low-importance notification (global budget/quiet hours/cooldown enforced in shared). */
class AndroidNudgeSink(private val context: Context) : NudgeSink {
    override fun post(nudge: RuleNudge) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nudges", NotificationManager.IMPORTANCE_DEFAULT))
        val id = nudge.nudgeId.hashCode()
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_saathi)
            .setContentTitle(nudge.title)
            .setContentText(nudge.text)
            .setAutoCancel(true)
            // §10 "Stop suggesting this" → RulesEngine.mute(ruleId) via the non-exported NudgeActionReceiver.
            .addAction(0, context.getString(R.string.nudge_stop_suggesting), NudgeActionReceiver.stopIntent(context, nudge.ruleId, id))
            .build()
        runCatching { nm.notify(id, n) }
        Log.i("VF_RULES", "NUDGE rule=${nudge.ruleId}") // id only, never the text
    }

    private companion object {
        const val CHANNEL = "vf_nudges"
    }
}
