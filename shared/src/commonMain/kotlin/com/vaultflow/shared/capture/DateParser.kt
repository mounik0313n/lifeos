package com.vaultflow.shared.capture

import com.vaultflow.shared.model.IstTime
import kotlin.time.Instant
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/**
 * Configurable rules for [DateParser].
 * Defaults follow owner decisions:
 * - Timezone: `Asia/Kolkata`
 * - `"5 baje"` (no am/pm): 1–7 → PM, 8–11 → AM, 12 → noon
 * - Same weekday → next week (+7 days)
 * - `"next <weekday>"` → coming occurrence
 * - Date without explicit time → 23:59 IST (`hasExplicitTime = false`)
 */
data class DateParserConfig(
    val utcOffset: UtcOffset = IstTime.OFFSET,
    val ambiguousHourPmRange: IntRange = 1..7,
    val sameWeekdayNextWeek: Boolean = true,
    val nextWeekdayIsComing: Boolean = true,
    val dateOnlyHour: Int = 23,
    val dateOnlyMinute: Int = 59,
)

data class ParsedDateResult(
    val epochMs: Long,
    val matchedSpans: List<IntRange>,
    val matchedText: String,
    val hasExplicitTime: Boolean,
)

/**
 * Pure, deterministic English + Hinglish date/time parser.
 * Never reads system clock; callers always supply `nowMs`.
 */
