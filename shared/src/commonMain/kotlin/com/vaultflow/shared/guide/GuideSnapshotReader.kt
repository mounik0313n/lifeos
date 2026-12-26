package com.vaultflow.shared.guide

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.connectors.UsageDailyReader
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.WorkSignalReader
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/**
 * Builds a [GuideSnapshot] from READ MODELS only (items, plan_blocks via [DayPlanService.view], fixed_events, habits,
 * checkins, signals) plus the other lanes' ports. Never writes. Every title passes [GuideText.safeLabel].
 */
class GuideSnapshotReader(
    private val database: VaultFlowDatabase,
    private val dayPlan: DayPlanService,
    private val profile: DayProfile = DayProfile(),
    private val ports: GuidePorts = GuidePorts(),
) {
    private val q = database.vaultFlowQueries
    private val goals = database.goalsQueries
    private val health = HealthDailyReader(database)
    private val usage = UsageDailyReader(database)
    private val work = WorkSignalReader(database)

    fun settings(): GuideSettings = GuideSettingsKeys.fromMutes(database.workQueries.selectNudgeMutes().executeAsList().map { it.nudge_key }.toSet())

    fun read(nowMs: Long, pendingApprovals: Int, eveningForced: Boolean = false, snoozed: Set<String> = emptySet()): GuideSnapshot {
        val date = IstTime.toLocalDateTime(nowMs).date
        val day = date.toString()
        val midnight = IstTime.toEpochMs(LocalDateTime(date, LocalTime(0, 0)))
        val dayStartMs = dayPlan.atMinute(date, profile.dayStartMin)
        val shutdownMs = dayPlan.atMinute(date, profile.dayEndMin)
        val view = dayPlan.view(nowMs)

        val pinned = GuidePins.pinnedFor(database, date) // Close the day → today's top 3
        val tasks = q.selectActiveItems().executeAsList()
            .filter { it.status != DayPlanService.STATUS_DONE && it.kind != "note" }
            .map { r ->
                val caps = EventCodec.decodeCaps(r.caps)
                GuideTask(
                    id = r.id, label = GuideText.safeLabel(r.title, caps, "task"), dueAtMs = r.due_at, priority = r.priority.toInt(),
                    estimateMin = r.estimate_min?.toInt(), energyNeed = r.energy?.toInt(), area = r.area, updatedAtMs = r.updated_at,
                    trusted = com.vaultflow.shared.model.CapSource.isTrustedOnly(caps),
                    pinned = r.id in pinned,
                )
            }
        val blocks = view.blocks.map { b ->
            val caps = when {
                b.itemId == null -> emptyList()
                b.kind == DayPlanService.KIND_HABIT -> goals.selectHabitById(b.itemId).executeAsOneOrNull()?.caps?.let(EventCodec::decodeCaps).orEmpty()
                else -> q.selectItemById(b.itemId).executeAsOneOrNull()?.caps?.let(EventCodec::decodeCaps).orEmpty()
            }
            GuideBlock(b.id, b.itemId, GuideText.safeLabel(b.title, caps, if (b.kind == DayPlanService.KIND_HABIT) "habit" else "task"), b.kind, b.startAtMs, b.endAtMs, b.status, b.locked)
        }
        val meetings = q.selectActiveFixedEventsBetween(midnight, midnight + DAY_MS).executeAsList().map {
            GuideMeeting(it.id, GuideText.safeLabel(it.title, EventCodec.decodeCaps(it.caps), "meeting"), it.start_at, it.end_at)
        }
        val doneHabits = goals.selectHabitIdsDoneOnDay(day).executeAsList().toSet()
        val plannedHabits = blocks.filter { it.kind == DayPlanService.KIND_HABIT }.mapNotNull { it.itemId }.toSet()
        val habits = goals.selectVisibleHabits().executeAsList()
            .filter { it.status == "active" && HabitSchedule.matches(it.schedule, date) }
            .map { GuideHabit(it.id, GuideText.safeLabel(it.title, EventCodec.decodeCaps(it.caps), "habit"), it.duration_min.toInt(), it.id in doneHabits, it.id in plannedHabits) }

        val meds = runCatching { ports.meds.dosesToday(nowMs) }.getOrDefault(emptyList())
            .map { GuideMedDose(it.id, GuideText.safeLabel(it.name, it.caps, "medicine"), it.dueAtMs, it.taken) }
        val skills = runCatching { ports.skills.practiceToday(nowMs) }.getOrDefault(emptyList())
            .map { GuideSkillPractice(it.id, GuideText.safeLabel(it.name, it.caps, "skill"), it.targetMin, it.doneMin) }
        val slots = runCatching { ports.slots.slotsToday(nowMs) }.getOrDefault(emptyList())
            .map { GuideTimeSlot(it.id, GuideText.safeLabel(it.title, it.caps, "slot"), it.area, it.startAtMs, it.endAtMs) }

        return GuideSnapshot(
            nowMs = nowMs, dayStartMs = dayStartMs, shutdownMs = shutdownMs,
            tasks = tasks, blocks = blocks, meetings = meetings, meds = meds, habits = habits, slots = slots, skills = skills,
            wellbeing = wellbeing(nowMs, midnight, dayStartMs, shutdownMs, view.latestEnergy, blocks),
            pendingApprovals = pendingApprovals, settings = settings(), eveningForced = eveningForced, snoozed = snoozed,
            patternHint = runCatching { ports.patterns.hint(nowMs) }.getOrNull(),
        )
    }

    private fun wellbeing(nowMs: Long, midnight: Long, dayStartMs: Long, shutdownMs: Long, energy: Int?, blocks: List<GuideBlock>): GuideWellbeing {
        val date = IstTime.toLocalDateTime(nowMs).date
        val h = health.day(date, nowMs)
        val screen = usage.today(nowMs).totalMin.takeIf { it > 0 }
        val weekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        val lastBreak = q.selectLatestCheckinBetween(KIND_BREAK, midnight, midnight + DAY_MS).executeAsOneOrNull()
        val breakEnd = lastBreak?.let { it.at + it.value_ * 60_000L }

        // Desk WorkSensor buckets (5 min each); a missing bucket or a logged break ends a run.
        val buckets = work.activitiesBetween(midnight, midnight + DAY_MS, nowMs).filter { it.seconds > 0 }
            .map { it.bucketStartMs }.distinct().sorted()
        var workMin: Int? = null
        var afterHours: Int? = null
        var sinceBreak: Int? = null
        var longest: Int? = null
        if (buckets.isNotEmpty()) {
            workMin = buckets.size * BUCKET_MIN
            afterHours = buckets.count { weekend || it < dayStartMs || it >= shutdownMs } * BUCKET_MIN
            var runStart = buckets.first()
            var prev = buckets.first()
            var best = 0L
            for (b in buckets.drop(1)) {
                val brokeByCheckin = lastBreak != null && lastBreak.at in prev..b
                if (b - prev > BUCKET_MS || brokeByCheckin) {
                    best = maxOf(best, prev + BUCKET_MS - runStart)
                    runStart = b
                }
                prev = b
            }
            best = maxOf(best, prev + BUCKET_MS - runStart)
            longest = (best / 60_000L).toInt()
            val active = nowMs - (prev + BUCKET_MS) <= BUCKET_MS + 60_000L
            sinceBreak = if (active) ((nowMs - maxOf(runStart, breakEnd ?: 0L)) / 60_000L).toInt().coerceAtLeast(0) else 0
        } else {
            // Phone / no sensor: count elapsed time of done or started task blocks as work.
            val m = blocks.filter { it.kind == DayPlanService.KIND_TASK && (it.status == "done" || it.status == "started") }
                .sumOf { ((minOf(it.endAtMs, nowMs) - it.startAtMs) / 60_000L).coerceAtLeast(0L) }.toInt()
            if (m > 0) workMin = m
        }
        return GuideWellbeing(
            sleepMin = h?.sleepMin, steps = h?.steps, screenMin = screen, energy = energy,
            workMin = workMin, afterHoursWorkMin = afterHours, minutesSinceBreak = sinceBreak, longestRunMin = longest,
            isWeekend = weekend, onBreakUntilMs = breakEnd,
        )
    }

    companion object {
        const val KIND_BREAK = "break"
        const val BUCKET_MIN = 5
        const val BUCKET_MS = BUCKET_MIN * 60_000L
        const val DAY_MS = 86_400_000L

        /** Planner pin check-ins: kind `pin:<itemId>`, at = IST midnight of the pinned day, value 1 = pin / 0 = unpin. */
        fun pinKind(itemId: String) = "$PIN_PREFIX$itemId"
        const val PIN_PREFIX = "pin:"
    }
}
