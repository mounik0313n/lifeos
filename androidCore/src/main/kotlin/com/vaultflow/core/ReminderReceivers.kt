package com.vaultflow.core

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import com.vaultflow.shared.engines.DirectBootReconciler
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.engines.ReminderNotices
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.store.VaultFlowDatabase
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
                    if (notify) {
                        val db = if (opened) runCatching { app.runtime.awaitReady().database }.getOrNull() else null
                        val lang = db?.let(::uiLang) ?: UiLang.EN
                        // P0-2: title = the task, text = due · project (read model; generic "Reminder" if unreadable).
                        val notice = db?.let { ReminderNotices.load(it, reminderId, lang, nowMs) }
                            ?: ReminderNotices.build(lang, null, null, null, nowMs)
                        ReminderNotifier.post(context, reminderId, notice, lang)
                    }
                } else {
                    // Direct-boot locked fire: DB is encrypted/unreadable -> GENERIC notification (no title).
                    // Record fire in device-protected storage; past-due (> 60 s late) is labelled missed.
                    val store = DirectBootAlarmStore(context)
                    val scheduledAt = store.findById(reminderId)?.fireAtMs
                    store.recordFire(reminderId, nowMs)
                    val isMissed = scheduledAt != null && nowMs > scheduledAt + 60_000L
                    val notice = ReminderNotices.build(UiLang.EN, null, scheduledAt, null, nowMs, missed = isMissed)
                    ReminderNotifier.post(context, reminderId, notice, UiLang.EN, missed = isMissed)
                    Log.i(TAG_REM, if (isMissed) "LOCKED_MISSED_RECORDED id=$reminderId" else "LOCKED_FIRE_RECORDED id=$reminderId")
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val TAG_REM = "VF_REMINDER"
        const val ACTION_FIRE = "com.vaultflow.core.REMINDER_FIRE"
        const val EXTRA_REMINDER_ID = "reminder_id"
        const val CHANNEL_ID = ReminderNotifier.CHANNEL_ID

        /** The owner's UI language for notification chrome (English when the profile cannot be read). */
        fun uiLang(db: VaultFlowDatabase): UiLang =
            runCatching { UiLang.fromCode(UserProfileReader(db).read().language) }.getOrDefault(UiLang.EN)

        /** Missed reminders after reboot / time change (ReminderEngine.onMissedReminder): same title + text, no actions. */
        fun postMissedNotification(context: Context, db: VaultFlowDatabase?, reminderId: String, scheduledFireAtMs: Long) {
            val nowMs = System.currentTimeMillis()
            val lang = db?.let(::uiLang) ?: UiLang.EN
            val notice = db?.let { ReminderNotices.load(it, reminderId, lang, nowMs, missedAtMs = scheduledFireAtMs) }
                ?: ReminderNotices.build(lang, null, scheduledFireAtMs, null, nowMs, missed = true)
            ReminderNotifier.post(context, reminderId, notice, lang, missed = true)
            Log.i(TAG_REM, "MISSED_POSTED id=$reminderId")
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
