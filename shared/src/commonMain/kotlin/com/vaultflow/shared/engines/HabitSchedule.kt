package com.vaultflow.shared.engines

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * Habit schedule format (deterministic, IST calendar days):
 * - `daily`    → every day
 * - `weekdays` → Monday to Friday
 * - a comma list of `mon,tue,wed,thu,fri,sat,sun` (any order, case/space-insensitive), e.g. `mon,wed,fri`
 * Anything else is invalid and rejected when a habit is created or edited.
 */
object HabitSchedule {
    private val DAY_TOKENS = mapOf(
        "mon" to DayOfWeek.MONDAY,
        "tue" to DayOfWeek.TUESDAY,
        "wed" to DayOfWeek.WEDNESDAY,
        "thu" to DayOfWeek.THURSDAY,
        "fri" to DayOfWeek.FRIDAY,
        "sat" to DayOfWeek.SATURDAY,
        "sun" to DayOfWeek.SUNDAY,
    )
    private val WEEKDAYS = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
    private const val MAX_LOOKBACK_DAYS = 400

    /** Days of week the schedule covers, or null when the text is not a valid schedule. */
    fun parse(schedule: String): Set<DayOfWeek>? {
        val s = schedule.trim().lowercase()
        return when (s) {
            "daily" -> DayOfWeek.entries.toSet()
            "weekdays" -> WEEKDAYS
            else -> {
                val tokens = s.split(',').map { it.trim() }
                if (tokens.isEmpty() || tokens.any { it !in DAY_TOKENS }) null else tokens.map { DAY_TOKENS.getValue(it) }.toSet()
            }
        }
    }

    /** Canonical form stored in events (`daily`, `weekdays`, or a mon..sun ordered comma list). */
    fun normalize(schedule: String): String? {
        val s = schedule.trim().lowercase()
        if (s == "daily" || s == "weekdays") return s
        val days = parse(s) ?: return null
        return DAY_TOKENS.entries.filter { it.value in days }.joinToString(",") { it.key }
    }

    fun isValid(schedule: String): Boolean = parse(schedule) != null

    fun matches(schedule: String, day: LocalDate): Boolean = parse(schedule)?.contains(day.dayOfWeek) == true

    /**
     * Current streak: consecutive *scheduled* days marked done, counting back from [today].
     * Unscheduled days are skipped (they neither break nor extend the streak). If [today] is
     * scheduled but not done yet, the streak is counted from the previous scheduled day, so it
     * only breaks once a scheduled day has fully passed undone.
     */
    fun streak(schedule: String, doneDays: Set<LocalDate>, today: LocalDate): Int {
        val days = parse(schedule) ?: return 0
        var count = 0
        var d = today
        repeat(MAX_LOOKBACK_DAYS) {
            if (d.dayOfWeek in days) {
                if (d in doneDays) {
                    count++
                } else if (d != today) {
                    return count
                }
            }
            d = d.minus(DatePeriod(days = 1))
        }
        return count
    }

    /** One cell of the Mon–Sun habit week grid: [scheduled] day of the habit, [done] checked in, [today] = the IST day. */
    data class WeekCell(val date: LocalDate, val scheduled: Boolean, val done: Boolean, val today: Boolean, val future: Boolean)

    /** The Mon–Sun week containing [today] (IST calendar days) for the home Habits card. */
    fun weekCells(schedule: String, doneDays: Set<LocalDate>, today: LocalDate): List<WeekCell> {
        val days = parse(schedule).orEmpty()
        val monday = today.minus(DatePeriod(days = today.dayOfWeek.ordinal))
        return (0 until 7).map { i ->
            val d = monday.plus(DatePeriod(days = i))
            WeekCell(d, d.dayOfWeek in days, d in doneDays, d == today, d > today)
        }
    }
}
