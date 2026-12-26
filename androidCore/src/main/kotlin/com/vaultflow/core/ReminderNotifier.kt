package com.vaultflow.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vaultflow.shared.capture.LaunchIntentSanitizer
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.engines.ReminderNotice
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang

/**
 * Posts reminder notifications (§7, P0-2). Title = the task, text = due time · project ([ReminderNotice],
 * read from the read models). VISIBILITY_PRIVATE with a redacted public version ("Saathi · Reminder") so
 * the lock screen never shows the title. Tap opens MainActivity on that task (explicit intent, item id only).
 * Actions: Done · Snooze 10m · Reschedule; medication: Taken · Snooze 10m · Skip.
 */
object ReminderNotifier {
    const val CHANNEL_ID = "vaultflow_reminders"

    fun post(context: Context, reminderId: String, notice: ReminderNotice, lang: UiLang, missed: Boolean = false) {
        if (!hasPermission(context)) {
            Log.w(ReminderReceiver.TAG_REM, "NOTIF_SKIPPED_NO_PERM id=$reminderId")
            return
        }
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(mgr)
        val code = ReminderEngine.stableRequestCode(reminderId)
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        notice.itemId?.let { open.putExtra(LaunchIntentSanitizer.EXTRA_OPEN_TASK_ID, it) }
        val openPi = PendingIntent.getActivity(context, code, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_saathi)
            .setContentTitle(S.REM_PUBLIC.of(lang))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_saathi)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (!missed) {
            val snooze = action(context, ReminderActionReceiver.ACTION_SNOOZE_10M, reminderId, code + 2)
            if (notice.medication) {
                b.addAction(0, S.REM_TAKEN.of(lang), action(context, ReminderActionReceiver.ACTION_DONE, reminderId, code + 1))
                b.addAction(0, S.REM_SNOOZE_10M.of(lang), snooze)
                b.addAction(0, S.REM_SKIP.of(lang), action(context, ReminderActionReceiver.ACTION_SKIP, reminderId, code + 4))
            } else {
                b.addAction(0, S.REM_DONE.of(lang), action(context, ReminderActionReceiver.ACTION_DONE, reminderId, code + 1))
                b.addAction(0, S.REM_SNOOZE_10M.of(lang), snooze)
                // Reschedule opens our own non-exported RescheduleActivity (explicit, id only).
                val reschedulePi = PendingIntent.getActivity(
                    context,
                    code + 3,
                    Intent(context, RescheduleActivity::class.java).putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminderId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                b.addAction(0, S.REM_RESCHEDULE.of(lang), reschedulePi)
            }
        }
        mgr.notify(code, b.build())
        Log.i(ReminderReceiver.TAG_REM, "NOTIF_POSTED id=$reminderId missed=$missed med=${notice.medication} open_task=${notice.itemId != null}")
    }

    private fun action(context: Context, action: String, reminderId: String, reqCode: Int): PendingIntent {
        val i = Intent(context, ReminderActionReceiver::class.java).apply {
            this.action = action
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminderId)
        }
        return PendingIntent.getBroadcast(context, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannel(mgr: NotificationManager) {
        val channel = NotificationChannel(CHANNEL_ID, "Saathi reminders", NotificationManager.IMPORTANCE_HIGH).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE // new installs; existing channels keep theirs, the per-notification public version still redacts
        }
        mgr.createNotificationChannel(channel)
    }
}
