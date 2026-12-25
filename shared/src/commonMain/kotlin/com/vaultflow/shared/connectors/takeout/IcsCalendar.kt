package com.vaultflow.shared.connectors.takeout

import com.vaultflow.shared.model.IstTime
import kotlin.time.Instant
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.TimeZoneContext
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/** One concrete (expanded) calendar occurrence, UTC epoch ms. [uid] is the VEVENT UID (never stored as-is). */
data class IcsOccurrence(val uid: String, val title: String, val startMs: Long, val endMs: Long)

data class IcsResult(
    val occurrences: List<IcsOccurrence>,
    val events: Int = 0,
    val skippedAllDay: Int = 0,
    val skippedCancelled: Int = 0,
    val skippedFree: Int = 0,
    val unsupportedRules: Int = 0,
    val unknownTimeZones: Int = 0,
    val invalid: Int = 0,
)

/**
 * Minimal RFC 5545 reader for Google Takeout `.ics` files (pure Kotlin, deterministic):
 * - VEVENT only (VALARM / VTODO / VTIMEZONE bodies ignored; TZIDs resolve through the IANA database);
 * - DTSTART / DTEND / DURATION, UTC (`Z`), `TZID=` and floating (= IST) times; all-day and > 24 h events skipped
 *   (they must not block a whole planner day), as are STATUS:CANCELLED and TRANSP:TRANSPARENT ("free");
 * - RRULE subset: FREQ=DAILY|WEEKLY|MONTHLY|YEARLY, INTERVAL, COUNT, UNTIL, BYDAY (with ordinals for
 *   MONTHLY/YEARLY), BYMONTHDAY, BYMONTH; any other BY* part (or FREQ) â†’ only DTSTART is used and the rule is
 *   counted in [IcsResult.unsupportedRules];
 * - EXDATE (comma lists, own TZID) and RECURRENCE-ID overrides (the moved/cancelled instance replaces the
 *   original one).
 * Recurrences are expanded in the event's own zone (so DST abroad is right) and then filtered to [fromMs, toMs).
 */
object IcsCalendar {
    const val MAX_DURATION_MS = 86_400_000L
    private const val MAX_PERIODS = 200_000
    private const val MAX_OCCURRENCES_PER_EVENT = 2_000

    private class RawEvent(val props: List<ContentLine>) {
        fun first(name: String): ContentLine? = props.firstOrNull { it.name == name }
        fun all(name: String): List<ContentLine> = props.filter { it.name == name }
    }

    private data class Dt(val date: LocalDate, val time: LocalTime?, val zone: TimeZone, val knownZone: Boolean) {
        val isDate: Boolean get() = time == null
        fun toMs(): Long = localMs(LocalDateTime(date, time ?: LocalTime(0, 0)), zone)
    }

    fun expand(text: String, fromMs: Long, toMs: Long): IcsResult {
        val events = readEvents(text)
        var allDay = 0; var cancelled = 0; var free = 0; var unsupported = 0; var unknownTz = 0; var invalid = 0
        val out = ArrayList<IcsOccurrence>()
        // RECURRENCE-ID overrides per UID: the original instance start (ms) they replace.
        val overridden = HashMap<String, MutableSet<Long>>()
        for (e in events) {
            val uid = e.first("UID")?.value?.trim().orEmpty()
            val rid = e.first("RECURRENCE-ID") ?: continue
            parseDt(rid)?.let { overridden.getOrPut(uid) { HashSet() } += it.toMs() }
        }
        for (e in events) {
            val uid = e.first("UID")?.value?.trim().orEmpty().ifEmpty { "nouid" }
            if (e.first("STATUS")?.value?.trim().equals("CANCELLED", ignoreCase = true)) { cancelled++; continue }
            if (e.first("TRANSP")?.value?.trim().equals("TRANSPARENT", ignoreCase = true)) { free++; continue }
            val start = e.first("DTSTART")?.let(::parseDt)
            if (start == null) { invalid++; continue }
            if (!start.knownZone) unknownTz++
            if (start.isDate) { allDay++; continue }
            val startMs = start.toMs()
            val endMs = e.first("DTEND")?.let(::parseDt)?.takeIf { !it.isDate }?.toMs()
                ?: e.first("DURATION")?.value?.let { d -> parseDurationMs(d)?.let { startMs + it } }
            if (endMs == null || endMs <= startMs) { invalid++; continue }
            val durationMs = endMs - startMs
            if (durationMs > MAX_DURATION_MS) { allDay++; continue }
            val title = ContentLines.clean(ContentLines.unescapeText(e.first("SUMMARY")?.value.orEmpty()), 200).ifEmpty { "Busy" }
            val rrule = e.first("RRULE")?.value
            val starts: List<Long> = if (rrule == null || e.first("RECURRENCE-ID") != null) {
                listOf(startMs)
            } else {
                val rule = Rule.parse(rrule)
                if (rule == null) { unsupported++; listOf(startMs) } else {
                    val ex = exdates(e, start.zone)
                    val skip = overridden[uid].orEmpty()
                    expandRule(start, rule, toMs).filter { ms ->
                        ms !in ex.instants && ms !in skip &&
                            Instant.fromEpochMilliseconds(ms).toLocalDateTime(start.zone).date !in ex.dates
                    }
                }
            }
            for (s in starts) {
                val en = s + durationMs
                if (en > fromMs && s < toMs) out += IcsOccurrence(uid, title, s, en)
            }
        }
        return IcsResult(
            occurrences = out.sortedWith(compareBy<IcsOccurrence> { it.startMs }.thenBy { it.uid }),
            events = events.size, skippedAllDay = allDay, skippedCancelled = cancelled, skippedFree = free,
            unsupportedRules = unsupported, unknownTimeZones = unknownTz, invalid = invalid,
        )
    }

