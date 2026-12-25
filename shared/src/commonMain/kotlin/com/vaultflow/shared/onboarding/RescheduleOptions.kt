package com.vaultflow.shared.onboarding

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus

/**
 * First-week fix (§7 "Done · Snooze 10m · Reschedule"): the quick choices of the reminder Reschedule sheet, computed
 * deterministically in IST from now. "Tonight" is offered only while 20:00 today is still more than 30 min away;
 * "Tomorrow morning" uses the owner's wake time from onboarding (+30 min, default 07:00).
 */
object RescheduleOptions {
    data class Option(val code: String, val label: String, val atMs: Long)

    const val PLUS_1H = "plus_1h"
    const val TONIGHT = "tonight"
    const val TOMORROW_MORNING = "tomorrow_morning"
    private const val TONIGHT_MIN = 20 * 60
    private const val HOUR_MS = 3_600_000L

    fun quick(nowMs: Long, profile: UserProfile = UserProfile()): List<Option> {
        val now = IstTime.toLocalDateTime(nowMs)
        val tonight = at(now.date, TONIGHT_MIN)
        val morningMin = (profile.wakeMin + 30).coerceAtMost(12 * 60)
        val tomorrow = at(now.date.plus(DatePeriod(days = 1)), morningMin)
        return listOfNotNull(
            Option(PLUS_1H, "In 1 hour", nowMs + HOUR_MS),
            Option(TONIGHT, "Tonight 8:00 PM", tonight).takeIf { tonight - nowMs > HOUR_MS / 2 },
            Option(TOMORROW_MORNING, "Tomorrow ${clock12(morningMin)}", tomorrow),
        )
    }

    /** "Pick": [dayOffset] days from today (0..6) at [minuteOfDay] IST; null when that moment has passed. */
    fun pick(nowMs: Long, dayOffset: Int, minuteOfDay: Int): Long? {
        val day = IstTime.toLocalDateTime(nowMs).date.plus(DatePeriod(days = dayOffset.coerceIn(0, 6)))
        return at(day, minuteOfDay.coerceIn(0, 24 * 60 - 1)).takeIf { it > nowMs }
    }

    private fun at(day: kotlinx.datetime.LocalDate, minuteOfDay: Int): Long =
        IstTime.toEpochMs(LocalDateTime(day, LocalTime(minuteOfDay / 60, minuteOfDay % 60)))

    /** 7:00 AM / 12:30 PM. */
    fun clock12(minuteOfDay: Int): String {
        val h = minuteOfDay / 60
        val m = minuteOfDay % 60
        val h12 = if (h % 12 == 0) 12 else h % 12
        return "$h12:${m.toString().padStart(2, '0')} ${if (h < 12) "AM" else "PM"}"
    }
}
