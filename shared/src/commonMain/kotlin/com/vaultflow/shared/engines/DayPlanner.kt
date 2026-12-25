package com.vaultflow.shared.engines

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Deterministic Day Planner (ARCHITECTURE §8).
 * - Free slots in [dayStart, dayEnd] minus fixed events (with 10m buffers) minus locked/past blocks.
 * - Score `S = 0.35*urgency + 0.30*importance + 0.15*age + 0.10*momentum + 0.10*userPin`.
 * - Hard constraints: no overlaps, deadlines respected, `totalDeepWork <= maxDeepWorkMin`,
 *   no deep task (`energyNeed >= 4`) in slot where `energy(hour) < energyNeed - 1`.
 * - Greedy placement + seeded local search (<= 200 iterations, seed = date).
 * - Re-plan moves only blocks that are unlocked AND not yet started (`start > now`).
 * - Tasks without an estimate use [DayProfile.defaultEstimateMin].
 * - Overdue tasks (due <= now) get urgency 1.0, are placed FIRST into the earliest feasible slot and
 *   are exempt from "end before due" (it can never hold); they still obey energy + deep-work limits.
 * - Habits scheduled for [day] (see [HabitSchedule]) become `habit` blocks (fixed score, shallow energy).
 */
class DayPlanner(
    private val profile: DayProfile = DayProfile(),
) {
    fun plan(
        day: LocalDate,
        nowMs: Long,
        tasks: List<CandidateTask>,
        fixedEvents: List<FixedEvent> = emptyList(),
        existingLockedBlocks: List<PlannedBlock> = emptyList(),
        energyCheckins: List<EnergyCheckin> = emptyList(),
        habits: List<PlanningHabit> = emptyList(),
        /** Connectors: whole-day energy shift (e.g. −1 after a short night from Health Connect), clamped to 1..5. */
        energyOffset: Int = 0,
        /** Ideal-week slots: soft reservations (matching work goes in, other work stays out unless capacity forces it). */
        templates: List<SlotTemplate> = emptyList(),
    ): DayPlan {
        val dayStr = day.toString()
        val dayStartMs = localMinToMs(day, profile.dayStartMin)
        val dayEndMs = localMinToMs(day, profile.dayEndMin)
        val rng = Random(dayStr.hashCode())
        val midnightMs = localMinToMs(day, 0)
        val reservations = templates.filter { it.appliesOn(day) && it.endMin > it.startMin }
            .sortedWith(compareBy<SlotTemplate> { it.startMin }.thenBy { it.id })
            .map { Reservation(it, midnightMs + it.startMin * 60_000L, midnightMs + it.endMin * 60_000L) }

        val latestEnergyOverride = energyCheckins.maxByOrNull { it.atMs }?.energy?.coerceIn(1, 5)
        fun slotEnergy(ms: Long): Int {
            val dt = IstTime.toLocalDateTime(ms)
            val base = (profile.energyAtHour(dt.hour) + energyOffset.coerceIn(-2, 1)).coerceIn(1, 5)
            return if (latestEnergyOverride != null && ms >= nowMs && ms < nowMs + 2 * 3_600_000L) {
                min(base, latestEnergyOverride)
            } else {
                base
            }
        }

        // Fixed + locked + already-started/past blocks are immovable.
        val immovable = mutableListOf<PlannedBlock>()
        for (fe in fixedEvents) {
            if (fe.endAtMs > dayStartMs && fe.startAtMs < dayEndMs) {
                immovable.add(
                    PlannedBlock(
                        id = "fixed:${fe.id}",
                        day = dayStr,
                        startAtMs = max(fe.startAtMs, dayStartMs),
                        endAtMs = min(fe.endAtMs, dayEndMs),
                        itemId = fe.id,
                        kind = "fixed",
                        locked = true,
                        reason = "fixed_event",
                    ),
                )
            }
        }
        val lockedKeys = mutableSetOf<String>()
        for (lb in existingLockedBlocks) {
            // Locked, finished, or already-started blocks stay where they are.
            if (lb.locked || lb.startAtMs <= nowMs) {
                immovable.add(lb.copy(locked = true))
                lb.itemId?.let { lockedKeys.add("${lb.kind}:$it") }
            }
        }

        // Occupied intervals (with meeting buffers around fixed events only).
        val occupied = mutableListOf<LongRange>()
        for (b in immovable) {
            val buf = if (b.kind == "fixed") profile.meetingBufferMin * 60_000L else 0L
            val s = max(dayStartMs, b.startAtMs - buf)
            val e = min(dayEndMs, b.endAtMs + buf)
            if (e > s) occupied.add(s until e)
        }
        val effectiveStart = max(dayStartMs, roundUpToGrid(nowMs))
        val freeIntervals = subtractIntervals(effectiveStart, dayEndMs, occupied)

        // Score candidates (tasks + today's habits) excluding already locked/placed ones.
        // Overdue tasks go first; then by score; ties by key (deterministic).
        val taskCandidates = tasks.map { t ->
            val est = if (t.estimateMin > 0) t.estimateMin else profile.defaultEstimateMin
            Candidate(
                key = "task:${t.id}",
                itemId = t.id,
                kind = "task",
                estimateMin = est,
                energyNeed = t.energyNeed,
                dueAtMs = t.dueAtMs,
                score = scoreTask(t, nowMs),
                overdue = t.dueAtMs != null && t.dueAtMs <= nowMs,
                templateIds = reservations.filter { SlotTemplates.matches(it.t, t.title, t.area, t.energyNeed, isHabit = false) }.map { it.t.id }.toSet(),
            )
        }
        val habitCandidates = habits.filter { HabitSchedule.matches(it.schedule, day) }.map { h ->
            Candidate(
                key = "habit:${h.id}",
                itemId = h.id,
                kind = "habit",
                estimateMin = if (h.durationMin > 0) h.durationMin else DEFAULT_HABIT_MIN,
                energyNeed = HABIT_ENERGY_NEED,
                dueAtMs = null,
                score = HABIT_SCORE,
                overdue = false,
                templateIds = reservations.filter { SlotTemplates.matches(it.t, h.title, null, HABIT_ENERGY_NEED, isHabit = true) }.map { it.t.id }.toSet(),
            )
        }
        val candidates = (taskCandidates + habitCandidates)
            .filter { it.key !in lockedKeys }
            .sortedWith(compareByDescending<Candidate> { it.overdue }.thenByDescending { it.score }.thenBy { it.key })

        val placed = mutableListOf<Pair<Candidate, PlannedBlock>>()
        val notToday = mutableListOf<NotTodayEntry>()
        val usedIntervals = mutableListOf<LongRange>()
        // Only immovable blocks whose task is deep work (energyNeed >= 4) count toward the cap.
        val energyNeedById = tasks.associate { it.id to it.energyNeed }
        var usedDeepWorkMin = immovable
            .filter { it.kind == "task" && (energyNeedById[it.itemId] ?: 0) >= 4 }
            .sumOf { ((it.endAtMs - it.startAtMs) / 60_000L).toInt() }

        for (task in candidates) {
            val s = task.score
            val durMs = task.estimateMin * 60_000L
            val isDeep = task.energyNeed >= 4
            if (isDeep && usedDeepWorkMin + task.estimateMin > profile.maxDeepWorkMin) {
                notToday.add(NotTodayEntry(task.itemId, "no_capacity"))
                continue
            }

            var bestStart: Long? = null
            var sawCapacityButBadEnergy = false
            var sawCapacityButPastDue = false

            // Pass 0 keeps the candidate out of other areas' template slots; pass 1 (only when pass 0 found
            // nothing) lets capacity win. Inside its own template slot a candidate gets [TEMPLATE_BONUS].
            for (allowForeign in listOf(false, true)) {
                if (allowForeign && (bestStart != null || reservations.isEmpty())) break
                var bestFit = Double.NEGATIVE_INFINITY
                slots@ for (free in freeIntervals) {
                    var t = free.first
                    val lastAllowed = free.last + 1L - durMs
                    while (t <= lastAllowed) {
                        val end = t + durMs
                        val overlapsUsed = usedIntervals.any { it.first < end && t < (it.last + 1L) }
                        if (!overlapsUsed && (allowForeign || !foreignOverlap(reservations, task, t, end))) {
                            // An overdue task can never end before its due time: schedule it as soon as possible.
                            val dueOk = task.dueAtMs == null || task.overdue || end <= task.dueAtMs
                            val energy = slotEnergy(t)
                            val energyOk = !isDeep || energy >= task.energyNeed - 1
                            when {
                                !dueOk -> sawCapacityButPastDue = true
                                !energyOk -> sawCapacityButBadEnergy = true
                                else -> {
                                    val energyMatch = 1.0 - (kotlin.math.abs(energy - task.energyNeed) * 0.1)
                                    val fragPenalty = if (t > free.first && !usedIntervals.any { it.last + 1L == t }) 0.05 else 0.0
                                    val fit = s * energyMatch - fragPenalty + templateBonus(reservations, task, t, end)
                                    if (task.overdue) {
                                        bestStart = t // earliest feasible slot
                                        break@slots
                                    }
                                    if (fit > bestFit) {
                                        bestFit = fit
                                        bestStart = t
                                    }
                                }
                            }
                        }
                        t += profile.slotGranularityMin * 60_000L
                    }
                }
            }

            if (bestStart != null) {
                val end = bestStart + durMs
                usedIntervals.add(bestStart until end)
                if (isDeep) usedDeepWorkMin += task.estimateMin
                placed.add(
                    task to PlannedBlock(
                        id = if (task.kind == "habit") "plan:$dayStr:habit:${task.itemId}" else "plan:$dayStr:${task.itemId}",
                        day = dayStr,
                        startAtMs = bestStart,
                        endAtMs = end,
                        itemId = task.itemId,
                        kind = task.kind,
                        locked = false,
                        reason = when {
                            task.overdue -> REASON_OVERDUE
                            homeOf(reservations, task, bestStart, end) != null -> REASON_TEMPLATE_PREFIX + homeOf(reservations, task, bestStart, end)!!.t.label
                            task.kind == "habit" -> "habit"
                            else -> "score=${((s * 100).toInt()) / 100.0}"
                        },
                    ),
                )
            } else {
                val reason = when {
                    sawCapacityButPastDue -> "deadline_missed"
                    sawCapacityButBadEnergy -> "energy_mismatch"
                    else -> "no_capacity"
                }
                notToday.add(NotTodayEntry(task.itemId, reason))
            }
        }

        // Deterministic local search (<= 200 iterations, seed = date): try swapping equal-duration unlocked pairs.
        val mutablePlaced = placed.toMutableList()
        fun objective(list: List<Pair<Candidate, PlannedBlock>>) =
            totalObjective(list, ::slotEnergy) + list.sumOf { (c, b) -> templateBonus(reservations, c, b.startAtMs, b.endAtMs) }
        var bestObj = objective(mutablePlaced)
        if (mutablePlaced.size >= 2) {
            repeat(200) {
                val i = rng.nextInt(mutablePlaced.size)
                val j = rng.nextInt(mutablePlaced.size)
                if (i == j) return@repeat
                val (ti, bi) = mutablePlaced[i]
                val (tj, bj) = mutablePlaced[j]
                if (ti.estimateMin != tj.estimateMin) return@repeat
                // Overdue tasks keep their earliest slot.
                if (ti.overdue || tj.overdue) return@repeat
                // Check deadline & energy hard constraints after swap
                if (ti.dueAtMs != null && bj.endAtMs > ti.dueAtMs) return@repeat
                if (tj.dueAtMs != null && bi.endAtMs > tj.dueAtMs) return@repeat
                if (ti.energyNeed >= 4 && slotEnergy(bj.startAtMs) < ti.energyNeed - 1) return@repeat
                if (tj.energyNeed >= 4 && slotEnergy(bi.startAtMs) < tj.energyNeed - 1) return@repeat
                // A swap never moves work into another area's template slot.
                if (!foreignOverlap(reservations, ti, bi.startAtMs, bi.endAtMs) && foreignOverlap(reservations, ti, bj.startAtMs, bj.endAtMs)) return@repeat
                if (!foreignOverlap(reservations, tj, bj.startAtMs, bj.endAtMs) && foreignOverlap(reservations, tj, bi.startAtMs, bi.endAtMs)) return@repeat

                val oldI = mutablePlaced[i]
                val oldJ = mutablePlaced[j]
                mutablePlaced[i] = ti to bi.copy(startAtMs = bj.startAtMs, endAtMs = bj.endAtMs, reason = reasonAt(reservations, ti, bj.startAtMs, bj.endAtMs, bi.reason))
                mutablePlaced[j] = tj to bj.copy(startAtMs = bi.startAtMs, endAtMs = bi.endAtMs, reason = reasonAt(reservations, tj, bi.startAtMs, bi.endAtMs, bj.reason))
                val candObj = objective(mutablePlaced)
                if (candObj > bestObj + 1e-9) {
                    bestObj = candObj
                } else {
                    mutablePlaced[i] = oldI
                    mutablePlaced[j] = oldJ
                }
            }
        }

        val allBlocks = (immovable + mutablePlaced.map { it.second }).sortedBy { it.startAtMs }
        return DayPlan(
            day = dayStr,
            blocks = allBlocks,
            notToday = notToday,
            totalDeepWorkMin = usedDeepWorkMin,
            objectiveScore = bestObj,
        )
    }

    fun scoreTask(task: CandidateTask, nowMs: Long): Double {
        val urgency = if (task.dueAtMs != null) {
            val hoursToDue = (task.dueAtMs - nowMs) / 3_600_000.0
            if (hoursToDue <= 0.0) 1.0 else (1.0 - hoursToDue / 72.0).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val priorityNorm = (task.priority.coerceIn(0, 3)) / 3.0
        val importance = ((if (task.goalLinked) 0.5 else 0.0) + priorityNorm * 0.5).coerceIn(0.0, 1.0)
        val ageDays = max(0.0, (nowMs - task.createdAtMs) / 86_400_000.0)
        val age = (ageDays / 14.0).coerceIn(0.0, 1.0)
        val momentum = if (task.recentlyTouched) 1.0 else 0.0
        val pin = if (task.userPinned) 1.0 else 0.0
        return 0.35 * urgency + 0.30 * importance + 0.15 * age + 0.10 * momentum + 0.10 * pin
    }

    private fun totalObjective(
        placed: List<Pair<Candidate, PlannedBlock>>,
        slotEnergy: (Long) -> Int,
    ): Double = placed.sumOf { (t, b) ->
        val e = slotEnergy(b.startAtMs)
        t.score * (1.0 - kotlin.math.abs(e - t.energyNeed) * 0.1)
    }

    /** One schedulable unit: a task or a habit occurrence (internal to the planner). */
    private data class Candidate(
        val key: String,
        val itemId: String,
        val kind: String,
        val estimateMin: Int,
        val energyNeed: Int,
        val dueAtMs: Long?,
        val score: Double,
        val overdue: Boolean,
        /** Template slots this candidate belongs in (see [SlotTemplates.matches]). */
        val templateIds: Set<String> = emptySet(),
    )

    /** A template occurrence on the planned day, as UTC ms. */
    private data class Reservation(val t: SlotTemplate, val startMs: Long, val endMs: Long)

    private fun foreignOverlap(res: List<Reservation>, c: Candidate, s: Long, e: Long): Boolean =
        res.any { it.t.id !in c.templateIds && it.startMs < e && s < it.endMs }

    private fun homeOf(res: List<Reservation>, c: Candidate, s: Long, e: Long): Reservation? =
        res.firstOrNull { it.t.id in c.templateIds && s >= it.startMs && e <= it.endMs }

    private fun templateBonus(res: List<Reservation>, c: Candidate, s: Long, e: Long): Double =
        if (homeOf(res, c, s, e) != null) TEMPLATE_BONUS else 0.0

    private fun reasonAt(res: List<Reservation>, c: Candidate, s: Long, e: Long, old: String): String {
        homeOf(res, c, s, e)?.let { return REASON_TEMPLATE_PREFIX + it.t.label }
        if (!old.startsWith(REASON_TEMPLATE_PREFIX)) return old
        return if (c.kind == "habit") "habit" else "score=${((c.score * 100).toInt()) / 100.0}"
    }

    companion object {
        const val REASON_OVERDUE = "overdue"
        /** Block reason when placed inside its own ideal-week slot: `template:<label>`. */
        const val REASON_TEMPLATE_PREFIX = "template:"
        /** Fit bonus inside a matching template slot (scores are 0..1, so this dominates slot choice). */
        const val TEMPLATE_BONUS = 0.5
        /** Habits are user commitments: fixed mid score (between a plain task and an urgent one). */
        const val HABIT_SCORE = 0.45
        const val HABIT_ENERGY_NEED = 2
        const val DEFAULT_HABIT_MIN = 15
    }

    private fun subtractIntervals(start: Long, end: Long, occupied: List<LongRange>): List<LongRange> {
        if (end <= start) return emptyList()
        val sorted = occupied
            .filter { it.last >= start && it.first < end }
            .sortedBy { it.first }
        val result = mutableListOf<LongRange>()
        var cursor = start
        for (occ in sorted) {
            if (occ.first > cursor) {
                result.add(cursor until occ.first)
            }
            cursor = max(cursor, occ.last + 1L)
        }
        if (cursor < end) result.add(cursor until end)
        return result
    }

    private fun roundUpToGrid(ms: Long): Long {
        val g = profile.slotGranularityMin * 60_000L
        return ((ms + g - 1L) / g) * g
    }

    private fun localMinToMs(day: LocalDate, totalMin: Int): Long =
        IstTime.toEpochMs(LocalDateTime(day, LocalTime(totalMin / 60, totalMin % 60)))
}
