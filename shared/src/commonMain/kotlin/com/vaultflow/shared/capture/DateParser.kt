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
 *
 * QA 2026-12-25 fixes (docs/plans/desk-ux-fix.md):
 * - `"tonight at 8"` / `"tonight 8 baje"` / `"kal shaam at 6"`: an evening hint (tonight, evening, night, raat,
 *   shaam) makes an ambiguous hour (no am/pm, no period word) PM; `"tonight"` alone stays 21:00.
 * - A bare `"at N"` is a time only when the text also carries a day or a part-of-day ("tomorrow at 8").
 * - An explicit time that is already past on the resolved day ("today 5pm" said at 18:00) rolls forward to the
 *   next occurrence (+1 day) and sets [ParsedDateResult.rolledForward] so callers can say so. Never a past due.
 *   `"tonight"` said after 21:00 becomes today 23:59 (date-only) instead.
 * - Past-tense `"kal"` ("kal kya kiya", "kal gaya tha") and any `"yesterday"` → no date at all.
 * - `"kal"` / `"parso"` said before [kalLateNightCutoffHour] (default 04:00 IST) count from the day that is
 *   about to start: at 00:30 on the 26th, "kal" = the 26th (how people speak before sleeping), "parso" = the 27th.
 *   English `"tomorrow"` stays calendar-literal (00:30 on the 26th → the 27th).
 * - `"note:"` / `"idea:"` text is never stripped by [DateParser.parseAndStrip] (notes keep their dates as text).
 *
 * Overnight round 2026-12-26: Telugu (romanized "Tenglish" and Telugu script) + Telugu/Devanagari digits:
 * - day words: repu/రేపు = tomorrow, ellundi/ఎల్లుండి = day after, ee roju/ఈ రోజు/ivala/ఇవాళ = today,
 *   ninna/నిన్న = yesterday (never a due date), vachhe vaaram/వచ్చే వారం = next week (+7 days, date-only);
 *   repu/ellundi follow the same late-night rule as "kal"/"parso".
 * - weekdays Somavaram … Aadivaram (+ Telugu script), "vachhe <weekday>" = the coming one.
 * - times: "N gantalaki"/"N గంటలకు", "5:30 ki"; part-of-day words poddunna/udayam (morning),
 *   madhyaanam (afternoon), saayantram (evening), raatri (night) and their Telugu-script forms set AM/PM.
 * - Telugu-script words use a "no Telugu letter before" boundary (`` is not reliable for Telugu vowel signs).
 */
data class DateParserConfig(
    val utcOffset: UtcOffset = IstTime.OFFSET,
    val ambiguousHourPmRange: IntRange = 1..7,
    val sameWeekdayNextWeek: Boolean = true,
    val nextWeekdayIsComing: Boolean = true,
    val dateOnlyHour: Int = 23,
    val dateOnlyMinute: Int = 59,
    /** Before this IST hour, Hinglish "kal"/"parso" count from the coming day (see class doc). 0 = disabled. */
    val kalLateNightCutoffHour: Int = 4,
)

data class ParsedDateResult(
    val epochMs: Long,
    val matchedSpans: List<IntRange>,
    val matchedText: String,
    val hasExplicitTime: Boolean,
    /** True when an explicit time had already passed on the named day and was moved to the next occurrence. */
    val rolledForward: Boolean = false,
)

