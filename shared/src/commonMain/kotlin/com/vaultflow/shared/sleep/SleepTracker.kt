package com.vaultflow.shared.sleep

/**
 * Platform source of the raw inputs (Android: UsageEvents screen / keyguard moments, Health Connect sleep
 * sessions). Implementations stay thin: no estimation, no storage, never app names or content.
 */
interface SleepSensor {
    /** Screen moments in [fromMs, toMs], or null when usage access is not granted. */
    suspend fun screenEvents(fromMs: Long, toMs: Long): List<ScreenEvent>?

    /** Health Connect sleep sessions overlapping [fromMs, toMs]; empty when not available / not granted. */
    suspend fun sleepSessions(fromMs: Long, toMs: Long): List<SleepSession>
}

/** What the phone screen needs from the platform for the sleep card (usage access state + the system screen). */
interface SleepPlatform {
    fun hasUsageAccess(): Boolean
    fun requestUsageAccess()
}

/**
 * Runs one automatic sleep pass: reads the last [LOOKBACK_MS] of screen moments and sleep sessions and lets
 * [SleepService] record the nights that ended yesterday / today (idempotent). Called on app start, from the
 * hourly connector worker (so the morning run always lands) and from the debug hook.
 */
class SleepTracker(private val service: SleepService, private val sensor: SleepSensor, private val clockNowMs: () -> Long) {
    suspend fun run(nowMs: Long = clockNowMs()): SleepRunResult {
        val from = nowMs - LOOKBACK_MS
        val events = sensor.screenEvents(from, nowMs)
        val sessions = runCatching { sensor.sleepSessions(from, nowMs) }.getOrDefault(emptyList())
        if (events == null && sessions.isEmpty()) return SleepRunResult(emptyList(), emptyList(), mapOf("all" to "no_usage_access"))
        return service.recordFromDevice(events.orEmpty(), sessions, from, nowMs)
    }

    companion object {
        /** 48 h: covers last night's window (from 20:00 the evening before) even when the app first opens late in the day. */
        const val LOOKBACK_MS = 48 * SleepEstimator.HOUR_MS
    }
}
