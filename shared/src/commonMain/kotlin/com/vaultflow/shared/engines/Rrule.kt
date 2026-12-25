package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import kotlin.time.Instant
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/**
 * Minimal deterministic RRULE calculator in `Asia/Kolkata`.
 * Supports `FREQ=DAILY`, `FREQ=WEEKLY`, and `FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR`.
 */
object Rrule {
    val IST: UtcOffset = IstTime.OFFSET

    fun nextOccurrence(rrule: String, fromMs: Long, offset: UtcOffset = IST): Long? {
        val parts = rrule.uppercase()
            .split(";")
            .mapNotNull { seg ->
                val idx = seg.indexOf('=')
                if (idx <= 0) null else seg.substring(0, idx).trim() to seg.substring(idx + 1).trim()
            }
            .toMap()

        val freq = parts["FREQ"] ?: return null
        val local = IstTime.toLocalDateTime(fromMs)
        val byDay = parts["BYDAY"]
            ?.split(",")
            ?.mapNotNull { tokenToDayOfWeek(it.trim()) }
            ?.toSet()
            .orEmpty()

        return when (freq) {
            "DAILY" -> LocalDateTime(local.date.plus(DatePeriod(days = 1)), local.time)
                .toInstant(offset)
                .toEpochMilliseconds()
            "WEEKLY" -> {
                if (byDay.isEmpty()) {
                    LocalDateTime(local.date.plus(DatePeriod(days = 7)), local.time)
                        .toInstant(offset)
                        .toEpochMilliseconds()
                } else {
                    var candidate = local.date
                    repeat(8) {
                        candidate = candidate.plus(DatePeriod(days = 1))
                        if (candidate.dayOfWeek in byDay) {
                            return LocalDateTime(candidate, local.time)
                                .toInstant(offset)
                                .toEpochMilliseconds()
                        }
                    }
                    null
                }
            }
            else -> null
        }
    }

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
