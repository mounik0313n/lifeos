package com.vaultflow.shared.onboarding

import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.SetProfileCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** One starter goal picked in setup (a template chip or the owner's own words). */
data class StarterGoal(val title: String, val area: String = "")

/** Everything the 3-minute setup asks. Times are IST minutes of day. */
data class OnboardingAnswers(
    val displayName: String = "",
    val language: String = UserProfile.LANG_EN,
    val wakeMin: Int = UserProfile.DEFAULT_WAKE_MIN,
    val sleepMin: Int = UserProfile.DEFAULT_SLEEP_MIN,
    val workStartMin: Int = UserProfile.DEFAULT_WORK_START_MIN,
    val workEndMin: Int = UserProfile.DEFAULT_WORK_END_MIN,
    val workDays: Set<Int> = UserProfile.DEFAULT_WORK_DAYS,
    val energyPeak: String = DayProfile.PEAK_MORNING,
    val goals: List<StarterGoal> = emptyList(),
) {
    companion object {
        fun from(p: UserProfile) = OnboardingAnswers(
            p.displayName, p.language, p.wakeMin, p.sleepMin, p.workStartMin, p.workEndMin, p.workDays, p.energyPeak,
        )
    }
}

sealed interface OnboardingResult {
    /** [profileEventId] is null when nothing changed; the whole run is one saga (undo it as one). */
    data class Saved(val profileEventId: Id?, val goalEventIds: List<Id>, val sagaId: Id?) : OnboardingResult
    data class Rejected(val reason: String) : OnboardingResult
}

/**
 * Onboarding (3-minute setup) → events. One run appends, in ONE transaction and ONE saga:
 * at most one `profile.set` (only the fields that differ from what is stored; `onboarded_at` the first time) and
 * one `goal.created` per new starter goal (max 3, same title as an existing active goal is skipped, so a re-run
 * never duplicates). Skip ("Later") stores only `onboarded_at`, so the planner keeps every default.
 * Always actor USER and caps USER: the owner typed every answer. No direct read-model writes.
 */
class OnboardingService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val reader = UserProfileReader(database)

    fun profile(): UserProfile = reader.read()

    /** Profile fields that were ever answered (non-null), so first-run defaults never override a stored value. */
    fun storedFields(): Set<String> = ProfileFold.fields(reader.entries()).filterValues { it != null && it !is JsonNull }.keys

    suspend fun complete(answers: OnboardingAnswers): OnboardingResult {
        validate(answers)?.let { return OnboardingResult.Rejected(it) }
        val now = clockNowMs()
        val stored = ProfileFold.fields(reader.entries())
        val current = UserProfile.fromFields(stored)
        val target = UserProfile(
            displayName = answers.displayName.trim(),
            language = answers.language,
            wakeMin = answers.wakeMin,
            sleepMin = answers.sleepMin,
            workStartMin = answers.workStartMin,
            workEndMin = answers.workEndMin,
            workDays = answers.workDays,
            energyPeak = answers.energyPeak,
            onboardedAt = current.onboardedAt ?: now,
        )
        return append(diff(stored, target.toFields()), goalCommands(answers.goals, now), now)
    }

    /**
     * Settings → Language: one `profile.set` changing only `language` (Undoable: before/after per field, so
     * `Command.Undo` restores the previous language). Same language → nothing is written.
     */
    suspend fun setLanguage(code: String): OnboardingResult {
        if (code !in UserProfile.LANGUAGES) return OnboardingResult.Rejected("bad_language")
        val stored = ProfileFold.fields(reader.entries())
        val target = JsonPrimitive(code)
        if (same(stored[UserProfile.F_LANGUAGE], target)) return OnboardingResult.Saved(null, emptyList(), null)
        return append(mapOf(UserProfile.F_LANGUAGE to FieldChange(stored[UserProfile.F_LANGUAGE], target)), emptyList(), clockNowMs())
    }

    /** "Later": marks setup as seen (so it does not pop up again) and changes nothing else. */
    suspend fun skip(): OnboardingResult {
        val now = clockNowMs()
        val stored = ProfileFold.fields(reader.entries())
        if (UserProfile.fromFields(stored).onboarded) return OnboardingResult.Saved(null, emptyList(), null)
        val changes = mapOf(UserProfile.F_ONBOARDED_AT to FieldChange(stored[UserProfile.F_ONBOARDED_AT], JsonPrimitive(now)))
        return append(changes, emptyList(), now)
    }

    private suspend fun append(changes: Map<String, FieldChange>, goals: List<Command>, now: Long): OnboardingResult {
        val cmds = (if (changes.isEmpty()) emptyList() else listOf(SetProfileCommand(changes, listOf(CapSource.USER)))) + goals
        if (cmds.isEmpty()) return OnboardingResult.Saved(null, emptyList(), null)
        val saga = Id.uuidv7(now)
        val outs = eventStore.append(cmds, Actor.USER, sagaId = saga)
        val ids = outs.map { o ->
            when (o) {
                is AppendOutcome.Applied -> o.event.id
                is AppendOutcome.Conflict -> return OnboardingResult.Rejected("conflict")
                is AppendOutcome.Refused -> return OnboardingResult.Rejected(o.reason)
            }
        }
        return if (changes.isEmpty()) OnboardingResult.Saved(null, ids, saga) else OnboardingResult.Saved(ids.first(), ids.drop(1), saga)
    }

    private fun diff(stored: Map<String, JsonElement?>, target: Map<String, JsonElement>): Map<String, FieldChange> =
        target.filter { (k, v) -> !same(stored[k], v) }.mapValues { (k, v) -> FieldChange(stored[k], v) }

    private fun same(a: JsonElement?, b: JsonElement?): Boolean {
        val x = a.takeUnless { it is JsonNull }
        val y = b.takeUnless { it is JsonNull }
        if (x == null || y == null) return x == null && y == null
        return (x as? JsonPrimitive)?.content == (y as? JsonPrimitive)?.content
    }

    private fun goalCommands(goals: List<StarterGoal>, now: Long): List<Command> {
        val existing = database.goalsQueries.selectVisibleGoals().executeAsList()
            .filter { it.status == STATUS_ACTIVE }.map { it.title.trim().lowercase() }.toMutableSet()
        return goals.map { StarterGoal(it.title.trim().take(MAX_GOAL_TITLE), it.area.trim()) }
            .filter { it.title.isNotEmpty() && existing.add(it.title.lowercase()) }
            .take(MAX_GOALS)
            .map { GoalsCommand.CreateGoal(Id.uuidv7(now), GoalSnapshot(title = it.title, area = it.area), listOf(CapSource.USER)) }
    }

    private fun validate(a: OnboardingAnswers): String? = when {
        a.displayName.trim().length > MAX_NAME -> "name_too_long"
        a.language !in UserProfile.LANGUAGES -> "bad_language"
        a.energyPeak !in UserProfile.PEAKS -> "bad_peak"
        listOf(a.wakeMin, a.sleepMin, a.workStartMin, a.workEndMin).any { it !in 0 until 24 * 60 } -> "bad_time"
        a.workEndMin <= a.workStartMin -> "work_end_before_start"
        a.workDays.any { it !in 1..7 } -> "bad_work_days"
        a.goals.count { it.title.isNotBlank() } > MAX_GOALS -> "too_many_goals"
        else -> null
    }

    companion object {
        const val MAX_GOALS = 3
        const val MAX_NAME = 60
        const val MAX_GOAL_TITLE = 120

        /** Starter templates shown as chips (title, area). */
        val STARTER_GOALS = listOf(
            StarterGoal("Walk 30 minutes a day", "health"),
            StarterGoal("Practice a skill 20 minutes a day", "skills"),
            StarterGoal("Deep work 2 hours on weekdays", "work"),
            StarterGoal("Sleep 7 hours", "health"),
            StarterGoal("Track my spending", "money"),
        )
    }
}