private data class TimeMatch(
    val time: LocalTime,
    val range: IntRange,
    val nextDayMidnight: Boolean,
    /** Hour given without am/pm or a period word ("at 8", "8 baje"): evening hints may move it to PM. */
    val ambiguousHour: Boolean,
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
        // Past tense: "yesterday ..." / "kal kya kiya" / "kal gaya tha" talk about the past, never a due date.
        if (YESTERDAY_RE.containsMatchIn(lower)) return null
        if (KAL_RE.containsMatchIn(lower) && PAST_TENSE_RE.containsMatchIn(lower)) return null

        val nowLocal = IstTime.toLocalDateTime(nowMs)
        val today = nowLocal.date

        // 1. Relative offset ("in 15 mins", "in 2 hours", "in an hour", "in half an hour", "in 3 days", "in 2 weeks")
        parseRelativeOffset(lower, nowMs, today)?.let { return it }

        val spans = mutableListOf<IntRange>()
        var date: LocalDate? = null
        var time: LocalTime? = null
        var forceNextDayForMidnight = false
        var impliedTonight = false
        var ambiguousHour = false

        // 2. Date extraction
        parseExplicitDate(lower, today)?.let { (d, range) ->
            date = d
            spans.add(range)
        }
        if (date == null) {
            val lateNight = config.kalLateNightCutoffHour > 0 && nowLocal.hour < config.kalLateNightCutoffHour
            parseRelativeDay(lower, today, lateNight)?.let { (d, range, tonight) ->
                date = d
                spans.add(range)
                impliedTonight = tonight
            }
        }
        var thisWeekdayToday = false
        if (date == null) {
            parseWeekday(lower, today)?.let { (d, range) ->
                date = d
                spans.add(range)
                thisWeekdayToday = d == today // only "this <today's weekday>" resolves to today
            }
        }

        // 3. Time extraction
        val periodHint = periodHint(lower, impliedTonight)
        parseTime(lower, allowBareAt = date != null || periodHint != null)?.let { m ->
            time = m.time
            spans.add(m.range)
            forceNextDayForMidnight = m.nextDayMidnight
            ambiguousHour = m.ambiguousHour
        }
        val parsedTime = time
        if (parsedTime != null && ambiguousHour && periodHint == PeriodHint.PM && parsedTime.hour in 1..11) {
            time = LocalTime(parsedTime.hour + 12, parsedTime.minute)
        } else if (parsedTime != null && ambiguousHour && periodHint == PeriodHint.AM && parsedTime.hour in 13..19) {
            time = LocalTime(parsedTime.hour - 12, parsedTime.minute) // "kal subah at 7" stays 07:00
        }
        if (time == null && impliedTonight) time = LocalTime(TONIGHT_DEFAULT_HOUR, 0)

        if (date == null && time == null) return null

        var hasExplicitTime = time != null
        var resolvedDate: LocalDate
        var resolvedTime: LocalTime
        var rolledForward = false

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

        var epochMs = LocalDateTime(resolvedDate, resolvedTime)
            .toInstant(config.utcOffset)
            .toEpochMilliseconds()

        // Never hand back a past explicit time on the named day: roll to the next occurrence (QA-03).
        if (hasExplicitTime && epochMs <= nowMs && resolvedDate <= today) {
            if (impliedTonight && !forceNextDayForMidnight && resolvedTime.hour == TONIGHT_DEFAULT_HOUR && resolvedTime.minute == 0) {
                // "tonight" said after 21:00: keep it tonight, date-only (23:59) while that is still ahead.
                val endOfDay = LocalDateTime(today, LocalTime(config.dateOnlyHour, config.dateOnlyMinute))
                    .toInstant(config.utcOffset).toEpochMilliseconds()
                if (endOfDay > nowMs) {
                    resolvedTime = LocalTime(config.dateOnlyHour, config.dateOnlyMinute)
                    hasExplicitTime = false
                    epochMs = endOfDay
                }
            }
            if (epochMs <= nowMs) {
                // "this friday 9am" said on Friday at noon -> next Friday, not Saturday.
                resolvedDate = resolvedDate.plus(DatePeriod(days = if (thisWeekdayToday) 7 else 1))
                epochMs = LocalDateTime(resolvedDate, resolvedTime).toInstant(config.utcOffset).toEpochMilliseconds()
                rolledForward = true
            }
        }

        val matchedText = spans.sortedBy { it.first }
            .joinToString(" ") { text.substring(it.first, (it.last + 1).coerceAtMost(text.length)).trim() }
            .trim()

        return ParsedDateResult(
            epochMs = epochMs,
            matchedSpans = spans,
            matchedText = matchedText,
            hasExplicitTime = hasExplicitTime,
            rolledForward = rolledForward,
        )
    }

    /**
     * Strips matched date/time phrases to yield a clean task title.
     * Notes (`note:` / `idea:` prefix) are returned untouched with no date: a date inside a note is content.
     */
    fun parseAndStrip(text: String, nowMs: Long): Pair<String, ParsedDateResult?> {
        if (isNoteText(text)) return text.trim() to null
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

    /** Notes keep their date phrases as text and never get a due date (QA-04). */
    fun isNoteText(text: String): Boolean {
        val l = text.trimStart().lowercase()
        return l.startsWith("note:") || l.startsWith("idea:")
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

    /** Third value: true for "tonight" (evening hint + 21:00 default when no time is given). */
    private fun parseRelativeDay(lower: String, today: LocalDate, lateNight: Boolean): Triple<LocalDate, IntRange, Boolean>? {
        // Before the late-night cutoff, Hinglish "kal"/"parso" count from the day that is about to start.
        val hinglishShift = if (lateNight) 1 else 0
        DAY_AFTER_TOMORROW_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 2)), it.range, false) }
        PARSO_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 2 - hinglishShift)), it.range, false) }
        TOMORROW_RE.find(lower)?.let {
            val shift = if (it.value == "tomorrow" || it.value == "tmrw" || it.value == "tmr") 0 else hinglishShift
            return Triple(today.plus(DatePeriod(days = 1 - shift)), it.range, false)
        }
        TONIGHT_RE.find(lower)?.let { return Triple(today, it.range, true) }
        TODAY_RE.find(lower)?.let { return Triple(today, it.range, false) }
        NEXT_WEEK_RE.find(lower)?.let { return Triple(today.plus(DatePeriod(days = 7)), it.range, false) }
        return null
    }

    private enum class PeriodHint { AM, PM }

    private fun periodHint(lower: String, tonight: Boolean): PeriodHint? = when {
        tonight || PM_HINT_RE.containsMatchIn(lower) -> PeriodHint.PM
        AM_HINT_RE.containsMatchIn(lower) -> PeriodHint.AM
        else -> null
    }

    private fun parseWeekday(lower: String, today: LocalDate): Pair<LocalDate, IntRange>? {
        TELUGU_WEEKDAY_RE.find(lower)?.let { m ->
            val dow = teluguDayOfWeek(m.value) ?: return@let
            return comingWeekday(today, dow) to m.range
        }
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
        if (delta == 0 && config.sameWeekdayNextWeek && prefix != "this") {
            delta = 7
        }
        if (prefix == "next" && !config.nextWeekdayIsComing && delta < 7) {
            delta += 7
        }
        return today.plus(DatePeriod(days = delta)) to m.range
    }

    private fun comingWeekday(today: LocalDate, targetDow: DayOfWeek): LocalDate {
        var delta = (targetDow.ordinal - today.dayOfWeek.ordinal + 7) % 7
        if (delta == 0 && config.sameWeekdayNextWeek) delta = 7
        return today.plus(DatePeriod(days = delta))
    }

    private fun teluguDayOfWeek(token: String): DayOfWeek? = when {
        token.contains("soma") || token.contains("సోమ") -> DayOfWeek.MONDAY
        token.contains("mangala") || token.contains("మంగళ") -> DayOfWeek.TUESDAY
        token.contains("budha") || token.contains("budh") || token.contains("బుధ") -> DayOfWeek.WEDNESDAY
        token.contains("guru") || token.contains("గురు") || token.contains("lakshmi") -> DayOfWeek.THURSDAY
        token.contains("sukra") || token.contains("shukra") || token.contains("sukhra") || token.contains("శుక్ర") -> DayOfWeek.FRIDAY
        token.contains("shani") || token.contains("sani") || token.contains("శని") -> DayOfWeek.SATURDAY
        token.contains("aadi") || token.contains("adi") || token.contains("ఆది") -> DayOfWeek.SUNDAY
        else -> null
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

    private fun parseTime(lower: String, allowBareAt: Boolean): TimeMatch? {
        // "raat 12" / "raat 12 baje" -> 00:00 next day
        RAAT_12_RE.find(lower)?.let { return TimeMatch(LocalTime(0, 0), it.range, true, false) }
        MIDNIGHT_RE.find(lower)?.let { return TimeMatch(LocalTime(0, 0), it.range, true, false) }
        NOON_RE.find(lower)?.let { return TimeMatch(LocalTime(12, 0), it.range, false, false) }

        // Hinglish "<period>? <H>(:<MM>)? baje"
        BAJE_RE.find(lower)?.let { m ->
            val period = m.groupValues[1].trim()
            val rawHour = m.groupValues[2].toIntOrNull() ?: return@let
            val minute = m.groupValues[3].toIntOrNull() ?: 0
            if (rawHour !in 1..12 || minute !in 0..59) return@let
            val hour24 = when (period) {
                "subah", "savere" -> if (rawHour == 12) 0 else rawHour
                "dopahar", "shaam", "sham", "raat" -> if (rawHour == 12) 12 else rawHour + 12
                else -> when {
                    rawHour == 12 -> 12
                    rawHour in config.ambiguousHourPmRange -> rawHour + 12
                    else -> rawHour
                }
            }
            return TimeMatch(LocalTime(hour24, minute), m.range, false, ambiguousHour = period.isEmpty() && rawHour != 12)
        }

        // Telugu "<H>(:<MM>)? gantalaki / గంటలకు", "5:30 ki" (bare "N ki" only with a day or part-of-day in the text).
        TELUGU_TIME_RE.findAll(lower).firstOrNull { it.groupValues[2].isNotEmpty() || it.groupValues[3] != "ki" || allowBareAt }?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            if (rawHour !in 0..23 || minute !in 0..59) return@let
            if (rawHour > 12 || rawHour == 0) return TimeMatch(LocalTime(rawHour, minute), m.range, false, false)
            val hour24 = when {
                rawHour == 12 -> 12
                rawHour in config.ambiguousHourPmRange -> rawHour + 12
                else -> rawHour
            }
            return TimeMatch(LocalTime(hour24, minute), m.range, false, ambiguousHour = rawHour != 12)
        }

        // 12-hour with am/pm ("at 6pm", "6:30 pm", "10am")
        AMPM_TIME_RE.find(lower)?.let { m ->
            val rawHour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3]
            if (rawHour !in 1..12 || minute !in 0..59) return@let
            val hour24 = when {
                ampm == "am" && rawHour == 12 -> 0
                ampm == "am" -> rawHour
                ampm == "pm" && rawHour == 12 -> 12
                else -> rawHour + 12
            }
            return TimeMatch(LocalTime(hour24, minute), m.range, false, false)
        }

        // 24-hour ("18:00", "09:30")
        H24_TIME_RE.find(lower)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return@let
            val minute = m.groupValues[2].toIntOrNull() ?: return@let
            if (hour !in 0..23 || minute !in 0..59) return@let
            // Overnight round: "saayantram 5:30" / "evening 5:30" -> 17:30 (an hour 1..11 follows a period hint).
            return TimeMatch(LocalTime(hour, minute), m.range, false, ambiguousHour = hour in 1..11)
        }

        if (allowBareAt) {
            H24_DOT_TIME_RE.find(lower)?.let { m ->
                val hour = m.groupValues[1].toIntOrNull() ?: return@let
                val minute = m.groupValues[2].toIntOrNull() ?: return@let
                if (hour !in 0..23 || minute !in 0..59) return@let
                return TimeMatch(LocalTime(hour, minute), m.range, false, ambiguousHour = hour in 1..11)
            }
        }

        // Bare "at N" / "at N:MM" ("tonight at 8", "tomorrow at 11"): only with a day or part-of-day in the text.
        if (allowBareAt) {
            AT_BARE_HOUR_RE.findAll(lower).firstOrNull { !BARE_AT_SUFFIX_RE.containsMatchIn(lower.substring(it.range.last + 1)) }?.let { m ->
                val rawHour = m.groupValues[1].toIntOrNull() ?: return@let
                if (rawHour !in 1..12) return@let
                val hour24 = when {
                    rawHour == 12 -> 12
                    rawHour in config.ambiguousHourPmRange -> rawHour + 12
                    else -> rawHour
                }
                return TimeMatch(LocalTime(hour24, 0), m.range, false, ambiguousHour = rawHour != 12)
            }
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
            return TimeMatch(t, m.range, false, false)
        }
        TELUGU_PERIOD_RE.find(lower)?.let { m ->
            val v = m.value
            val t = when {
                AM_HINT_RE.containsMatchIn(v) -> LocalTime(9, 0)
                v.contains("madhya") || v.contains("మధ్యా") -> LocalTime(14, 0)
                v.contains("saay") || v.contains("saya") || v.contains("సాయం") -> LocalTime(18, 0)
                else -> LocalTime(21, 0)
            }
            return TimeMatch(t, m.range, false, false)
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
        const val TONIGHT_DEFAULT_HOUR = 21

        val YESTERDAY_RE = Regex("""\b(yesterday|kal\s+raat\s+ko\s+(?:kiya|gaya|hua)|ninna|monna)\b|${TE}(నిన్న|మొన్న)""")
        val KAL_RE = Regex("""\bkal\b""")

        /** Hindi/Hinglish past-tense markers. Future forms ("karna", "hai", "dena", "jaana") are not here. */
        val PAST_TENSE_RE = Regex(
            """\b(kiya|kia|kiye|kari\s+thi|tha|thi|thhe|gaya|gayi|gaye|gya|gyi|hua|hui|hue|huye|liya|liye|diya|diye|aaya|aya|aayi|ayi|mila|mili|dekha|dekhi|khaya|khayi|bola|boli|suna|kya\s+hua)\b""",
        )
        val PM_HINT_RE = Regex(
            """\b(evening|night|raat|shaam|sham|afternoon|dopahar|saayantram|sayantram|saayanthram|sayanthram|raatri|ratri|rathri|madhyaanam|madhyanam|madhyahnam|madhyaahnam)\b|${TE}(సాయంత్రం|రాత్రి|మధ్యాహ్నం)""",
        )
        val AM_HINT_RE = Regex("""\b(morning|subah|savere|poddunna|podduna|poddhunna|udayam|udhayam|tellavarujamuna)\b|${TE}(ఉదయం|పొద్దున్న|పొద్దున)""")
        val AT_BARE_HOUR_RE = Regex("""\bat\s+(\d{1,2})\b(?![:/.\-]\d)""")
        val BARE_AT_SUFFIX_RE = Regex(
            """^\s*(?:%|st\b|nd\b|rd\b|th\b|am\b|pm\b|baje|people|persons?|places?|km|kg|rs\b|inr|rupees?|percent|times?|items?|pages?|mins?|minutes?|hrs?|hours?|days?)""",
        )
        private val AMBIGUOUS_PHRASE_RE = Regex("""\b(sometime|maybe|perhaps|whenever|eventually|kal\s+ya\s+parso|aaj\s+ya\s+kal|not\s+sure|repu\s+leda\s+ellundi|eppudaina|eppudo)\b|${TE}(రేపు\s*లేదా|ఎప్పుడైనా)""")
        val HALF_HOUR_RE = Regex("""\bin\s+(?:a\s+)?half\s+(?:an\s+)?hour\b""")
        val AN_HOUR_RE = Regex("""\bin\s+an\s+hour\b""")
        val REL_NUM_RE = Regex("""\bin\s+(\d+)\s+(secs?|seconds?|mins?|minutes?|hrs?|hours?|days?|weeks?)\b""")
        val DAY_AFTER_TOMORROW_RE = Regex("""\bday\s+after\s+tomorrow\b""")
        val PARSO_RE = Regex("""\b(?:parso[n]?|ellundi|elundi)\b|${TE}ఎల్లుండి""")
        val TOMORROW_RE = Regex("""\b(tomorrow|tmrw|tmr|kal|repu|reppu)\b|${TE}రేపు""")
        val TONIGHT_RE = Regex("""\btonight\b|\bee\s+raatri\b|${TE}ఈ\s*రాత్రి""")
        val TODAY_RE = Regex("""\b(today|aaj|ee\s*roju|ivala|ivvala|ivaala|ivaala)\b|${TE}(ఈ\s*రోజు|ఇవాళ|ఇవ్వాళ|ఈవేళ)""")
        val NEXT_WEEK_RE = Regex("""\b(?:next\s+week|vachhe\s+vaaram|vache\s+vaaram|vacche\s+vaaram|vachhe\s+varam|vache\s+varam|vacche\s+varam)\b|${TE}వచ్చే\s*వారం""")
        val WEEKDAY_RE = Regex("""\b(?:(this|next|coming)\s+)?(monday|mon|tuesday|tues|tue|wednesday|wed|thursday|thurs|thur|thu|friday|fri|saturday|sat|sunday|sun)\b""")
        private val AMBIGUOUS_WEEKDAY_TOKENS = setOf("sat", "sun")

        /** Units/time markers after `a-b` that mean a range or count, not a d-m date ("10-11 am", "3-4 times"). */
        private val RANGE_SUFFIX_RE = Regex(
            """^\s*(?:am|pm|a\.m|p\.m|baje|bje|times?|x\b|reps?|sets?|mins?|minutes?|hrs?|hours?|h\b|days?|weeks?|months?|km|kg|people|pages?)""",
        )

        /** Lowercases and maps Telugu (U+0C66..) and Devanagari (U+0966..) digits to ASCII, one char for one char. */
        private fun lowercasePreservingLength(text: String): String =
            buildString(text.length) {
                for (c in text) {
                    append(
                        when (c) {
                            in '\u0C66'..'\u0C6F' -> '0' + (c - '\u0C66')
                            in '\u0966'..'\u096F' -> '0' + (c - '\u0966')
                            else -> c.lowercaseChar()
                        },
                    )
                }
            }

        private fun isPlausibleNumericDate(lower: String, m: MatchResult): Boolean {
            val hasYear = m.groupValues[3].isNotEmpty()
            if (!hasYear && m.value == "24/7") return false // "24/7 support" is not 24 July
            val usesDash = m.value.contains('-')
            if (usesDash && !hasYear && RANGE_SUFFIX_RE.containsMatchIn(lower.substring(m.range.last + 1))) return false
            // Audit 2026-12-26: "1/2 kg", "3/4 cup" are quantities, not dates.
            if (!hasYear && QUANTITY_SUFFIX_RE.containsMatchIn(lower.substring(m.range.last + 1))) return false
            return true
        }

        private val QUANTITY_SUFFIX_RE = Regex(
            """^\s*(?:kg|kgs|kilos?|g\b|gm|gms|grams?|l\b|ltr|litres?|liters?|ml|cups?|tsp|tbsp|spoons?|dozen|pcs|pieces?|packets?|plates?|kilo)""",
        )
        val NUMERIC_DATE_RE = Regex("""\b(\d{1,2})[/-](\d{1,2})(?:[/-](\d{2,4}))?\b""")
        val DAY_MONTH_RE = Regex("""\b(\d{1,2})(?:st|nd|rd|th)?\s+(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\b""")
        val MONTH_DAY_RE = Regex("""\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\s+(\d{1,2})(?:st|nd|rd|th)?\b""")
        val RAAT_12_RE = Regex("""\braat\s+12(?::00)?(?:\s*baje)?\b""")
        val MIDNIGHT_RE = Regex("""\b(?:at\s+)?midnight\b""")
        val NOON_RE = Regex("""\b(?:at\s+)?noon\b""")
        // Audit 2026-12-26 (HIGH): "5.30pm" / "17.30" / "5.30 baje" are times; the hour never starts after a digit or '.'/':'.
        val BAJE_RE = Regex("""(?<![\d.:])\b(?:(subah|savere|dopahar|shaam|sham|raat)\s+)?(\d{1,2})(?:[:.](\d{2}))?\s*baje\b""")
        val AMPM_TIME_RE = Regex("""(?<![\d.:])\b(?:at\s+)?(\d{1,2})(?:[:.](\d{2}))?\s*(am|pm)\b""")
        val H24_TIME_RE = Regex("""(?<![\d.:])\b(?:at\s+)?(\d{1,2}):(\d{2})\b(?![.:]\d)""")
        /** "17.30" / "5.30": a dot time only with a day or part-of-day in the text (never "rs 2.50"). */
        val H24_DOT_TIME_RE = Regex("""(?<![\d.:])\b(?:at\s+)?(\d{1,2})\.(\d{2})\b(?![.:]\d)""")
        val NAMED_PERIOD_RE = Regex("""\b(morning|afternoon|evening|night)\b""")

        /** "No Telugu letter right before": `\b` is unreliable around Telugu vowel signs (combining marks). */
        const val TE = "(?<![\\u0C00-\\u0C7F])"
        val TELUGU_PERIOD_RE = Regex(
            """\b(poddunna|podduna|poddhunna|udayam|udhayam|madhyaanam|madhyanam|madhyahnam|madhyaahnam|saayantram|sayantram|saayanthram|sayanthram|raatri|ratri|rathri)\b|${TE}(ఉదయం|పొద్దున్న|పొద్దున|మధ్యాహ్నం|సాయంత్రం|రాత్రి)""",
        )
        val TELUGU_TIME_RE = Regex(
            """(?<![\d.:])\b(\d{1,2})(?:[:.](\d{2}))?\s*(gantalaki|gantalaku|gantaki|gantaku|gantala\s*ki|ganta\s*ki|గంటలకు|గంటకు|గంటల\s*కి|కి|ki\b)""",
        )
        val TELUGU_WEEKDAY_RE = Regex(
            """\b(?:(?:vachhe|vache|vacche|ee)\s+)?(soma|mangala|budha|budh|guru|lakshmi|sukra|shukra|sukhra|shani|sani|aadi|adi)\s*va+ra(?:m|mu)?\b|${TE}(?:వచ్చే\s*|ఈ\s*)?(సోమ|మంగళ|బుధ|గురు|శుక్ర|శని|ఆది)\s*వారం""",
        )
        val TRAILING_PREP_RE = Regex("""\s+\b(at|on|by)\b\s*$""", RegexOption.IGNORE_CASE)
        val MULTI_SPACE_RE = Regex("""\s+""")
    }
}
