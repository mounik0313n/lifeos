package com.vaultflow.core

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import com.vaultflow.shared.connectors.Connector
import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.ConnectorState
import com.vaultflow.shared.connectors.ConnectorStatus
import com.vaultflow.shared.connectors.DeviceSignals
import com.vaultflow.shared.connectors.Signal

/**
 * §10 usage-stats connector (digital wellbeing): per-app foreground minutes in whole-hour windows, from
 * ACTIVITY_RESUMED / ACTIVITY_PAUSED events. Package names and minutes only, never content or titles.
 * Needs the special access PACKAGE_USAGE_STATS (Settings → Usage access, or `adb shell appops set`).
 */
class UsageConnector(private val context: Context) : Connector {
    override val id = ConnectorIds.USAGE
    override val permissions = listOf("android.permission.PACKAGE_USAGE_STATS")
    override val purpose = "Screen time per app (minutes only) for your wellbeing coach"
    override val retentionMs = 30L * 86_400_000L

    // unsafeCheckOpNoThrow is deprecated on API 37 but still the documented way to read GET_USAGE_STATS mode.
    @Suppress("DEPRECATION")
    fun hasAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    override suspend fun status(): ConnectorStatus =
        if (hasAccess()) ConnectorStatus(ConnectorState.READY) else ConnectorStatus(ConnectorState.NEEDS_PERMISSION, "usage access")

    /** Every complete hour in (max(since, now − 24 h), now], one signal per hour (deduped by window start). */
    override suspend fun pull(sinceMs: Long, nowMs: Long): List<Signal> {
        if (!hasAccess()) return emptyList()
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        val lastHour = nowMs - nowMs % HOUR_MS
        var start = maxOf(sinceMs - sinceMs % HOUR_MS - HOUR_MS, lastHour - 24 * HOUR_MS)
        val out = mutableListOf<Signal>()
        while (start + HOUR_MS <= lastHour) {
            val fg = foregroundMs(usm, start, start + HOUR_MS)
            if (fg.isNotEmpty()) out += DeviceSignals.usage(start, start + HOUR_MS, fg)
            start += HOUR_MS
        }
        return out
    }

    private fun foregroundMs(usm: UsageStatsManager, from: Long, to: Long): Map<String, Long> {
        val events = usm.queryEvents(from, to) ?: return emptyMap()
        val resumedAt = HashMap<String, Long>()
        val total = HashMap<String, Long>()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val pkg = e.packageName ?: continue
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> resumedAt.putIfAbsent(pkg, e.timeStamp)
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> resumedAt.remove(pkg)?.let { s ->
                    total.merge(pkg, (e.timeStamp - s).coerceAtLeast(0L), Long::plus)
                }
            }
        }
        // Still in the foreground at the end of the window: count up to the window end.
        resumedAt.forEach { (pkg, s) -> total.merge(pkg, (to - s).coerceAtLeast(0L), Long::plus) }
        return total.filterKeys { it != context.packageName }
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
    }
}
