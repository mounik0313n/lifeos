package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import kotlinx.datetime.number
import kotlinx.datetime.plus

/**
 * P0-1 date / time picker maths for the task editor: pure and deterministic. Days and times are IST (display and
 * scheduling only); the result is always UTC epoch ms. Every value the picker can produce is a real date: a day comes
 * from [monthGrid] or a quick chip, a time from a time chip or a validated `HH:mm`.
 */
object DuePicker {
    enum class Quick { TODAY, TOMORROW, WEEKEND, NEXT_WEEK, NONE }

    const val MORNING_MIN = 9 * 60
    const val AFTERNOON_MIN = 14 * 60
    const val EVENING_MIN = 18 * 60
    private const val LAST_SLOT_MIN = 23 * 60 + 59

    fun today(nowMs: Long): LocalDate = IstTime.toLocalDateTime(nowMs).date

    /** The day a quick chip stands for (null = No date). Weekend = the coming Saturday (today if it is the weekend). */
    fun quickDate(q: Quick, nowMs: Long): LocalDate? {
        val t = today(nowMs)
        return when (q) {
            Quick.TODAY -> t
            Quick.TOMORROW -> t.plus(DatePeriod(days = 1))
            Quick.WEEKEND -> when (t.dayOfWeek) {
                DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> t
                else -> t.plus(DatePeriod(days = DayOfWeek.SATURDAY.ordinal - t.dayOfWeek.ordinal))
            }
            Quick.NEXT_WEEK -> t.plus(DatePeriod(days = 7 - t.dayOfWeek.ordinal)) // next Monday
            Quick.NONE -> null
        }
    }

    /** Default time for a newly picked [date]: Tomorrow / later = morning; today = evening, or the next half hour once evening has passed. */
    fun defaultMinute(date: LocalDate, nowMs: Long): Int {
        val now = IstTime.toLocalDateTime(nowMs)
        if (date != now.date) return if (date > now.date) MORNING_MIN else EVENING_MIN
        val nowMin = now.hour * 60 + now.minute
        return if (nowMin < EVENING_MIN) EVENING_MIN else minOf(((nowMin / 30) + 1) * 30, LAST_SLOT_MIN)
    }

    /** IST day + minute of day → UTC ms. [minute] is clamped to 00:00..23:59 so it can never overflow into another day. */
    fun toEpochMs(date: LocalDate, minute: Int): Long {
        val m = minute.coerceIn(0, 24 * 60 - 1)
        return IstTime.toEpochMs(LocalDateTime(date, LocalTime(m / 60, m % 60)))
    }

    /** UTC ms → IST (day, minute of day). */
    fun fromEpochMs(epochMs: Long): Pair<LocalDate, Int> {
        val dt = IstTime.toLocalDateTime(epochMs)
        return dt.date to dt.hour * 60 + dt.minute
    }

    /** Which quick chip a stored due matches (null = none of them, e.g. a date picked in the grid). */
    fun quickFor(date: LocalDate?, nowMs: Long): Quick? {
        if (date == null) return Quick.NONE
        return listOf(Quick.TODAY, Quick.TOMORROW, Quick.WEEKEND, Quick.NEXT_WEEK).firstOrNull { quickDate(it, nowMs) == date }
    }

    /** Month grid, Monday first: leading / trailing nulls pad whole weeks (length is a multiple of 7, 28..42). */
    fun monthGrid(year: Int, month: Month): List<LocalDate?> {
        val first = LocalDate(year, month, 1)
        val days = daysIn(year, month)
        val lead = first.dayOfWeek.ordinal
        val cells = ArrayList<LocalDate?>(42)
        repeat(lead) { cells += null }
        for (d in 1..days) cells += LocalDate(year, month, d)
        while (cells.size % 7 != 0) cells += null
        return cells
    }

    fun daysIn(year: Int, month: Month): Int {
        val next = if (month == Month.DECEMBER) LocalDate(year + 1, Month.JANUARY, 1) else LocalDate(year, Month.entries[month.ordinal + 1], 1)
        return next.plus(DatePeriod(days = -1)).day
    }

    /** Month shown after [delta] steps from (year, month). */
    fun shiftMonth(year: Int, month: Month, delta: Int): Pair<Int, Month> {
        val idx = year * 12 + month.ordinal + delta
        return Math2.floorDiv(idx, 12) to Month.entries[Math2.floorMod(idx, 12)]
    }

    /** `HH:mm` (24 h) → minute of day, or null if it is not a real time. */
    fun parseTime(text: String): Int? = IstFormatter.parseHhMm(text)

    fun formatMinute(minute: Int): String = "${(minute / 60).toString().padStart(2, '0')}:${(minute % 60).toString().padStart(2, '0')}"

    fun monthNumber(month: Month): Int = month.number

    /** Integer floor division / modulo without java.* (commonMain). */
    private object Math2 {
        fun floorDiv(a: Int, b: Int): Int = if (a >= 0) a / b else -((-a + b - 1) / b)
        fun floorMod(a: Int, b: Int): Int = a - floorDiv(a, b) * b
    }
}
