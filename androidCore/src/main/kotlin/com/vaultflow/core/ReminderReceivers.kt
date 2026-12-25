package com.vaultflow.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vaultflow.shared.engines.DirectBootReconciler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.ui.IstFormatter
import com.vaultflow.shared.ui.i18n.S
import com.vaultflow.shared.ui.i18n.UiLang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID) ?: return
        val pending = goAsync()
        val um = context.getSystemService(Context.USER_SERVICE) as UserManager
        val isUnlocked = um.isUserUnlocked
        val nowMs = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (isUnlocked) {
                    val app = context.applicationContext as VaultFlowApplication
                    // onFired=false: already fired, cancelled, or its task was deleted/undone -> no ghost notification.
                    // If the DB could not be opened we still notify (generic), never silently drop a reminder.
                    val opened = app.ensureUnlockedInit()
                    val notify = !opened || app.awaitReminderEngine().onFired(reminderId, nowMs)
                    val lang = if (opened) uiLang(app) else UiLang.EN
                    if (notify) postNotification(context, reminderId, contentText = S.REM_DUE.of(lang), lang = lang)
                } else {
                    // Direct-boot locked fire: DB is encrypted/unreadable.
                    // Record fire in device-protected storage and post a GENERIC notification.
                    // If past-due (> 60 s late), label it "Missed VaultFlow reminder" with no title.
                    val store = DirectBootAlarmStore(context)
                    val scheduledAt = store.findById(reminderId)?.fireAtMs
                    store.recordFire(reminderId, nowMs)
                    val isMissed = scheduledAt != null && nowMs > scheduledAt + 60_000L
                    if (isMissed) {
                        postMissedNotification(context, reminderId, scheduledAt)
                        Log.i(TAG_REM, "LOCKED_MISSED_RECORDED id=$reminderId")
                    } else {
                        val genericText = if (scheduledAt != null) {
                            "Due ${IstFormatter.formatShort(scheduledAt)}"
                        } else {
                            "Reminder due"
                        }
                        postNotification(context, reminderId, contentText = genericText)
                        Log.i(TAG_REM, "LOCKED_FIRE_RECORDED id=$reminderId")
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    /** The owner's UI language for notification chrome (English when the profile cannot be read). */
    private suspend fun uiLang(app: VaultFlowApplication): UiLang =
        runCatching { UiLang.fromCode(UserProfileReader(app.runtime.awaitReady().database).read().language) }.getOrDefault(UiLang.EN)

    private fun postNotification(context: Context, reminderId: String, contentText: String, lang: UiLang = UiLang.EN) {
        if (!hasNotificationPermission(context)) {
            Log.w(TAG_REM, "NOTIF_SKIPPED_NO_PERM id=$reminderId")
            return
        }
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(mgr)

        val code = ReminderEngine.stableRequestCode(reminderId)
        val openPi = PendingIntent.getActivity(
            context,
            code,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val donePi = actionIntent(context, ReminderActionReceiver.ACTION_DONE, reminderId, code + 1)
        val snoozePi = actionIntent(context, ReminderActionReceiver.ACTION_SNOOZE_10M, reminderId, code + 2)
        // §7 Done · Snooze 10m · Reschedule: Reschedule opens our own non-exported RescheduleActivity (explicit, id only).
        val reschedulePi = PendingIntent.getActivity(
            context,
            code + 3,
            Intent(context, RescheduleActivity::class.java).putExtra(EXTRA_REMINDER_ID, reminderId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(S.REM_TITLE.of(lang))
            .setContentText(contentText)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, S.REM_DONE.of(lang), donePi)
            .addAction(0, S.REM_SNOOZE_10M.of(lang), snoozePi)
            .addAction(0, S.REM_RESCHEDULE.of(lang), reschedulePi)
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
        const val TAG_REM = "VF_REMINDER"
        const val ACTION_FIRE = "com.vaultflow.core.REMINDER_FIRE"
        const val EXTRA_REMINDER_ID = "reminder_id"
        const val CHANNEL_ID = "vaultflow_reminders"

        private fun hasNotificationPermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        private fun ensureChannel(mgr: NotificationManager) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VaultFlow Reminders",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            mgr.createNotificationChannel(channel)
        }

        fun postMissedNotification(context: Context, reminderId: String, scheduledFireAtMs: Long) {
            if (!hasNotificationPermission(context)) {
                Log.w(TAG_REM, "MISSED_SKIPPED_NO_PERM id=$reminderId")
                return
            }
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(mgr)

            val code = ReminderEngine.stableRequestCode(reminderId)
            val openPi = PendingIntent.getActivity(
                context,
                code,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val timeLabel = IstFormatter.formatShort(scheduledFireAtMs)
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("Missed VaultFlow reminder")
                .setContentText("Was due $timeLabel")
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            mgr.notify(code, notif)
            Log.i(TAG_REM, "MISSED_POSTED id=$reminderId due=\"$timeLabel\"")
        }
    }
}

class ReminderActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(ReminderReceiver.EXTRA_REMINDER_ID) ?: return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.cancel(ReminderEngine.stableRequestCode(reminderId))

        val pending = goAsync()
        val um = context.getSystemService(Context.USER_SERVICE) as UserManager
        val isUnlocked = um.isUserUnlocked
        val nowMs = System.currentTimeMillis()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (isUnlocked) {
                    val app = context.applicationContext as VaultFlowApplication
                    if (app.ensureUnlockedInit()) {
                        val engine = app.awaitReminderEngine()
                        when (intent.action) {
                            ACTION_DONE -> engine.markDone(reminderId)
                            ACTION_SNOOZE_10M -> engine.snooze10m(reminderId, nowMs)
                            ACTION_SKIP -> engine.markSkipped(reminderId) // Life areas: medication "Skipped" (button DEVICE-PENDING)
                        }
                    }
                } else {
                    val token = when (intent.action) {
                        ACTION_DONE -> DirectBootReconciler.ACTION_DONE
                        ACTION_SNOOZE_10M -> DirectBootReconciler.ACTION_SNOOZE_10M
                        else -> return@launch
                    }
                    DirectBootAlarmStore(context).recordAction(reminderId, token, nowMs)
                    Log.i(ReminderReceiver.TAG_REM, "LOCKED_ACTION_QUEUED id=$reminderId action=$token")
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_DONE = "com.vaultflow.core.REMINDER_DONE"
        const val ACTION_SNOOZE_10M = "com.vaultflow.core.REMINDER_SNOOZE_10M"
        const val ACTION_SKIP = "com.vaultflow.core.REMINDER_SKIP"
    }
}

/**
 * Direct-boot receiver for `LOCKED_BOOT_COMPLETED`.
 * Reads ONLY the minimal device-protected schedule (id, fireAt, requestCode — no content)
 * and re-arms future alarms before first unlock.
 */
class DirectBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = DirectBootAlarmStore(context)
                val scheduler = AndroidAlarmScheduler(context)
                val nowMs = System.currentTimeMillis()
                var rearmed = 0
                for (entry in store.loadAll()) {
                    if (entry.fireAtMs > nowMs) {
                        if (scheduler.canScheduleExactAlarms()) {
                            scheduler.scheduleExactAlarmClock(entry.reminderId, entry.requestCode, entry.fireAtMs)
                        } else {
                            scheduler.scheduleInexactWhileIdle(entry.reminderId, entry.requestCode, entry.fireAtMs)
                        }
                        rearmed++
                    }
                }
                Log.i(ReminderReceiver.TAG_REM, "DIRECT_BOOT_REARM count=$rearmed")
            } finally {
                pending.finish()
            }
        }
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
                if (app.ensureUnlockedInit()) {
                    app.reconcileAndRearm()
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val ALLOWED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
