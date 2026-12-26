package com.vaultflow.shared.goals

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.life.LifeDay
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/**
 * Read side of [GoalProgressEngine]: the last 14 IST days of life data ([CoachEngine.range], read models only)
 * and every active habit's check-ins, turned into [GoalDay] / [GoalHabit] rows. Never writes.
 *
 * The 14-day window is cached per (IST day, event count, minute) so the Goals screen can refresh after every
 * event without re-reading two weeks of signals each time; any new event (a sleep aggregate, a skill log, a
 * focus bucket, a habit check) changes the event count and so the numbers.
 */
class GoalProgressReader(private val database: VaultFlowDatabase, private val coach: CoachEngine) {
    private var cacheKey: Triple<String, Long, Long>? = null
    private var cacheDays: List<GoalDay> = emptyList()

    /** Progress per goal id for [goals] (title, area, metric, target, period, done / total tasks). */
    fun progress(goals: List<Pair<String, GoalInput>>, nowMs: Long): Map<String, GoalProgress> {
        if (goals.isEmpty()) return emptyMap()
        val needsDays = goals.any { (_, g) -> GoalProgressEngine.sourceOf(g) !in setOf(GoalSource.TASKS, GoalSource.HABITS, GoalSource.NONE) }
        val days = if (needsDays) days(nowMs) else emptyList()
        val habits = if (goals.any { (_, g) -> GoalProgressEngine.sourceOf(g) == GoalSource.HABITS }) habits(nowMs) else emptyList()
        return goals.associate { (id, g) -> id to GoalProgressEngine.compute(g, days, habits) }
    }

    /** The last 14 IST days (oldest first, today last). */
    fun days(nowMs: Long): List<GoalDay> {
        val today = IstTime.toLocalDateTime(nowMs).date
        val key = Triple(today.toString(), database.nightQueries.countEvents().executeAsOne(), nowMs / 60_000L)
        if (key == cacheKey) return cacheDays
        val out = coach.range(today, WINDOW, nowMs).map(::toGoalDay)
        cacheKey = key
        cacheDays = out
        return out
    }

    /** Active habits with their last 14 days (oldest first). */
    fun habits(nowMs: Long): List<GoalHabit> {
        val today = IstTime.toLocalDateTime(nowMs).date
        val dates = (WINDOW - 1 downTo 0).map { today.minus(DatePeriod(days = it)) }
        val q = database.goalsQueries
        return q.selectVisibleHabits().executeAsList().filter { it.status == "active" }.map { h ->
            val done = q.selectDoneHabitDays(h.id).executeAsList().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
            GoalHabit(h.title, dates.map { HabitSchedule.matches(h.schedule, it) }, dates.map { it in done })
        }
    }

    companion object {
        const val WINDOW = 14

        fun toGoalDay(d: LifeDay): GoalDay = GoalDay(
            sleepMin = d.sleepMin,
            focusMin = d.focusMin,
            skillMin = d.skillMin,
            skillMinBySkill = d.skillMinBySkill,
            workoutMin = d.workoutMin,
            steps = d.steps,
            water = d.waterGlasses,
        )
    }
}
