package com.vaultflow.core

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.vaultflow.shared.engines.PlatformAlarmScheduler

class AndroidAlarmScheduler(
    private val context: Context,
) : PlatformAlarmScheduler {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val directBootStore = DirectBootAlarmStore(context)

    override fun canScheduleExactAlarms(): Boolean = alarmManager.canScheduleExactAlarms()

    // USE_EXACT_ALARM is declared in AndroidManifest.xml and ReminderEngine checks canScheduleExactAlarms().
    @SuppressLint("MissingPermission")
    override fun scheduleExactAlarmClock(reminderId: String, requestCode: Int, fireAtMs: Long) {
        val showIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val fireIntent = reminderPendingIntent(reminderId, requestCode)
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(fireAtMs, showIntent), fireIntent)
        directBootStore.save(reminderId, fireAtMs, requestCode)
    }

    // USE_EXACT_ALARM is declared in AndroidManifest.xml and ReminderEngine checks canScheduleExactAlarms().
    @SuppressLint("MissingPermission")
    override fun scheduleExactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            fireAtMs,
            reminderPendingIntent(reminderId, requestCode),
        )
        directBootStore.save(reminderId, fireAtMs, requestCode)
    }

    override fun scheduleInexactWhileIdle(reminderId: String, requestCode: Int, fireAtMs: Long) {
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            fireAtMs,
            reminderPendingIntent(reminderId, requestCode),
        )
        directBootStore.save(reminderId, fireAtMs, requestCode)
    }

    override fun cancelAlarm(reminderId: String, requestCode: Int) {
        alarmManager.cancel(reminderPendingIntent(reminderId, requestCode))
        directBootStore.remove(reminderId)
    }

    private fun reminderPendingIntent(reminderId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_FIRE
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminderId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
