package com.vaultflow.shared.night

import com.vaultflow.shared.events.DayReviewedPayload
import com.vaultflow.shared.events.SlipEntry
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.math.roundToInt

/**
 * Day review (lane night-day-review, 2026-12-26). A pure, deterministic engine (no LLM, no clock, no DB):
 * one day's facts + earlier reviews → the numbers stored in `day.reviewed`, the 7-day trend and the learned
 * capacity for the next day. [DayFactsReader] builds the facts from the read models; [DayReviewService] runs it.
 */

/** Sleep the night before an IST day, in minutes. Another lane plugs in its SleepRepository; null = unknown. */
fun interface DayReviewSleepSource {
    fun sleepMinutes(day: LocalDate, nowMs: Long): Int?
}

/** Plan / phone-usage alignment for an IST day, 0..100. Another lane plugs in DayAlignment; null = unknown. */
fun interface DayReviewAlignmentSource {
    fun alignmentPct(day: LocalDate, nowMs: Long): Int?
}

object NoAlignmentSource : DayReviewAlignmentSource {
    override fun alignmentPct(day: LocalDate, nowMs: Long): Int? = null
}

/** What a composition root may plug in (defaults: Health Connect sleep when present, no alignment). */
class DayReviewSources(
    val sleep: DayReviewSleepSource? = null,
    val alignment: DayReviewAlignmentSource = NoAlignmentSource,
)

/** One plan block of the reviewed day. [status] = planned | started | done | skipped. */
data class BlockFact(
    val id: String,
    val itemId: String?,
    val kind: String,
    val status: String,
    val startAt: Long,
    val endAt: Long,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val moved: Boolean = false,
)

/** Everything the engine needs about one IST day (synthetic in unit tests, read models in the app). */
data class DayFacts(
    val day: LocalDate,
    val blocks: List<BlockFact>,
    /** Task ids marked done during [day]. */
    val doneTaskIds: Set<String>,
    /** Task ids still open when the review runs. */
    val openTaskIds: Set<String>,
    /** Open tasks due before the end of [day] (overdue carry-overs), any order. */
    val overdueOpenIds: List<String> = emptyList(),
    /** Urgency order for carry-overs (task id → planner score, higher = more urgent). */
    val urgency: Map<String, Double> = emptyMap(),
    val habitsDue: Int = 0,
    val habitsDone: Int = 0,
    val workMin: Int? = null,
    val sleepMin: Int? = null,
    val alignmentPct: Int? = null,
    /** Energy check-ins (1..5) recorded on [day]. */
    val energy: List<Int> = emptyList(),
)

/** Minimal view of an earlier review used for the trend and the capacity. */
data class PastReview(val day: String, val tasksPlanned: Int, val tasksDone: Int, val unplannedDone: Int, val completionPct: Int?)

fun DayReviewedPayload.toPast() = PastReview(day, tasksPlanned, tasksDone, unplannedDone, completionPct)

object DayReviewEngine {
    const val TREND_DAYS = 7
    const val MIN_CAPACITY = 1
    const val MAX_CAPACITY = 10
    /** Finishing at least this share of the plan earns one more task tomorrow. */
    const val STRETCH_PCT = 90

    private const val KIND_TASK = "task"
    private const val STATUS_DONE = "done"
    private const val STATUS_SKIPPED = "skipped"
    private const val STATUS_STARTED = "started"

