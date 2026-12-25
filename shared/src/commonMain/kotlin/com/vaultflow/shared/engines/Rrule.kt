package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant

/**
 * Deterministic RRULE calculator in `Asia/Kolkata`.
 * Always computes the next occurrence from the **scheduled `anchorMs` (series anchor)**
 * — never from `firedAt` — and skips forward to the first occurrence strictly `> nowMs`.
 */
object Rrule {
    val IST: UtcOffset = IstTime.OFFSET

    fun nextOccurrence(
        rrule: String,
        anchorMs: Long,
        nowMs: Long,
        offset: UtcOffset = IST,
    ): Long? {
        val parts = rrule.uppercase()
            .split(";")
            .mapNotNull { seg ->
                val idx = seg.indexOf('=')
                if (idx <= 0) null else seg.substring(0, idx).trim() to seg.substring(idx + 1).trim()
            }
            .toMap()

        val freq = parts["FREQ"] ?: return null
        val anchorLocal = IstTime.toLocalDateTime(anchorMs)
        val byDay = parts["BYDAY"]
            ?.split(",")
            ?.mapNotNull { tokenToDayOfWeek(it.trim()) }
            ?.toSet()
            .orEmpty()

        var candidateDate = anchorLocal.date
        val anchorTime = anchorLocal.time

        return when (freq) {
            "DAILY" -> {
                var safety = 0
                while (safety < 4000) {
                    candidateDate = candidateDate.plus(DatePeriod(days = 1))
                    val ms = LocalDateTime(candidateDate, anchorTime).toInstant(offset).toEpochMilliseconds()
                    if (ms > nowMs) return ms
                    safety++
                }
                null
            }
            "WEEKLY" -> {
                if (byDay.isEmpty()) {
                    var safety = 0
                    while (safety < 600) {
                        candidateDate = candidateDate.plus(DatePeriod(days = 7))
                        val ms = LocalDateTime(candidateDate, anchorTime).toInstant(offset).toEpochMilliseconds()
                        if (ms > nowMs) return ms
                        safety++
                    }
                    null
                } else {
                    var safety = 0
                    while (safety < 4000) {
                        candidateDate = candidateDate.plus(DatePeriod(days = 1))
                        if (candidateDate.dayOfWeek in byDay) {
                            val ms = LocalDateTime(candidateDate, anchorTime).toInstant(offset).toEpochMilliseconds()
                            if (ms > nowMs) return ms
                        }
                        safety++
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