    private fun readEvents(text: String): List<RawEvent> {
        val out = ArrayList<RawEvent>()
        var cur: MutableList<ContentLine>? = null
        var nested = 0
        for (line in ContentLines.unfold(text)) {
            val p = ContentLines.parse(line) ?: continue
            when {
                p.name == "BEGIN" && p.value.trim().equals("VEVENT", ignoreCase = true) && cur == null -> { cur = ArrayList(); nested = 0 }
                p.name == "BEGIN" && cur != null -> nested++
                p.name == "END" && cur != null && nested > 0 -> nested--
                p.name == "END" && cur != null && p.value.trim().equals("VEVENT", ignoreCase = true) -> { out += RawEvent(cur); cur = null }
                cur != null && nested == 0 -> cur += p
            }
        }
        return out
    }

    private class ExDates(val instants: Set<Long>, val dates: Set<LocalDate>)

    private fun exdates(e: RawEvent, defaultZone: TimeZone): ExDates {
        val instants = HashSet<Long>()
        val dates = HashSet<LocalDate>()
        for (line in e.all("EXDATE")) {
            for (v in line.value.split(',')) {
                val dt = parseDtValue(v.trim(), line.param("TZID"), line.param("VALUE"), defaultZone) ?: continue
                if (dt.isDate) dates += dt.date else instants += dt.toMs()
            }
        }
        return ExDates(instants, dates)
    }

    private fun parseDt(line: ContentLine): Dt? = parseDtValue(line.value.trim(), line.param("TZID"), line.param("VALUE"), null)

    private fun parseDtValue(v: String, tzid: String?, valueType: String?, defaultZone: TimeZone?): Dt? {
        val digits = v.filter { it.isDigit() }
        if (digits.length < 8) return null
        val date = runCatching { LocalDate(digits.substring(0, 4).toInt(), digits.substring(4, 6).toInt(), digits.substring(6, 8).toInt()) }.getOrNull()
            ?: return null
        val isDate = valueType.equals("DATE", ignoreCase = true) || !v.contains('T')
        if (isDate) return Dt(date, null, defaultZone ?: IstTime.ZONE, true)
        if (digits.length < 12) return null
        val time = runCatching {
            LocalTime(digits.substring(8, 10).toInt(), digits.substring(10, 12).toInt(), if (digits.length >= 14) digits.substring(12, 14).toInt() else 0)
        }.getOrNull() ?: return null
        if (v.endsWith("Z") || v.endsWith("z")) return Dt(date, time, TimeZone.UTC, true)
        if (tzid.isNullOrBlank()) return Dt(date, time, defaultZone ?: IstTime.ZONE, true) // floating = owner's local time
        val zone = resolveZone(tzid)
        return Dt(date, time, zone ?: IstTime.ZONE, zone != null)
    }

    /** IANA id, or a prefixed id such as `/mozilla.org/20070129_1/Europe/London` (longest valid suffix). */
    internal fun resolveZone(tzid: String): TimeZone? {
        val parts = tzid.trim().trim('/').split('/')
        for (i in parts.indices) {
            val candidate = parts.drop(i).joinToString("/")
            if (candidate.isBlank()) continue
            runCatching { TimeZoneContext.System.getOrNull(candidate) }.getOrNull()?.let { return it }
        }
        return null
    }

