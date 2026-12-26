package com.vaultflow.shared.sleep

/**
 * Sleep from phone inactivity (digital-wellbeing style, docs/plans/sleep-inactivity.md). Pure and deterministic:
 * no clock, no I/O, no LLM. Inputs are screen on/off moments only (never apps, titles or content).
 *
 * Times are UTC epoch ms; "IST" windows use the fixed Asia/Kolkata offset (UTC+05:30, no DST).
 */

/** One raw screen moment from the platform (Android UsageEvents). No package, no content. */
data class ScreenEvent(val at: Long, val kind: Kind) {
    enum class Kind { ON, OFF, UNLOCK }
}

/** A screen-on stretch [onAt, offAt) in UTC ms; [unlocked] = the owner unlocked the phone during it. */
data class ScreenInterval(val onAt: Long, val offAt: Long, val unlocked: Boolean) {
    val lengthMs: Long get() = offAt - onAt
}

/** A sleep session written by a sleep app / watch into Health Connect (start / end only). */
data class SleepSession(val start: Long, val end: Long)

/** Where a night's numbers came from. [code] is what the read model stores. */
enum class SleepSource(val code: String) {
    SCREEN("screen"),
    HEALTH_CONNECT("health_connect"),
    MANUAL("manual"),
    ;

    companion object {
        fun fromCode(code: String): SleepSource = entries.firstOrNull { it.code == code } ?: SCREEN
    }
}

enum class SleepConfidence(val code: String) {
    HIGH("high"), MEDIUM("medium"), LOW("low");

    companion object {
        fun of(score: Double): SleepConfidence = when {
            score >= 0.75 -> HIGH
            score >= 0.5 -> MEDIUM
            else -> LOW
        }

        fun fromCode(code: String): SleepConfidence = entries.firstOrNull { it.code == code } ?: MEDIUM
    }
}

/**
 * One estimated night. [day] = the IST date the night ENDS on ("last night" when [day] is today), as epoch days.
 * [asleepMin] excludes the short wake-ups; [awakeMin] is their total.
 */
data class SleepEstimate(
    val day: Long,
    val bedMs: Long,
    val wakeMs: Long,
    val asleepMin: Int,
    val awakeMin: Int,
    val interruptions: Int,
    val score: Double,
    val source: SleepSource,
) {
    val confidence: SleepConfidence get() = SleepConfidence.of(score)
}

/** Builds screen-on intervals from raw screen moments over [fromMs, toMs]. */
object ScreenTimeline {
    /**
     * Rules: ON opens an interval, OFF closes it, UNLOCK opens one if the ON was missed and marks it unlocked.
     * If the first moment is OFF the screen was on since [fromMs]. A screen still on at [toMs] closes at [toMs].
     * Overlapping / touching intervals are merged. Events outside [fromMs, toMs] are ignored.
     */
    fun intervals(events: List<ScreenEvent>, fromMs: Long, toMs: Long): List<ScreenInterval> {
        val sorted = events.filter { it.at in fromMs..toMs }.sortedWith(compareBy<ScreenEvent> { it.at }.thenBy { it.kind.ordinal })
        val out = mutableListOf<ScreenInterval>()
        var onAt: Long? = null
        var unlocked = false
        var seenAny = false
        for (e in sorted) {
            when (e.kind) {
                ScreenEvent.Kind.ON -> if (onAt == null) { onAt = e.at; unlocked = false }
                ScreenEvent.Kind.UNLOCK -> { if (onAt == null) onAt = e.at; unlocked = true }
                ScreenEvent.Kind.OFF -> {
                    val start = onAt ?: if (!seenAny) fromMs else null
                    if (start != null && e.at >= start) out += ScreenInterval(start, e.at, unlocked)
                    onAt = null
                    unlocked = false
                }
            }
            seenAny = true
        }
        onAt?.let { out += ScreenInterval(it, toMs, unlocked) }
        return merge(out)
    }

