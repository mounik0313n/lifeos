package com.vaultflow.shared.connectors

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One IST day of Health Connect aggregates (numbers only). Day semantics:
 * - [steps], [restingHr], [activeMin] are for the IST calendar day [day];
 * - [sleepMin] is the sleep that ENDED on [day] (i.e. "last night" when [day] is today).
 */
data class HealthDay(
    val day: String,
    val steps: Long? = null,
    val sleepMin: Long? = null,
    val restingHr: Long? = null,
    val activeMin: Long? = null,
)

data class HealthTrend(
    val days: Int,
    val avgSteps: Long?,
    val avgSleepMin: Long?,
    val avgRestingHr: Long?,
    val avgActiveMin: Long?,
)

/**
 * Read side of the `health.daily` hot-tier signals (ARCHITECTURE §10, §12 governance):
 * - reads only the `signals` read model (written by `signal.recorded` events); never writes;
 * - honours the hot-tier TTL (rows past `ttl_until` are invisible; health TTL = 30 days, §12);
 * - a re-pull with changed numbers records a NEW signal (value-keyed id), so the LATEST per day wins;
 * - output is numbers only; provenance is always [CAPS] (`SENSOR:android.health`), never USER,
 *   so nothing here can enter planner context or be promoted to facts.
 */
class HealthDailyReader(private val database: VaultFlowDatabase) {
    private val work = database.workQueries

    fun day(day: LocalDate, nowMs: Long): HealthDay? = range(day, day, nowMs).firstOrNull()

    /** Latest aggregate per IST day in [from, to] (inclusive), oldest first. */
    fun range(from: LocalDate, to: LocalDate, nowMs: Long): List<HealthDay> {
        // Signals are stamped with their pull time, which is on/after the day they describe (≤ 31 days later).
        val fromMs = dayStartMs(from)
        val toMs = dayStartMs(to.plus(DatePeriod(days = 32)))
        val wanted = generateSequence(from) { it.plus(DatePeriod(days = 1)) }.takeWhile { it <= to }.map { it.toString() }.toSet()
        val hideStarter = com.vaultflow.shared.datatools.StarterGate.hidesStarterSignals(database) // removed starter pack
        return work.selectSignalsBetween(SignalKinds.HEALTH_DAILY, fromMs, toMs, nowMs).executeAsList()
            .filter { com.vaultflow.shared.datatools.StarterGate.visible(it.source, hideStarter) }
            .mapNotNull { row ->
                val d = runCatching { EventCodec.json.parseToJsonElement(row.data_) as JsonObject }.getOrNull() ?: return@mapNotNull null
                val dayStr = (d["day"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                if (dayStr !in wanted) return@mapNotNull null
                Triple(row.at, row.hlc, HealthDay(dayStr, d.n("steps"), d.n("sleep_min"), d.n("resting_hr"), d.n("active_min")))
            }
            .groupBy { it.third.day }
            .map { (_, v) -> v.maxWith(compareBy<Triple<Long, String, HealthDay>> { it.first }.thenBy { it.second }).third }
            .sortedBy { it.day }
    }

    /** Averages over the [days] IST days ending yesterday (today is partial). Null when there is no data. */
    fun trend(nowMs: Long, days: Int = 7): HealthTrend? {
        val today = IstTime.toLocalDateTime(nowMs).date
        val rows = range(today.plus(DatePeriod(days = -days)), today.plus(DatePeriod(days = -1)), nowMs)
        if (rows.isEmpty()) return null
        fun avg(f: (HealthDay) -> Long?) = rows.mapNotNull(f).takeIf { it.isNotEmpty() }?.let { it.sum() / it.size }
        return HealthTrend(days, avg { it.steps }, avg { it.sleepMin }, avg { it.restingHr }, avg { it.activeMin })
    }

    /**
     * Flow E energy input: −1 on every hour after a short night (< [SHORT_SLEEP_MIN] of sleep that ended
     * on [day]), else 0. A bounded integer derived from a number, so it cannot carry injected text.
     */
    fun energyOffset(day: LocalDate, nowMs: Long): Int {
        val sleep = day(day, nowMs)?.sleepMin ?: return 0
        return if (sleep in 1 until SHORT_SLEEP_MIN) -1 else 0
    }

    private fun JsonObject.n(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    companion object {
        const val SHORT_SLEEP_MIN = 360L

        /** Health retention (§12 governance: sensitive data kept ≤ 30 days, never promoted to facts). */
        const val RETENTION_MS = 30L * 86_400_000L
        val CAPS: List<CapSource> = ConnectorIds.caps(ConnectorIds.HEALTH)

        fun dayStartMs(day: LocalDate): Long = IstTime.toEpochMs(LocalDateTime(day, LocalTime(0, 0)))

        /**
         * Pull windows for the platform connector (keeps kotlinx-datetime out of androidCore): the last [count]
         * IST days, newest first, as (day "YYYY-MM-DD", dayStartMs, nextDayStartMs).
         */
        fun pullWindows(nowMs: Long, count: Int): List<Triple<String, Long, Long>> {
            val today = IstTime.toLocalDateTime(nowMs).date
            return (0 until count).map { back ->
                val d = today.plus(DatePeriod(days = -back))
                Triple(d.toString(), dayStartMs(d), dayStartMs(d.plus(DatePeriod(days = 1))))
            }
        }

        /** "7h 20m" style. */
        fun hm(min: Long): String = "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m"
    }
}