class DateParser(
    val config: DateParserConfig = DateParserConfig(),
) {
    fun parse(text: String, nowMs: Long): ParsedDateResult? {
        if (text.isBlank()) return null
        // Char-by-char lowercase keeps indices aligned with [text] (String.lowercase() can change length,
        // e.g. 'İ' -> 2 chars, which made span substrings run past the end).
        val lower = lowercasePreservingLength(text)

        // Guard ambiguous / hedged phrasing so we never guess a wrong deadline.
        if (AMBIGUOUS_PHRASE_RE.containsMatchIn(lower)) return null

        val nowLocal = IstTime.toLocalDateTime(nowMs)
        val today = nowLocal.date

        // 1. Relative offset ("in 15 mins", "in 2 hours", "in an hour", "in half an hour", "in 3 days", "in 2 weeks")
        parseRelativeOffset(lower, nowMs, today)?.let { return it }

        val spans = mutableListOf<IntRange>()
        var date: LocalDate? = null
        var time: LocalTime? = null
        var forceNextDayForMidnight = false

        // 2. Date extraction
        parseExplicitDate(lower, today)?.let { (d, range) ->
            date = d
            spans.add(range)
        }
        if (date == null) {
            parseRelativeDay(lower, today)?.let { (d, range, impliedTime) ->
                date = d
                spans.add(range)
                if (impliedTime != null) time = impliedTime
            }
        }
        if (date == null) {
            parseWeekday(lower, today)?.let { (d, range) ->
                date = d
                spans.add(range)
            }
        }

        // 3. Time extraction
        if (time == null) {
            parseTime(lower)?.let { (t, range, nextDayMidnight) ->
                time = t
                spans.add(range)
                forceNextDayForMidnight = nextDayMidnight
            }
        }

        if (date == null && time == null) return null

        val hasExplicitTime = time != null
        val resolvedDate: LocalDate
        val resolvedTime: LocalTime

        when {
            date != null && time != null -> {
                resolvedTime = time
                resolvedDate = if (forceNextDayForMidnight) date.plus(DatePeriod(days = 1)) else date
            }
            date != null && time == null -> {
                resolvedDate = date
                resolvedTime = LocalTime(config.dateOnlyHour, config.dateOnlyMinute)
            }
            else -> {
                // Bare time without explicit date
                resolvedTime = checkNotNull(time)
                if (forceNextDayForMidnight) {
                    resolvedDate = today.plus(DatePeriod(days = 1))
                } else {
                    val candidateToday = LocalDateTime(today, resolvedTime).toInstant(config.utcOffset).toEpochMilliseconds()
                    resolvedDate = if (candidateToday <= nowMs) today.plus(DatePeriod(days = 1)) else today
                }
            }
        }

        val epochMs = LocalDateTime(resolvedDate, resolvedTime)
            .toInstant(config.utcOffset)
            .toEpochMilliseconds()

        val matchedText = spans.sortedBy { it.first }
            .joinToString(" ") { text.substring(it.first, (it.last + 1).coerceAtMost(text.length)).trim() }
            .trim()

        return ParsedDateResult(
            epochMs = epochMs,
            matchedSpans = spans,
            matchedText = matchedText,
            hasExplicitTime = hasExplicitTime,
        )
    }

    /** Strips matched date/time phrases to yield a clean task title. */
    fun parseAndStrip(text: String, nowMs: Long): Pair<String, ParsedDateResult?> {
        val result = parse(text, nowMs) ?: return text.trim() to null
        val chars = text.toCharArray()
        for (span in result.matchedSpans) {
            val end = minOf(span.last, chars.lastIndex)
            for (i in maxOf(0, span.first)..end) {
                chars[i] = ' '
            }
        }
        val cleaned = chars.concatToString()
            .replace(TRAILING_PREP_RE, " ")
            .replace(MULTI_SPACE_RE, " ")
            .trim()
        return (cleaned.ifEmpty { text.trim() }) to result
    }

    private fun parseRelativeOffset(lower: String, nowMs: Long, today: LocalDate): ParsedDateResult? {
        HALF_HOUR_RE.find(lower)?.let { m ->
            return ParsedDateResult(nowMs + 30L * 60_000L, listOf(m.range), m.value.trim(), true)
        }
        AN_HOUR_RE.find(lower)?.let { m ->
            return ParsedDateResult(nowMs + 60L * 60_000L, listOf(m.range), m.value.trim(), true)
        }
        REL_NUM_RE.find(lower)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return null
            if (n <= 0L) return null
            val unit = m.groupValues[2]
            return when {
                unit.startsWith("sec") -> ParsedDateResult(nowMs + n * 1_000L, listOf(m.range), m.value.trim(), true)
                unit.startsWith("min") -> ParsedDateResult(nowMs + n * 60_000L, listOf(m.range), m.value.trim(), true)
                unit.startsWith("hr") || unit.startsWith("hour") -> ParsedDateResult(nowMs + n * 3_600_000L, listOf(m.range), m.value.trim(), true)
                unit.startsWith("day") -> {
                    val d = today.plus(DatePeriod(days = n.toInt()))
                    val ms = LocalDateTime(d, LocalTime(config.dateOnlyHour, config.dateOnlyMinute)).toInstant(config.utcOffset).toEpochMilliseconds()
                    ParsedDateResult(ms, listOf(m.range), m.value.trim(), false)
                }
                unit.startsWith("week") -> {
                    val d = today.plus(DatePeriod(days = (n * 7L).toInt()))
                    val ms = LocalDateTime(d, LocalTime(config.dateOnlyHour, config.dateOnlyMinute)).toInstant(config.utcOffset).toEpochMilliseconds()
                    ParsedDateResult(ms, listOf(m.range), m.value.trim(), false)
                }
                else -> null
            }
        }
        return null
    }

    private fun parseRelativeDay(lower: String, today: LocalDate): Triple<LocalDate, IntRange, LocalTime?>? {
        DAY_AFTER_TOMORROW_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 2)), it.range, null) }
        PARSO_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 2)), it.range, null) }
        TOMORROW_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 1)), it.range, null) }
        TONIGHT_RE.find(lower)?.let { return Triple(today, it.range, LocalTime(21, 0)) }
        TODAY_RE.find(lower)?.let { return Triple(today, it.range, null) }
        return null
    }

    private fun parseWeekday(lower: String, today: LocalDate): Pair<LocalDate, IntRange>? {
        // Bare 'sat'/'sun' are ordinary English words ("sat with Rahul", "sun cream"): only a weekday
        // with this/next/coming or a preceding "on".
        val m = WEEKDAY_RE.findAll(lower).firstOrNull { c ->
            val token = c.groupValues[2]
            token !in AMBIGUOUS_WEEKDAY_TOKENS || c.groupValues[1].isNotBlank() ||
                lower.substring(0, c.range.first).trimEnd().endsWith(" on") || lower.substring(0, c.range.first).trimEnd() == "on"
        } ?: return null
        val prefix = m.groupValues[1].trim()
        val targetDow = dayOfWeekFromToken(m.groupValues[2]) ?: return null
        val currentIso = today.dayOfWeek.ordinal + 1 // Mon=1..Sun=7
        val targetIso = targetDow.ordinal + 1
        var delta = (targetIso - currentIso + 7) % 7
        if (delta == 0 && config.sameWeekdayNextWeek) {
            delta = 7
        }
        if (prefix == "next" && !config.nextWeekdayIsComing && delta < 7) {
            delta += 7
        }
        return today.plus(DatePeriod(days = delta)) to m.range
    }

    private fun parseExplicitDate(lower: String, today: LocalDate): Pair<LocalDate, IntRange>? {
        NUMERIC_DATE_RE.findAll(lower).firstOrNull { isPlausibleNumericDate(lower, it) }?.let { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@let
            val month = m.groupValues[2].toIntOrNull() ?: return@let
            val rawYear = m.groupValues[3]
            val year = when {
                rawYear.isEmpty() -> today.year
                rawYear.length == 2 -> 2000 + rawYear.toInt()
                else -> rawYear.toInt()
            }
            val candidate = safeLocalDate(year, month, day) ?: return null
            val resolved = if (rawYear.isEmpty() && candidate < today) {
                safeLocalDate(year + 1, month, day) ?: return null
            } else {
                candidate
            }
            return resolved to m.range
        }
        DAY_MONTH_RE.find(lower)?.let { m ->
            val day = m.groupValues[1].toIntOrNull() ?: return@let
            val month = monthFromToken(m.groupValues[2]) ?: return@let
            val candidate = safeLocalDate(today.year, month, day) ?: return null
            val resolved = if (candidate < today) safeLocalDate(today.year + 1, month, day) ?: return null else candidate
            return resolved to m.range
        }
        MONTH_DAY_RE.find(lower)?.let { m ->
            val month = monthFromToken(m.groupValues[1]) ?: return@let
            val day = m.groupValues[2].toIntOrNull() ?: return@let
            val candidate = safeLocalDate(today.year, month, day) ?: return null
            val resolved = if (candidate < today) safeLocalDate(today.year + 1, month, day) ?: return null else candidate
            return resolved to m.range
        }
        return null
    }

    private fun parseTime(lower: String): Triple<LocalTime, IntRange, Boolean>? {
        // "raat 12" / "raat 12 baje" -> 00:00 next day
        RAAT_12_RE.find(lower)?.let { return Triple(LocalTime(0, 0), it.range, true) }
        MIDNIGHT_RE.find(lower)?.let { return Triple(LocalTime(0, 0), it.range, true) }
        NOON_RE.find(lower)?.let { return Triple(LocalTime(12, 0), it.range, false) }

        // Hinglish "<period>? <H>(:<MM>)? baje"
        BAJE_RE.find(lower)?.let { m ->
            val period = m.groupValues[1].trim()
            val rawHour = m.groupValues[2].toIntOrNull() ?: return@let
            val minute = m.groupValues[3].toIntOrNull() ?: 0
            if (rawHour !in 1..12 || minute !in 0..59) return null
            val hour24 = when (period) {
                "subah", "savere" -> if (rawHour == 12) 0 else rawHour
                "dopahar", "shaam", "sham", "raat" -> if (rawHour == 12) 12 else rawHour + 12
                else -> when {
                    rawHour == 12 -> 12
                    rawHour in config.ambiguousHourPmRange -> rawHour + 12
                    else -> rawHour
                }
            }
            return Triple(LocalTime(hour24, minute), m.range, false)
        }

        // 12-hour with am/pm ("at 6pm", "6:30 pm", "10am")
        AMPM_TIME_RE.find(lower)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3]
            if (rawHour !in 1..12 || minute !in 0..59) return null
            val hour24 = when {
                ampm == "am" && rawHour == 12 -> 0
                ampm == "am" -> rawHour
                ampm == "pm" && rawHour == 12 -> 12
                else -> rawHour + 12
            }
            return Triple(LocalTime(hour24, minute), m.range, false)
        }

        // 24-hour ("18:00", "09:30")
        H24_TIME_RE.find(lower)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: return@let
            if (hour !in 0..23 || minute !in 0..59) return null
            return Triple(LocalTime(hour, minute), m.range, false)
        }

        // Named parts of day
        NAMED_PERIOD_RE.find(lower)?.let { m ->
            val t = when (m.groupValues[1]) {
                "morning" -> LocalTime(9, 0)
                "afternoon" -> LocalTime(14, 0)
                "evening" -> LocalTime(18, 0)
                "night" -> LocalTime(21, 0)
                else -> return null
            }
            return Triple(t, m.range, false)
        }

        return null
    }

    private fun safeLocalDate(year: Int, month: Int, day: Int): LocalDate? =
        runCatching { LocalDate(year, month, day) }.getOrNull()

    private fun dayOfWeekFromToken(token: String): DayOfWeek? = when (token) {
        "mon", "monday" -> DayOfWeek.MONDAY
        "tue", "tues", "tuesday" -> DayOfWeek.TUESDAY
        "wed", "wednesday" -> DayOfWeek.WEDNESDAY
        "thu", "thur", "thurs", "thursday" -> DayOfWeek.THURSDAY
        "fri", "friday" -> DayOfWeek.FRIDAY
        "sat", "saturday" -> DayOfWeek.SATURDAY
        "sun", "sunday" -> DayOfWeek.SUNDAY
        else -> null
    }

    private fun monthFromToken(token: String): Int? = when {
        token.startsWith("jan") -> 1
        token.startsWith("feb") -> 2
        token.startsWith("mar") -> 3
        token.startsWith("apr") -> 4
        token == "may" -> 5
        token.startsWith("jun") -> 6
        token.startsWith("jul") -> 7
        token.startsWith("aug") -> 8
        token.startsWith("sep") -> 9
        token.startsWith("oct") -> 10
        token.startsWith("nov") -> 11
        token.startsWith("dec") -> 12
        else -> null
    }

    private companion object {
        val AMBIGUOUS_PHRASE_RE = Regex("""\b(sometime|maybe|perhaps|whenever|eventually|kal\s+ya\s+parso|aaj\s+ya\s+kal|not\s+sure)\b""")
        val HALF_HOUR_RE = Regex("""\bin\s+(?:a\s+)?half\s+(?:an\s+)?hour\b""")
        val AN_HOUR_RE = Regex("""\bin\s+an\s+hour\b""")
        val REL_NUM_RE = Regex("""\bin\s+(\d+)\s+(secs?|seconds?|mins?|minutes?|hrs?|hours?|days?|weeks?)\b""")
        val DAY_AFTER_TOMORROW_RE = Regex("""\bday\s+after\s+tomorrow\b""")
        val PARSO_RE = Regex("""\bparso[n]?\b""")
        val TOMORROW_RE = Regex("""\b(tomorrow|tmrw|tmr|kal)\b""")
        val TONIGHT_RE = Regex("""\btonight\b""")
        val TODAY_RE = Regex("""\b(today|aaj)\b""")
        val WEEKDAY_RE = Regex("""\b(?:(this|next|coming)\s+)?(monday|mon|tuesday|tues|tue|wednesday|wed|thursday|thurs|thur|thu|friday|fri|saturday|sat|sunday|sun)\b""")
        private val AMBIGUOUS_WEEKDAY_TOKENS = setOf("sat", "sun")

        /** Units/time markers after `a-b` that mean a range or count, not a d-m date ("10-11 am", "3-4 times"). */
        private val RANGE_SUFFIX_RE = Regex(
            """^\s*(?:am|pm|a\.m|p\.m|baje|bje|times?|x\b|reps?|sets?|mins?|minutes?|hrs?|hours?|h\b|days?|weeks?|months?|km|kg|people|pages?)""",
        )

        private fun lowercasePreservingLength(text: String): String =
            buildString(text.length) { for (c in text) append(c.lowercaseChar()) }

        private fun isPlausibleNumericDate(lower: String, m: MatchResult): Boolean {
            val hasYear = m.groupValues[3].isNotEmpty()
            if (!hasYear && m.value == "24/7") return false // "24/7 support" is not 24 July
            val usesDash = m.value.contains('-')
            if (usesDash && !hasYear && RANGE_SUFFIX_RE.containsMatchIn(lower.substring(m.range.last + 1))) return false
            return true
        }

        val NUMERIC_DATE_RE = Regex("""\b(\d{1,2})[/-](\d{1,2})(?:[/-](\d{2,4}))?\b""")
        val DAY_MONTH_RE = Regex("""\b(\d{1,2})(?:st|nd|rd|th)?\s+(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\b""")
        val MONTH_DAY_RE = Regex("""\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\s+(\d{1,2})(?:st|nd|rd|th)?\b""")
        val RAAT_12_RE = Regex("""\braat\s+12(?::00)?(?:\s*baje)?\b""")
        val MIDNIGHT_RE = Regex("""\b(?:at\s+)?midnight\b""")
        val NOON_RE = Regex("""\b(?:at\s+)?noon\b""")
        val BAJE_RE = Regex("""\b(?:(subah|savere|dopahar|shaam|sham|raat)\s+)?(\d{1,2})(?::(\d{2}))?\s*baje\b""")
        val AMPM_TIME_RE = Regex("""\b(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)\b""")
        val H24_TIME_RE = Regex("""\b(?:at\s+)?(\d{1,2}):(\d{2})\b""")
        val NAMED_PERIOD_RE = Regex("""\b(morning|afternoon|evening|night)\b""")
        val TRAILING_PREP_RE = Regex("""\s+\b(at|on|by)\b\s*$""", RegexOption.IGNORE_CASE)
        val MULTI_SPACE_RE = Regex("""\s+""")
    }
}
