package com.vaultflow.core

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.vaultflow.shared.connectors.RawNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * §10 notifications connector (UPI; mail apps are counted per hour from pkg + time only). Title/text are untrusted and are handed straight to the shared
 * UpiNotificationParser via ConnectorService.onNotification: package allowlist, then OTP/PIN dropped
 * BEFORE anything is extracted; only parser output (amount, direction, counterparty) becomes an event.
 * Nothing from the notification is logged (the result kind only). Needs the owner to grant
 * "Notification access" in system settings (DEVICE-PENDING).
 */
class SignalListener : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val app = application as? VaultFlowApplication ?: return
        if (!app.ensureUnlockedInit()) return // locked: credential-encrypted DB unavailable; dropped, never cached
        val extras = sbn.notification?.extras ?: return
        val raw = RawNotification(
            pkg = sbn.packageName,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
            postedAt = sbn.postTime,
            key = sbn.key,
            isGroupSummary = (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
        )
        scope.launch {
            val composition = app.awaitComposition()
            if (composition.safeMode) return@launch
            val connectors = composition.connectors ?: run { Log.w(TAG, "NOTIF result=engine_down"); return@launch } // VF_APP ENGINE id=connectors
            val result = runCatching { connectors.onNotification(raw) }
            Log.i(TAG, "NOTIF result=${result.getOrNull()?.let { it::class.simpleName } ?: "error"}")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val TAG = "VF_CONNECTOR"
    }
}