    private fun merge(list: List<ScreenInterval>): List<ScreenInterval> {
        val out = mutableListOf<ScreenInterval>()
        for (i in list.sortedBy { it.onAt }) {
            val last = out.lastOrNull()
            if (last != null && i.onAt <= last.offAt) out[out.size - 1] = ScreenInterval(last.onAt, maxOf(last.offAt, i.offAt), last.unlocked || i.unlocked)
            else out += i
        }
        return out
    }
}

object SleepEstimator {
    const val IST_OFFSET_MS = 19_800_000L
    const val DAY_MS = 86_400_000L
    const val MIN_MS = 60_000L
    const val HOUR_MS = 3_600_000L

    /** Screen-on shorter than this inside a sleep block is a wake-up ("checking the time"), not the end of sleep. */
    const val SHORT_WAKE_MS = 10 * MIN_MS

    /** A screen-on this short with no unlock is a notification lighting the screen: merged, not counted. */
    const val GLANCE_MS = MIN_MS

    /** Shortest block that counts as a night. */
    const val MIN_SLEEP_MS = 3 * HOUR_MS

    /** Health Connect sessions closer than this are one night. */
    const val SESSION_JOIN_MS = 60 * MIN_MS

    /** UTC ms of 00:00 IST on [day] (epoch days in IST). */
    fun istDayStartMs(day: Long): Long = day * DAY_MS - IST_OFFSET_MS

    /** IST date (epoch days) of [ms]. */
    fun istDay(ms: Long): Long = (ms + IST_OFFSET_MS).floorDiv(DAY_MS)

    /** IST minute of day 0..1439 of [ms]. */
    fun istMinuteOfDay(ms: Long): Int = ((ms + IST_OFFSET_MS).mod(DAY_MS) / MIN_MS).toInt()

    /** The night window of [day]: [day−1 20:00, day 12:00) IST. */
    fun window(day: Long): LongRange {
        val start = istDayStartMs(day)
        return (start - 4 * HOUR_MS) until (start + 12 * HOUR_MS)
    }

    /**
     * The night that ends on IST [day], or null when there is none yet (still asleep / phone still off, no block of
     * at least 3 h, or no screen data reaching back far enough). Health Connect sessions win when one covers ≥ 3 h.
     *
     * Screen rule: the screen-off gaps between [intervals] (within [fromMs, toMs]) are joined across short wakes
     * (< 10 min screen-on); the joined block with the most overlap with the night window is the night if it lasts
     * ≥ 3 h, has ended (screen came on after it), started after [fromMs] (bedtime is known) and its wake time falls
     * between 23:00 the evening before and 18:00 on [day].
     */
    fun estimate(day: Long, intervals: List<ScreenInterval>, fromMs: Long, toMs: Long, sessions: List<SleepSession> = emptyList()): SleepEstimate? =
        fromSessions(day, sessions, intervals) ?: fromScreen(day, intervals, fromMs, toMs)

    private fun overlap(a0: Long, a1: Long, w: LongRange): Long = (minOf(a1, w.last + 1) - maxOf(a0, w.first)).coerceAtLeast(0L)

    private fun wakeOk(day: Long, wake: Long): Boolean {
        val dayStart = istDayStartMs(day)
        return wake >= dayStart - HOUR_MS && wake <= dayStart + 18 * HOUR_MS
    }

    private fun fromSessions(day: Long, sessions: List<SleepSession>, intervals: List<ScreenInterval>): SleepEstimate? {
        if (sessions.isEmpty()) return null
        val w = window(day)
        val joined = mutableListOf<SleepSession>()
        for (s in sessions.filter { it.end > it.start }.sortedBy { it.start }) {
            val last = joined.lastOrNull()
            if (last != null && s.start - last.end <= SESSION_JOIN_MS) joined[joined.size - 1] = SleepSession(last.start, maxOf(last.end, s.end))
            else joined += s
        }
        val best = joined.filter { overlap(it.start, it.end, w) > 0 && it.end - it.start >= MIN_SLEEP_MS && wakeOk(day, it.end) }
            .maxWithOrNull(compareBy<SleepSession> { overlap(it.start, it.end, w) }.thenBy { it.end - it.start }) ?: return null
        val inside = intervals.filter { it.onAt > best.start && it.offAt < best.end }
        val wakes = inside.filter { it.unlocked || it.lengthMs >= GLANCE_MS }
        val awake = inside.sumOf { it.lengthMs }
        return SleepEstimate(
            day, best.start, best.end, ((best.end - best.start - awake) / MIN_MS).toInt(), (awake / MIN_MS).toInt(), wakes.size,
            0.95, SleepSource.HEALTH_CONNECT,
        )
    }

