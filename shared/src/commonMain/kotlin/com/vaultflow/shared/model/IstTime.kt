package com.vaultflow.shared.model

import kotlin.time.Instant
import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/**
 * Deterministic `Asia/Kolkata` (UTC+05:30, no DST) helpers.
 * Used exclusively in scheduling and display; all stored timestamps remain UTC epoch ms.
 */
object IstTime {
    val OFFSET: UtcOffset = UtcOffset(hours = 5, minutes = 30)
    val ZONE: TimeZone = FixedOffsetTimeZone(OFFSET)

    fun toEpochMs(dateTime: LocalDateTime): Long =
        dateTime.toInstant(OFFSET).toEpochMilliseconds()

    fun toLocalDateTime(epochMs: Long): LocalDateTime =
        Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(ZONE)
}
