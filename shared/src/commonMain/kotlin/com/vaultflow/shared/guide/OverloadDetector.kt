package com.vaultflow.shared.guide

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.ui.IstFormatter

data class OverloadIssue(val kind: String, val text: String)

/** "Your day doesn't fit" (docs/plans/guide-agentic.md §3). [moveToTomorrow] is a PROPOSAL; nothing is committed here. */
data class OverloadReport(
    val plannedMin: Int,
    val freeMin: Int,
    val issues: List<OverloadIssue>,
    val moveToTomorrow: List<GuideTask>,
) {
    val headline: String get() = "Your day doesn't fit"
    val summary: String get() = "${GuideText.dur(plannedMin.toLong())} planned · ${GuideText.dur(freeMin.toLong())} free"
    val fixText: String?
        get() = if (moveToTomorrow.isEmpty()) {
            null
        } else {
            "Move ${moveToTomorrow.size} task" + (if (moveToTomorrow.size == 1) "" else "s") + " to tomorrow: " +
                moveToTomorrow.joinToString(", ") { it.label }
        }
}

/**
 * Pure overload / conflict detection over a [GuideSnapshot]. Checks:
 * - more remaining planned minutes (blocks + due-today tasks without a block) than free minutes until shutdown;
 * - double-booked slots (block × meeting, block × block, meeting × meeting);
 * - deadlines that cannot be met (cumulative estimates of due-today tasks vs free minutes before each due);
 * - too many top-priority (P3) open tasks for today (> [MAX_TOP_PRIORITY]);
 * - a med dose that falls inside a meeting.
 * Returns null when the day fits and nothing clashes.
 */
object OverloadDetector {
    const val MAX_TOP_PRIORITY = 3
    const val DEFAULT_ESTIMATE_MIN = 30
    private const val MIN = 60_000L

    fun detect(s: GuideSnapshot): OverloadReport? {
        val now = s.nowMs
        val from = maxOf(now, s.dayStartMs)
        val today = IstTime.toLocalDateTime(now).date
        fun dueToday(t: GuideTask) = t.dueAtMs != null && (t.dueAtMs <= now || IstTime.toLocalDateTime(t.dueAtMs).date == today)
        val free = freeBetween(s, from, s.shutdownMs)
        val activeBlocks = s.blocks.filter { (it.status == "planned" || it.status == "started") && it.endAtMs > now }
        val blockMin = activeBlocks.sumOf { ((it.endAtMs - maxOf(it.startAtMs, now)) / MIN).toInt().coerceAtLeast(0) }
        val blockItemIds = activeBlocks.mapNotNull { it.itemId }.toSet()
        val mustDo = s.tasks.filter { dueToday(it) }
        val unblockedMin = mustDo.filter { it.id !in blockItemIds }.sumOf { it.estimateMin ?: DEFAULT_ESTIMATE_MIN }
        val planned = blockMin + unblockedMin
        val issues = mutableListOf<OverloadIssue>()
        if (planned > free) issues += OverloadIssue("over_capacity", "${GuideText.dur((planned - free).toLong())} more work than free time before ${t(s.shutdownMs)}")

        // Double-booking.
        data class Span(val label: String, val start: Long, val end: Long)
        val spans = activeBlocks.map { Span(it.label, it.startAtMs, it.endAtMs) } + s.meetings.filter { it.endAtMs > now }.map { Span(it.label, it.startAtMs, it.endAtMs) }
        val sorted = spans.sortedWith(compareBy<Span>({ it.start }, { it.label }))
        for (i in sorted.indices) for (j in i + 1 until sorted.size) {
            val a = sorted[i]; val b = sorted[j]
            if (b.start < a.end && a.start < b.end) issues += OverloadIssue("double_booked", "${a.label} and ${b.label} overlap at ${t(maxOf(a.start, b.start))}")
        }

        // Deadlines.
        var cumulative = 0
        val missed = mutableListOf<GuideTask>()
        for (task in mustDo.filter { it.dueAtMs!! > now }.sortedWith(compareBy<GuideTask>({ it.dueAtMs }, { it.id }))) {
            cumulative += task.estimateMin ?: DEFAULT_ESTIMATE_MIN
            val avail = freeBetween(s, from, minOf(task.dueAtMs!!, s.shutdownMs))
            if (cumulative > avail) {
                issues += OverloadIssue("deadline", "${task.label} can't be done by ${t(task.dueAtMs)}")
                missed += task
            }
        }

        val top = s.tasks.count { it.priority >= 3 && (it.dueAtMs == null || dueToday(it)) }
        if (top > MAX_TOP_PRIORITY) issues += OverloadIssue("too_many_top", "$top tasks marked top priority (P3); pick at most $MAX_TOP_PRIORITY")

        for (d in s.meds.filter { !it.taken && it.dueAtMs >= now }) {
            s.meetings.firstOrNull { d.dueAtMs >= it.startAtMs && d.dueAtMs < it.endAtMs }?.let { m ->
                issues += OverloadIssue("med_clash", "${d.label} at ${t(d.dueAtMs)} is during ${m.label}")
            }
        }
        if (issues.isEmpty()) return null

        // Proposal: move the least important due-today tasks (lowest priority, latest due) until the rest fits.
        val moves = mutableListOf<GuideTask>()
        var excess = planned - free
        if (excess > 0) {
            for (task in mustDo.sortedWith(compareBy<GuideTask>({ it.priority }, { -(it.dueAtMs ?: 0L) }, { it.id }))) {
                if (excess <= 0) break
                moves += task
                excess -= task.estimateMin ?: DEFAULT_ESTIMATE_MIN
            }
        }
        // A deadline miss with no capacity problem still proposes moving the missed task(s).
        for (task in missed) if (task !in moves && moves.size < 5) moves += task
        return OverloadReport(planned, free, issues.take(6), moves.take(8))
    }

    /** Free minutes in [from, to) minus meetings (merged). */
    fun freeBetween(s: GuideSnapshot, from: Long, to: Long): Int {
        if (to <= from) return 0
        var busy = 0L
        var cursor = from
        for (m in s.meetings.sortedBy { it.startAtMs }) {
            val a = maxOf(m.startAtMs, cursor)
            val b = minOf(m.endAtMs, to)
            if (b > a) {
                busy += b - a
                cursor = b
            }
        }
        return ((to - from - busy) / MIN).toInt().coerceAtLeast(0)
    }

    private fun t(ms: Long) = IstFormatter.formatTime(ms)
}
