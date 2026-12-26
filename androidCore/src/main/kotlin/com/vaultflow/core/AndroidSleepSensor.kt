package com.vaultflow.core

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.vaultflow.shared.sleep.ScreenEvent
import com.vaultflow.shared.sleep.SleepSensor
import com.vaultflow.shared.sleep.SleepSession

/**
 * Sleep from phone inactivity (docs/plans/sleep-inactivity.md): screen on / off and unlock MOMENTS only, from
 * UsageEvents (SCREEN_INTERACTIVE, SCREEN_NON_INTERACTIVE, KEYGUARD_HIDDEN, DEVICE_SHUTDOWN). Package names are
 * never read or kept. Uses the existing PACKAGE_USAGE_STATS special access of [UsageConnector]; Health Connect
 * sleep sessions (start / end only) come through [HealthConnectConnector]. All estimation is in shared.
 */
class AndroidSleepSensor(
    private val context: Context,
    private val usage: UsageConnector,
    private val health: HealthConnectConnector,
) : SleepSensor {
    override suspend fun screenEvents(fromMs: Long, toMs: Long): List<ScreenEvent>? {
        if (!usage.hasAccess()) return null
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val events = usm.queryEvents(fromMs, toMs) ?: return emptyList()
        val out = mutableListOf<ScreenEvent>()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val kind = when (e.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> ScreenEvent.Kind.ON
                UsageEvents.Event.SCREEN_NON_INTERACTIVE, UsageEvents.Event.DEVICE_SHUTDOWN -> ScreenEvent.Kind.OFF
                UsageEvents.Event.KEYGUARD_HIDDEN -> ScreenEvent.Kind.UNLOCK
                else -> null
            } ?: continue
            out += ScreenEvent(e.timeStamp, kind)
        }
        return out
    }

    override suspend fun sleepSessions(fromMs: Long, toMs: Long): List<SleepSession> =
        runCatching { health.sleepSessions(fromMs, toMs) }.getOrDefault(emptyList())
}

/**
 * Phone side of the sleep card: usage-access state and the system Usage-access screen (through the existing
 * [ConnectorPermissions] helper, no new outbound intent). Coming back with access granted runs the first pass now.
 */
class PhoneSleepPlatform(private val app: () -> VaultFlowApplication, private val grant: () -> Unit) : com.vaultflow.shared.sleep.SleepPlatform {
    @Volatile private var asked = false

    override fun hasUsageAccess(): Boolean = app().connectorHub.usage.hasAccess()

    override fun requestUsageAccess() {
        asked = true
        android.os.Handler(android.os.Looper.getMainLooper()).post(grant) // called from a worker thread
    }

    suspend fun onResume(refresh: () -> Unit) {
        if (!asked || !hasUsageAccess()) return
        asked = false
        app().connectorHub.pull(listOf(com.vaultflow.shared.connectors.ConnectorIds.USAGE))
        refresh()
    }
}
