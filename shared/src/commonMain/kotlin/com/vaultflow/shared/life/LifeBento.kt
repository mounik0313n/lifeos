package com.vaultflow.shared.life

import com.vaultflow.shared.goals.GoalProgress
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsService
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * Life hub bento (lane visual-revamp-rest, owner decision 2026-12-26): the Life landing as a compact grid of
 * tiles, every number from read models (no writes, no LLM). Each tile opens its screen.
 */
data class LifeBentoModel(
    val goals: List<BentoGoal>,
    val goalCount: Int,
    val habits: List<BentoHabit>,
    val habitsDoneToday: Int,
    val habitsDueToday: Int,
    val health: BentoHealth,
    val sleep: BentoSleep,
    val skills: BentoSkills,
    val work: BentoWork,
)

data class BentoGoal(val id: String, val title: String, val area: String, val progress: GoalProgress?)

/** [week] Monday first: 0 = not scheduled, 1 = scheduled, 2 = done; [todayIndex] 0..6. */
data class BentoHabit(val id: String, val title: String, val streak: Int, val doneToday: Boolean, val week: List<Int>, val todayIndex: Int)

data class BentoHealth(
    val steps: Int?, val stepsTarget: Int,
    val water: Int, val waterTarget: Int,
    val dosesTaken: Int, val dosesScheduled: Int,
)

/** Last night ([lastMin]) and the 7-night average; both null = no sleep data yet (neutral tile). */
data class BentoSleep(val lastMin: Int?, val avgMin: Int?, val week: List<Int?>)

/**
 * [suggested] = skills the skill map saw in the owner's own work but not added yet (names, best first); shown when
 * nothing is practised yet instead of a dead "log practice" line (lane skills-work-real).
 */
data class BentoSkills(val weekMin: Int, val top: List<Pair<String, Int>>, val week: List<Int>, val suggested: List<String> = emptyList())

data class BentoWork(val focusMin: Int, val tasksDone: Int, val tasksPlanned: Int, val planPct: Int?, val week: List<Int>)

class LifeBentoBuilder(
    private val database: VaultFlowDatabase,
    eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val goalsService = GoalsService(database, eventStore, clockNowMs)
    private val skillService = com.vaultflow.shared.skills.SkillService(database, eventStore, clockNowMs)

    /** [days] = the last 7 [LifeDay]s (oldest first, today last) the dashboard already built. */
    fun build(days: List<LifeDay>, tasksToday: Pair<Int, Int>, now: Long = clockNowMs()): LifeBentoModel {
        val view = goalsService.view(now)
        val active = view.goals.filter { it.status == "active" }
        val goals = active.map { BentoGoal(it.id, it.title, it.area, it.progress) }
            // Measurable goals first (highest progress first), then the rest in the owner's order.
            .sortedWith(compareBy<BentoGoal> { it.progress?.fraction == null }.thenByDescending { it.progress?.fraction ?: 0f })
        val habits = view.habits.filter { it.status == "active" }
        val todayIdx = IstTime.toLocalDateTime(now).date.dayOfWeek.ordinal
        val d = days.lastOrNull()
        val targets = database.lifeQueries.selectAllLimits().executeAsList().filter { it.category.startsWith(LifeCommand.TARGET_PREFIX) }
            .mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()
        val sleeps = days.map { it.sleepMin }
        val known = sleeps.filterNotNull().filter { it > 0 }
        val skillWeek = days.sumOf { it.skillMin }
        val suggested = if (skillWeek > 0) emptyList() else runCatching { skillService.view(now).suggestions.map { it.name }.take(3) }.getOrDefault(emptyList())
        return LifeBentoModel(
            goals = goals.take(4),
            goalCount = goals.size,
            habits = habits.sortedByDescending { it.scheduledToday && !it.doneToday }.take(4).map { h ->
                BentoHabit(h.id, h.title, h.streak, h.doneToday, h.week.map { w -> if (w.done) 2 else if (w.scheduled) 1 else 0 }, todayIdx)
            },
            habitsDoneToday = habits.count { it.scheduledToday && it.doneToday },
            habitsDueToday = habits.count { it.scheduledToday },
            health = BentoHealth(
                steps = d?.steps, stepsTarget = STEPS_DEFAULT,
                water = d?.waterGlasses ?: 0, waterTarget = targets[LifeCommand.TARGET_WATER] ?: WATER_DEFAULT,
                dosesTaken = d?.dosesTaken ?: 0, dosesScheduled = d?.dosesScheduled ?: 0,
            ),
            sleep = BentoSleep(sleeps.lastOrNull()?.takeIf { it > 0 }, if (known.isEmpty()) null else known.sum() / known.size, sleeps),
            skills = BentoSkills(
                weekMin = skillWeek,
                top = days.flatMap { it.skillMinBySkill.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }
                    .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(2)
                    .map { LifeCapture.display(it.key) to it.value },
                week = days.map { it.skillMin },
                suggested = suggested,
            ),
            work = BentoWork(d?.focusMin ?: 0, tasksToday.first, tasksToday.second, d?.planAdherencePct, days.map { it.focusMin }),
        )
    }

    companion object {
        const val STEPS_DEFAULT = 8000
        const val WATER_DEFAULT = 8
    }
}
