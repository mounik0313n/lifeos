package com.vaultflow.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.vaultflow.shared.engines.ReminderEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID) ?: return
        val pending = goAsync()
        val app = context.applicationContext as VaultFlowApplication
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.reminderEngine?.onFired(reminderId, System.currentTimeMillis())
                postNotification(context, reminderId)
            } finally {
                pending.finish()
            }
        }
    }

    private fun postNotification(context: Context, reminderId: String) {
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VaultFlow Reminders",
            NotificationManager.IMPORTANCE_HIGH,
        )
        mgr.createNotificationChannel(channel)

        val code = ReminderEngine.stableRequestCode(reminderId)
        val openPi = PendingIntent.getActivity(
            context,
            code,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val donePi = actionIntent(context, ReminderActionReceiver.ACTION_DONE, reminderId, code + 1)
        val snoozePi = actionIntent(context, ReminderActionReceiver.ACTION_SNOOZE_10M, reminderId, code + 2)

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("VaultFlow reminder")
            .setContentText("Reminder due")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Done", donePi)
            .addAction(0, "Snooze 10m", snoozePi)
            .build()
        mgr.notify(code, notif)
    }

    private fun actionIntent(context: Context, action: String, reminderId: String, reqCode: Int): PendingIntent {
        val i = Intent(context, ReminderActionReceiver::class.java).apply {
            this.action = action
            putExtra(EXTRA_REMINDER_ID, reminderId)
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_FIRE = "com.vaultflow.core.REMINDER_FIRE"
        const val EXTRA_REMINDER_ID = "reminder_id"
        const val CHANNEL_ID = "vaultflow_reminders"

        fun postMissedNotification(context: Context, reminderId: String, scheduledFireAtMs: Long) {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VaultFlow Reminders",
                NotificationManager.IMPORTANCE_HIGH,
            )
            mgr.createNotificationChannel(channel)

            val code = ReminderEngine.stableRequestCode(reminderId)
            val openPi = PendingIntent.getActivity(
                context,
                code,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val timeLabel = com.vaultflow.shared.ui.IstFormatter.formatShort(scheduledFireAtMs)
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Missed VaultFlow reminder")
                .setContentText("Was due $timeLabel")
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            mgr.notify(code, notif)
        }
    }
}

class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(ReminderReceiver.EXTRA_REMINDER_ID) ?: return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.cancel(ReminderEngine.stableRequestCode(reminderId))

        val pending = goAsync()
        val app = context.applicationContext as VaultFlowApplication
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_DONE -> app.reminderEngine?.markDone(reminderId)
                    ACTION_SNOOZE_10M -> app.reminderEngine?.snooze10m(reminderId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_DONE = "com.vaultflow.core.REMINDER_DONE"
        const val ACTION_SNOOZE_10M = "com.vaultflow.core.REMINDER_SNOOZE_10M"
    }
}

class SystemEventsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ALLOWED_ACTIONS) return
        val pending = goAsync()
        val app = context.applicationContext as VaultFlowApplication
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.reminderEngine?.rearmAll(System.currentTimeMillis())
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
