package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant

/**
 * Deterministic RRULE calculator in `Asia/Kolkata` (RFC 5545 subset, audit fix 2026-12-25).
 *
 * Supported: `FREQ=DAILY|WEEKLY|MONTHLY|YEARLY`, `INTERVAL=n` (≥ 1), `BYDAY=MO,..` (WEEKLY: days of the
 * week, weeks counted from the anchor's Monday week with WKST=MO; DAILY: day filter), `COUNT=n`, `UNTIL=`
 * (`YYYYMMDD` = end of that IST day, `YYYYMMDDTHHMMSS` = IST local, `…Z` = UTC).
 * MONTHLY / YEARLY repeat the anchor's day of month (and month); months / years without that day
 * (31st, 29 Feb) are skipped, as in RFC 5545.
 *
 * Always computes from the **scheduled `anchorMs`** (the occurrence that just fired / is current),
 * never from `firedAt`, and skips forward to the first occurrence strictly `> nowMs`.
 *
 * `COUNT` counts occurrences **from the anchor, inclusive**: the reminder row stores the rule
 * [Advance.rrule] returned by [advance], whose `COUNT` is decremented by every occurrence consumed
 * (fired or skipped while the device was off), so a finished series returns null.
 * Unknown / malformed rules return null (the reminder becomes one-shot), never throw.
 */
object Rrule {
    val IST: UtcOffset = IstTime.OFFSET
    private const val MAX_STEPS = 100_000

    data class Advance(val nextMs: Long, val rrule: String)

    fun nextOccurrence(
        rrule: String,
        anchorMs: Long,
        nowMs: Long,
        offset: UtcOffset = IST,
    ): Long? = advance(rrule, anchorMs, nowMs, offset)?.nextMs

    fun advance(rrule: String, anchorMs: Long, nowMs: Long, offset: UtcOffset = IST): Advance? {
        val parts = parse(rrule) ?: return null
        val freq = parts["FREQ"] ?: return null
        if (freq !in setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")) return null
        val interval = parts["INTERVAL"]?.let { it.toIntOrNull() ?: return null } ?: 1
        if (interval < 1) return null
        val count = parts["COUNT"]?.let { it.toIntOrNull() ?: return null }
        if (count != null && count < 1) return null
        val until = parts["UNTIL"]?.let { parseUntil(it, offset) ?: return null }
        val byDay = parts["BYDAY"]?.split(",")?.map { tokenToDayOfWeek(it.trim()) ?: return null }?.toSet().orEmpty()

        val anchorLocal = LocalDateTime(
            IstTime.toLocalDateTime(anchorMs).date, IstTime.toLocalDateTime(anchorMs).time,
        )
        val anchorDate = anchorLocal.date
        val time: LocalTime = anchorLocal.time
        var remaining = count?.let { it - 1 } // occurrences still allowed after the anchor
        if (remaining != null && remaining <= 0) return null

        var cursor = anchorDate
        var k = 0
        var steps = 0
        while (steps++ < MAX_STEPS) {
            val date: LocalDate = when (freq) {
                "DAILY" -> { cursor = cursor.plus(DatePeriod(days = interval)); cursor.takeIf { byDay.isEmpty() || it.dayOfWeek in byDay } }
                "WEEKLY" -> if (byDay.isEmpty()) {
                    cursor = cursor.plus(DatePeriod(days = 7 * interval)); cursor
                } else {
                    cursor = cursor.plus(DatePeriod(days = 1))
                    val weeks = mondayOf(anchorDate).daysUntil(mondayOf(cursor)) / 7
                    cursor.takeIf { it.dayOfWeek in byDay && weeks % interval == 0 }
                }
                "MONTHLY" -> { k++; monthPlus(anchorDate, k * interval) }
                else -> { k++; yearPlus(anchorDate, k * interval) }
            } ?: continue
            val ms = LocalDateTime(date, time).toInstant(offset).toEpochMilliseconds()
            if (until != null && ms > until) return null
            if (ms > nowMs) return Advance(ms, if (remaining == null) rrule else withCount(rrule, remaining))
            if (remaining != null) {
                remaining--
                if (remaining <= 0) return null
            }
        }
        return null
    }

    private fun parse(rrule: String): Map<String, String>? {
        val segs = rrule.uppercase().removePrefix("RRULE:").split(";").map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableMapOf<String, String>()
        for (seg in segs) {
            val idx = seg.indexOf('=')
            if (idx <= 0) return null
            out[seg.substring(0, idx).trim()] = seg.substring(idx + 1).trim()
        }
        return out
    }

    private fun withCount(rrule: String, count: Int): String =
        rrule.split(";").joinToString(";") { seg -> if (seg.trim().uppercase().startsWith("COUNT=")) "COUNT=$count" else seg }

    /** UNTIL in ms (inclusive bound). */
    private fun parseUntil(raw: String, offset: UtcOffset): Long? {
        val m = Regex("""^(\d{4})(\d{2})(\d{2})(?:T(\d{2})(\d{2})(\d{2})(Z)?)?$""").matchEntire(raw) ?: return null
        val g = m.groupValues
        val date = runCatching { LocalDate(g[1].toInt(), g[2].toInt(), g[3].toInt()) }.getOrNull() ?: return null
        if (g[4].isEmpty()) return LocalDateTime(date, LocalTime(23, 59, 59)).toInstant(offset).toEpochMilliseconds()
        val t = runCatching { LocalTime(g[4].toInt(), g[5].toInt(), g[6].toInt()) }.getOrNull() ?: return null
        return LocalDateTime(date, t).toInstant(if (g[7] == "Z") UtcOffset.ZERO else offset).toEpochMilliseconds()
    }

    private fun mondayOf(d: LocalDate): LocalDate = d.minus(DatePeriod(days = d.dayOfWeek.ordinal))

    private fun monthPlus(anchor: LocalDate, months: Int): LocalDate? {
        val total = anchor.year * 12 + (anchor.month.ordinal) + months
        return runCatching { LocalDate(total / 12, total % 12 + 1, anchor.day) }.getOrNull()
    }

    private fun yearPlus(anchor: LocalDate, years: Int): LocalDate? =
        runCatching { LocalDate(anchor.year + years, anchor.month.ordinal + 1, anchor.day) }.getOrNull()

    private fun tokenToDayOfWeek(tok: String): DayOfWeek? = when (tok) {
        "MO" -> DayOfWeek.MONDAY
        "TU" -> DayOfWeek.TUESDAY
        "WE" -> DayOfWeek.WEDNESDAY
        "TH" -> DayOfWeek.THURSDAY
        "FR" -> DayOfWeek.FRIDAY
        "SA" -> DayOfWeek.SATURDAY
        "SU" -> DayOfWeek.SUNDAY
        else -> null
    }
}