    fun review(facts: DayFacts, history: List<PastReview>, reviewedAt: Long, trigger: String): DayReviewedPayload {
        val taskBlocks = facts.blocks.filter { it.kind == KIND_TASK && it.itemId != null }
        val plannedIds = taskBlocks.mapNotNull { it.itemId }.distinct()
        val blockDoneIds = taskBlocks.filter { it.status == STATUS_DONE }.mapNotNull { it.itemId }.toSet()
        val doneIds = facts.doneTaskIds + blockDoneIds
        val tasksDone = plannedIds.count { it in doneIds }
        val unplannedDone = facts.doneTaskIds.count { it !in plannedIds }
        val pct = if (plannedIds.isEmpty()) null else (tasksDone * 100) / plannedIds.size

        // What slipped: planned, not done, still open; the block's worst status names the reason.
        val slipped = plannedIds.filter { it !in doneIds && it in facts.openTaskIds }.map { id ->
            val st = taskBlocks.filter { it.itemId == id }.map { it.status }.toSet()
            SlipEntry(
                id,
                when {
                    STATUS_SKIPPED in st -> SlipEntry.SKIPPED
                    STATUS_STARTED in st -> SlipEntry.STARTED
                    else -> SlipEntry.NOT_STARTED
                },
            )
        } + facts.overdueOpenIds.filter { it !in plannedIds && it !in doneIds }.distinct().sorted().map { SlipEntry(it, SlipEntry.OVERDUE) }
        val urgencyOrder = compareByDescending<String> { facts.urgency[it] ?: 0.0 }.thenBy { it }
        val carried = slipped.map { it.itemId }.distinct().sortedWith(urgencyOrder)
        val slippedSorted = slipped.sortedWith(compareBy<SlipEntry> { carried.indexOf(it.itemId) })

        val focusMin = facts.blocks.filter { it.kind == KIND_TASK && (it.status == STATUS_DONE || it.status == STATUS_STARTED) }.sumOf { b ->
            val from = b.startedAt ?: b.startAt
            val to = b.finishedAt ?: b.endAt
            ((to - from).coerceIn(0L, 12 * 60 * 60_000L) / 60_000L).toInt()
        }

        val energyAvg10 = facts.energy.takeIf { it.isNotEmpty() }?.let { (it.sum() * 10.0 / it.size).roundToInt() }
        val todayPast = PastReview(facts.day.toString(), plannedIds.size, tasksDone, unplannedDone, pct)
        val window = window(facts.day, history, todayPast)
        return DayReviewedPayload(
            day = facts.day.toString(),
            tasksPlanned = plannedIds.size,
            tasksDone = tasksDone,
            unplannedDone = unplannedDone,
            completionPct = pct,
            blocksTotal = facts.blocks.size,
            blocksDone = facts.blocks.count { it.status == STATUS_DONE },
            blocksSkipped = facts.blocks.count { it.status == STATUS_SKIPPED },
            blocksMoved = facts.blocks.count { it.moved },
            carried = carried,
            slipped = slippedSorted,
            overdueOpen = facts.overdueOpenIds.distinct().count { it !in doneIds },
            habitsDue = facts.habitsDue,
            habitsDone = minOf(facts.habitsDone, facts.habitsDue),
            focusMin = focusMin,
            workMin = facts.workMin,
            sleepMin = facts.sleepMin,
            alignmentPct = facts.alignmentPct?.coerceIn(0, 100),
            energyAvg10 = energyAvg10,
            energyCount = facts.energy.size,
            trend = window.map { it?.completionPct },
            capacityNext = capacity(window.filterNotNull()),
            reviewedAt = reviewedAt,
            trigger = trigger,
        )
    }

    /** day-6 .. day (oldest first): the review of each day, today's from [today]; null = no review. */
    fun window(day: LocalDate, history: List<PastReview>, today: PastReview): List<PastReview?> {
        val byDay = history.associateBy { it.day }
        return (TREND_DAYS - 1 downTo 0).map { back ->
            val d = day.plus(DatePeriod(days = -back)).toString()
            if (back == 0) today else byDay[d]
        }
    }

    /**
     * Learned capacity: how many tasks to plan tomorrow. Average tasks actually finished (planned + unplanned) over
     * the reviewed days that had a plan or finished something; +1 when the latest day hit [STRETCH_PCT]. Clamped to
     * [MIN_CAPACITY]..[MAX_CAPACITY]. Null = no usable history (the planner then fills the day as usual).
     */
    fun capacity(days: List<PastReview>): Int? {
        val usable = days.filter { it.tasksPlanned > 0 || it.tasksDone + it.unplannedDone > 0 }
        if (usable.isEmpty()) return null
        val avg = usable.sumOf { it.tasksDone + it.unplannedDone }.toDouble() / usable.size
        var cap = avg.roundToInt()
        val latest = usable.maxByOrNull { it.day }
        if (latest != null && (latest.completionPct ?: 0) >= STRETCH_PCT && latest.tasksPlanned > 0) cap += 1
        return cap.coerceIn(MIN_CAPACITY, MAX_CAPACITY)
    }

    /**
     * Picks tomorrow's tasks: carry-overs first (most urgent first), then everything else by planner score, up to
     * [capacity] (null = all). Pinned tasks are always kept. Deterministic (ties by id).
     */
    fun <T> pick(candidates: List<T>, id: (T) -> String, score: (T) -> Double, pinned: (T) -> Boolean, carried: List<String>, capacity: Int?): List<T> {
        val carriedRank = carried.withIndex().associate { it.value to it.index }
        val ordered = candidates.sortedWith(
            compareBy<T> { if (carriedRank.containsKey(id(it))) 0 else 1 }
                .thenBy { carriedRank[id(it)] ?: Int.MAX_VALUE }
                .thenByDescending { score(it) }
                .thenBy { id(it) },
        )
        if (capacity == null) return ordered
        val pins = ordered.filter(pinned)
        val rest = ordered.filterNot(pinned).take((capacity - pins.size).coerceAtLeast(0))
        val keep = (pins + rest).map(id).toSet()
        return ordered.filter { id(it) in keep }
    }
}