    private data class Block(val start: Long, val end: Long, val awakeMs: Long, val wakes: Int, val openStart: Boolean, val openEnd: Boolean)

    private fun fromScreen(day: Long, intervals: List<ScreenInterval>, fromMs: Long, toMs: Long): SleepEstimate? {
        if (toMs <= fromMs) return null
        val ons = intervals.filter { it.offAt > fromMs && it.onAt < toMs }.sortedBy { it.onAt }
        // Screen-off gaps between the on-intervals.
        data class Gap(val start: Long, val end: Long)
        val gaps = mutableListOf<Gap>()
        var cursor = fromMs
        for (i in ons) {
            if (i.onAt > cursor) gaps += Gap(cursor, i.onAt)
            cursor = maxOf(cursor, i.offAt)
        }
        if (toMs > cursor) gaps += Gap(cursor, toMs)
        if (gaps.isEmpty()) return null
        // Join gaps across short wakes into blocks.
        val blocks = mutableListOf<Block>()
        var cur: Block? = null
        for (g in gaps) {
            val c = cur
            if (c == null) {
                cur = Block(g.start, g.end, 0L, 0, g.start <= fromMs, g.end >= toMs)
                continue
            }
            val between = ons.filter { it.onAt >= c.end && it.offAt <= g.start }
            val wakeMs = g.start - c.end
            if (wakeMs < SHORT_WAKE_MS) {
                val counted = between.count { it.unlocked || it.lengthMs >= GLANCE_MS }
                cur = c.copy(end = g.end, awakeMs = c.awakeMs + wakeMs, wakes = c.wakes + counted, openEnd = g.end >= toMs)
            } else {
                blocks += c
                cur = Block(g.start, g.end, 0L, 0, false, g.end >= toMs)
            }
        }
        cur?.let { blocks += it }
        val w = window(day)
        val best = blocks.filter { overlap(it.start, it.end, w) > 0 && it.end - it.start >= MIN_SLEEP_MS }
            .maxWithOrNull(compareBy<Block> { overlap(it.start, it.end, w) }.thenBy { it.end - it.start }) ?: return null
        if (best.openEnd || best.openStart) return null // still asleep, or bedtime is before the data starts
        if (!wakeOk(day, best.end)) return null
        val length = best.end - best.start
        val asleep = ((length - best.awakeMs) / MIN_MS).toInt()
        return SleepEstimate(day, best.start, best.end, asleep, (best.awakeMs / MIN_MS).toInt(), best.wakes, score(best), SleepSource.SCREEN)
    }

    /**
     * Confidence 0.1..0.9 for a screen-based night: lower for many wake-ups, a very short or very long block, or a
     * bedtime / wake time far from the usual night (a phone left on a desk all evening looks like that).
     */
    private fun score(b: Block): Double {
        var s = 0.85
        val length = b.end - b.start
        s -= 0.05 * (b.wakes - 2).coerceIn(0, 5)
        if (length < 4 * HOUR_MS) s -= 0.15
        if (length > 12 * HOUR_MS) s -= 0.25
        val bedMin = istMinuteOfDay(b.start)
        if (bedMin in (12 * 60) until (19 * 60)) s -= 0.2 // went "to bed" in the afternoon / early evening
        val wakeMin = istMinuteOfDay(b.end)
        if (wakeMin in (13 * 60) until (20 * 60)) s -= 0.15
        return s.coerceIn(0.1, 0.9)
    }
}
