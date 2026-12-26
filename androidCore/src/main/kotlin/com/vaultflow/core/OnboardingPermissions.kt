package com.vaultflow.core

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.ui.ConnectorsIntent
import com.vaultflow.shared.ui.onboarding.OnboardingPlatform
import com.vaultflow.shared.ui.onboarding.PermissionRowUi

/**
 * Phone side of the 3-minute setup: the permissions checklist (live ticks + one "Allow" per row) and
 * "Pair with laptop". Reuses the existing helpers: [ConnectorPermissions] for calendar / Health Connect / usage
 * access, the notification runtime permission, and system Settings screens for exact alarms and notification
 * access (special access has no runtime dialog). Must be constructed before the activity is STARTED.
 */
class OnboardingPermissions(
    private val activity: ComponentActivity,
    private val connectors: ConnectorPermissions,
    private val hub: () -> ConnectorHub,
    private val onChanged: () -> Unit,
    /** Setup's health step → the in-app My health destination (no activity start). */
    openHealth: (() -> Unit)? = null,
) : OnboardingPlatform {
    override val openHealthProfile: (() -> Unit)? = openHealth
    private val notifLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { onChanged() }
    override val isPhone: Boolean = true
    override val canPair: Boolean = true

    override suspend fun permissions(): List<PermissionRowUi> = listOf(
        PermissionRowUi(NOTIFICATIONS, "Notifications", "Reminders and your morning summary.", notificationsOn()),
        PermissionRowUi(EXACT_ALARMS, "Exact alarms", "Reminders ring on the minute, even in battery saver.", exactAlarmsOn()),
        PermissionRowUi(ConnectorIds.CALENDAR, "Calendar", "Meetings become fixed blocks in your plan.", granted(Manifest.permission.READ_CALENDAR)),
        PermissionRowUi(ConnectorIds.USAGE, "Usage access", "Screen-time minutes per app (never content).", hub().usage.status().state == ConnectorState.READY),
        PermissionRowUi(ConnectorIds.HEALTH, "Health Connect", "Daily sleep, steps and resting heart rate.", hub().health.status().state == ConnectorState.READY),
        PermissionRowUi(ConnectorIds.CALL_LOG, "Call log", "Call counts and minutes per day for your patterns (numbers are hashed, never stored).", granted(Manifest.permission.READ_CALL_LOG)),
        PermissionRowUi(LISTENER, "Notification access", "Reads UPI payment alerts to track spending (codes and OTPs are dropped); counts mail alerts per hour (never the subject or text).", listenerOn()),
    )

    override fun requestPermission(id: String) {
        when (id) {
            NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            EXACT_ALARMS ->
                open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", activity.packageName, null)))
            LISTENER -> open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            ConnectorIds.CALENDAR, ConnectorIds.USAGE, ConnectorIds.HEALTH, ConnectorIds.CALL_LOG -> connectors.handle(ConnectorsIntent.Grant(id))
        }
    }

    /** Our own non-exported PairActivity (QR scan of the Desk pairing code). */
    override fun pairWithLaptop() = open(Intent(activity, PairActivity::class.java))

    private fun notificationsOn(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(Manifest.permission.POST_NOTIFICATIONS)

    private fun exactAlarmsOn(): Boolean =
        activity.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Notification access (UPI listener) granted; also read by Settings → Connectors. */
    fun listenerOn(): Boolean = activity.packageName in NotificationManagerCompat.getEnabledListenerPackages(activity)

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    /** The ONE outbound start in setup (allowlisted): a system Settings screen or our own PairActivity, no data. */
    private fun open(intent: Intent) {
        runCatching { activity.startActivity(intent) }
    }

    companion object {
        const val NOTIFICATIONS = "notifications"
        const val EXACT_ALARMS = "exact_alarms"
        const val LISTENER = "notification_listener"
    }
}