    /** `P1W`, `PT1H30M`, `P1DT2H`, `-` sign rejected. */
    internal fun parseDurationMs(v: String): Long? {
        val m = Regex("""^\+?P(?:(\d+)W)?(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$""").matchEntire(v.trim().uppercase()) ?: return null
        fun g(i: Int) = m.groupValues[i].toLongOrNull() ?: 0L
        val ms = (((g(1) * 7 + g(2)) * 24 + g(3)) * 60 + g(4)) * 60_000L + g(5) * 1000L
        return ms.takeIf { it > 0 }
    }

    // ---------------------------------------------------------------- RRULE subset

    internal data class ByDay(val ordinal: Int?, val day: DayOfWeek)

    internal data class Rule(
        val freq: String,
        val interval: Int,
        val count: Int?,
        val until: String?,
        val byDay: List<ByDay>,
        val byMonthDay: List<Int>,
        val byMonth: List<Int>,
    ) {
        companion object {
            private val SUPPORTED_FREQ = setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")
            private val SUPPORTED_KEYS = setOf("FREQ", "INTERVAL", "COUNT", "UNTIL", "BYDAY", "BYMONTHDAY", "BYMONTH", "WKST")
            private val DAYS = mapOf(
                "MO" to DayOfWeek.MONDAY, "TU" to DayOfWeek.TUESDAY, "WE" to DayOfWeek.WEDNESDAY, "TH" to DayOfWeek.THURSDAY,
                "FR" to DayOfWeek.FRIDAY, "SA" to DayOfWeek.SATURDAY, "SU" to DayOfWeek.SUNDAY,
            )

            fun parse(raw: String): Rule? {
                val parts = raw.split(';').mapNotNull { seg ->
                    val i = seg.indexOf('=')
                    if (i <= 0) null else seg.substring(0, i).trim().uppercase() to seg.substring(i + 1).trim()
                }.toMap()
                val freq = parts["FREQ"]?.uppercase() ?: return null
                if (freq !in SUPPORTED_FREQ || parts.keys.any { it !in SUPPORTED_KEYS }) return null
                val interval = parts["INTERVAL"]?.let { it.toIntOrNull() ?: return null } ?: 1
                if (interval !in 1..1000) return null
                val count = parts["COUNT"]?.let { it.toIntOrNull()?.takeIf { c -> c > 0 } ?: return null }
                val byDay = parts["BYDAY"]?.split(',')?.map { tok ->
                    val t = tok.trim().uppercase()
                    val day = DAYS[t.takeLast(2)] ?: return null
                    val ord = t.dropLast(2).takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: return null }
                    if (ord != null && (ord == 0 || ord !in -53..53)) return null
                    ByDay(ord, day)
                }.orEmpty()
                if (byDay.any { it.ordinal != null } && freq != "MONTHLY" && freq != "YEARLY") return null
                val byMonthDay = parts["BYMONTHDAY"]?.split(',')?.map { d ->
                    d.trim().toIntOrNull()?.takeIf { it != 0 && it in -31..31 } ?: return null
                }.orEmpty()
                val byMonth = parts["BYMONTH"]?.split(',')?.map { m -> m.trim().toIntOrNull()?.takeIf { it in 1..12 } ?: return null }.orEmpty()
                if (freq == "YEARLY" && byDay.isNotEmpty() && byMonth.isEmpty()) return null // "Nth weekday of the year": not in the subset
                return Rule(freq, interval, count, parts["UNTIL"], byDay, byMonthDay, byMonth)
            }
        }
    }

    /** Occurrence starts (UTC ms) from DTSTART up to [toMs] (COUNT counts from DTSTART, not from the window). */
    private fun expandRule(start: Dt, rule: Rule, toMs: Long): List<Long> {
        val time = start.time ?: LocalTime(0, 0)
        val until = rule.until?.let { parseDtValue(it, null, null, start.zone) }
        val untilMs = until?.let { if (it.isDate) localMs(LocalDateTime(it.date, LocalTime(23, 59, 59)), start.zone) else it.toMs() }
        val startMs = start.toMs()
        val out = ArrayList<Long>()
        var emitted = 0
        var period = 0
        while (period < MAX_PERIODS) {
            val candidates = candidates(start.date, rule, period)
            if (candidates == null) break
            var beyond = false
            for (d in candidates) {
                if (d < start.date) continue
                val ms = localMs(LocalDateTime(d, time), start.zone)
                if (ms < startMs) continue
                if (untilMs != null && ms > untilMs) { beyond = true; break }
                if (ms >= toMs) { beyond = true; break }
                emitted++
                out += ms
                if (rule.count != null && emitted >= rule.count) { beyond = true; break }
                if (out.size >= MAX_OCCURRENCES_PER_EVENT) out.removeAt(0) // keep the most recent ones (window is at the end)
            }
            if (beyond) break
            period++
        }
        return out
    }

    /** Candidate dates of period number [k] (sorted), or null when the period start can no longer be built. */
    private fun candidates(start: LocalDate, rule: Rule, k: Int): List<LocalDate>? {
        val step = k.toLong() * rule.interval
        if (step > 400_000) return null
        return when (rule.freq) {
            "DAILY" -> {
                val d = start.plus(DatePeriod(days = step.toInt()))
                listOf(d).filter { matchesLimits(it, rule) }
            }
            "WEEKLY" -> {
                val weekStart = start.plus(DatePeriod(days = -(start.dayOfWeek.isoDayNumber - 1) + (step * 7).toInt()))
                val days = rule.byDay.map { it.day }.ifEmpty { listOf(start.dayOfWeek) }
                days.distinct().map { weekStart.plus(DatePeriod(days = it.isoDayNumber - 1)) }.sorted().filter { rule.byMonth.isEmpty() || it.month.number in rule.byMonth }
            }
            "MONTHLY" -> {
                val first = LocalDate(start.year, start.month.number, 1).plus(DatePeriod(months = step.toInt()))
                if (rule.byMonth.isNotEmpty() && first.month.number !in rule.byMonth) emptyList() else monthDays(first, start, rule)
            }
            "YEARLY" -> {
                val year = start.year + step.toInt()
                if (year > 9999) return null
                val months = rule.byMonth.ifEmpty { listOf(start.month.number) }
                months.sorted().flatMap { m ->
                    val first = LocalDate(year, m, 1)
                    if (rule.byDay.isEmpty() && rule.byMonthDay.isEmpty()) listOfNotNull(dateOrNull(year, m, start.day)) else monthDays(first, start, rule)
                }
            }
            else -> null
        }
    }

    private fun monthDays(first: LocalDate, start: LocalDate, rule: Rule): List<LocalDate> {
        val y = first.year
        val m = first.month.number
        val len = (28..31).last { dateOrNull(y, m, it) != null }
        val out = mutableSetOf<LocalDate>()
        if (rule.byMonthDay.isNotEmpty()) {
            for (md in rule.byMonthDay) {
                val d = if (md > 0) md else len + md + 1
                dateOrNull(y, m, d)?.let { out += it }
            }
        }
        if (rule.byDay.isNotEmpty()) {
            val all = (1..len).map { LocalDate(y, m, it) }
            for (bd in rule.byDay) {
                val matching = all.filter { it.dayOfWeek == bd.day }
                when {
                    bd.ordinal == null -> out += matching
                    bd.ordinal > 0 -> matching.getOrNull(bd.ordinal - 1)?.let { out += it }
                    else -> matching.getOrNull(matching.size + bd.ordinal)?.let { out += it }
                }
            }
            if (rule.byMonthDay.isNotEmpty()) {
                // Both given: RFC semantics = intersection.
                val md = rule.byMonthDay.map { if (it > 0) it else len + it + 1 }.toSet()
                return out.filter { it.day in md && rule.byDay.any { b -> b.day == it.dayOfWeek } }.sorted()
            }
        }
        if (rule.byMonthDay.isEmpty() && rule.byDay.isEmpty()) dateOrNull(y, m, start.day)?.let { out += it }
        return out.sorted()
    }

    private fun matchesLimits(d: LocalDate, rule: Rule): Boolean =
        (rule.byDay.isEmpty() || rule.byDay.any { it.day == d.dayOfWeek }) &&
            (rule.byMonth.isEmpty() || d.month.number in rule.byMonth) &&
            (rule.byMonthDay.isEmpty() || d.day in rule.byMonthDay)

    private fun dateOrNull(y: Int, m: Int, d: Int): LocalDate? = runCatching { LocalDate(y, m, d) }.getOrNull()

    /** Local wall time in [zone] â†’ UTC ms via offsets (two passes; a DST gap resolves to the later offset). */
    internal fun localMs(ldt: LocalDateTime, zone: TimeZone): Long {
        val off1 = zone.offsetAt(ldt.toInstant(UtcOffset.ZERO))
        val c1 = ldt.toInstant(off1)
        val off2 = zone.offsetAt(c1)
        return (if (off2 == off1) c1 else ldt.toInstant(off2)).toEpochMilliseconds()
    }
}
