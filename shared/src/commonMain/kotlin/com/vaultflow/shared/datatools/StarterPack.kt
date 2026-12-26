package com.vaultflow.shared.datatools

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.connectors.SignalIds
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.events.FoodLogSnapshot
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.HealthRecordSnapshot
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.health.VitalKind
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.HealthCommand
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.RecordSignalCommand
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.plus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The removable "Starter pack" (owner decision 2026-12-26): a little plausible data so a fresh Saathi does not
 * look empty. Pure: [commands] returns EXISTING commands only (habits, habit ticks, goals, projects, tasks,
 * water logs, energy readings, daily steps/sleep); the caller appends them in one saga. No medication data.
 *
 * How starter rows stay findable and out of the way:
 * - every entity id starts with [ID_PREFIX] and every event carries caps [CAP] (`STARTER`, never `USER`):
 *   the planner context accepts only USER provenance, so starter rows never reach Ask;
 * - PatternsService shows no patterns while starter data is live (they would be statistics over made-up days);
 * - steps/sleep are `health.daily` signals (Irreversible observations): [StarterGate] hides every signal with
 *   source [SOURCE] once no live starter row is left, so "Remove starter data" removes them from every screen.
 * Times are UTC ms; days are IST calendar days ([IstTime]).
 */
object StarterPack {
    const val ID_PREFIX = "starter-"
    const val SOURCE = "starter"
    const val CAP_TAG = "STARTER"
    val CAP = CapSource(CAP_TAG)
    val CAPS = listOf(CAP)

    fun isStarterId(id: String?): Boolean = id != null && id.startsWith(ID_PREFIX)

    /** Counts per kind, for the UI and the debug hooks. */
    data class Counts(
        val habits: Int, val habitTicks: Int, val goals: Int, val projects: Int, val tasks: Int,
        val water: Int, val energy: Int, val healthDays: Int,
    ) {
        val total: Int get() = habits + habitTicks + goals + projects + tasks + water + energy + healthDays
    }

    data class Pack(val commands: List<Command>, val counts: Counts)

    /** Starter data for [today] (IST); [batch] keeps ids of a re-add after a removal distinct. [nowMs] caps "today" times. */
    fun commands(today: LocalDate, batch: String, nowMs: Long): Pack {
        fun id(s: String) = Id("$ID_PREFIX$batch-$s")
        fun day(offset: Int) = today.plus(DatePeriod(days = offset))
        fun at(d: LocalDate, h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(d, LocalTime(h, m)))
        fun pastAt(d: LocalDate, h: Int, m: Int = 0) = minOf(at(d, h, m), nowMs)
        val out = mutableListOf<Command>()

        // 3 habits + ticks this week (so streaks show).
        val habits = listOf(
            Triple(id("habit-water"), HabitSnapshot("Drink water", "daily", "8 glasses", 5), listOf(-1, -2, -4, -5, -6)),
            Triple(id("habit-walk"), HabitSnapshot("Walk 20 min", "daily", "", 20), listOf(-1, -2, -3, -5)),
            Triple(id("habit-read"), HabitSnapshot("Read 10 pages", "daily", "", 15), listOf(-1, -2, -3, -4, -5, -6)),
        )
        var ticks = 0
        for ((hid, snap, done) in habits) {
            out += GoalsCommand.CreateHabit(hid, snap, CAPS)
            for (o in done) {
                out += GoalsCommand.SetHabitCheckin(hid.value, day(o).toString(), before = false, after = true, caps = CAPS); ticks++
            }
        }

        // 2 goals. Progress = share of projects with no open task: walk 2 of 5 (40%), read 1 of 2 (50%).
        val walk = id("goal-walk")
        val read = id("goal-read")
        out += GoalsCommand.CreateGoal(walk, GoalSnapshot("Walk 50 km this month", AREA_FITNESS, "km", "50", "month"), CAPS)
        out += GoalsCommand.CreateGoal(read, GoalSnapshot("Read 2 books", AREA_SKILLS, "books", "2", "month"), CAPS)
        val walkWeeks = (1..5).map { w -> id("project-walk-$w").also { out += GoalsCommand.CreateProject(it, ProjectSnapshot("Week $w · 10 km", walk.value, AREA_FITNESS), CAPS) } }
        val books = (1..2).map { b -> id("project-book-$b").also { out += GoalsCommand.CreateProject(it, ProjectSnapshot("Book $b", read.value, AREA_SKILLS), CAPS) } }

        // 4 tasks: 2 today, 2 tomorrow (they keep weeks 3-5 and book 2 open).
        val tasks = listOf(
            Triple("task-walk-today", ItemSnapshot("task", "Walk 3 km after dinner", area = AREA_FITNESS, projectId = walkWeeks[2].value, estimateMin = 40, dueAt = at(today, 20)), 0),
            Triple("task-read-today", ItemSnapshot("task", "Read chapter 5", area = AREA_SKILLS, projectId = books[1].value, estimateMin = 30, dueAt = at(today, 22)), 0),
            Triple("task-walk-tomorrow", ItemSnapshot("task", "Morning walk 4 km", area = AREA_FITNESS, projectId = walkWeeks[3].value, estimateMin = 45, dueAt = at(day(1), 7, 30)), 1),
            Triple("task-plan-tomorrow", ItemSnapshot("task", "Plan Sunday long walk", area = AREA_FITNESS, projectId = walkWeeks[4].value, estimateMin = 15, dueAt = at(day(1), 18)), 1),
        )
        for ((key, snap, _) in tasks) out += Command.CreateItem(id(key), snap, CAPS)

        // 7 days of water (glasses) and energy (1-5), today included (times capped at now).
        val water = listOf(6, 8, 5, 7, 8, 6, 3)
        val energy = listOf(3, 4, 3, 4, 5, 3, 4)
        for (i in 0 until 7) {
            val d = day(i - 6)
            out += LifeCommand.AddFood(id("water-$d"), FoodLogSnapshot("", FOOD_WATER, water[i].toDouble(), 0, 0.0, pastAt(d, 13)), CAPS)
            out += HealthCommand.AddRecord(id("energy-$d"), HealthRecordSnapshot(HealthService.KIND_VITAL, VitalKind.ENERGY, pastAt(d, 9), v1 = energy[i].toDouble()), CAPS)
        }

        // 7 finished days of steps + sleep (yesterday and the 6 before), stamped late on their own day so any
        // real Health Connect pull (stamped on/after the day) wins as the latest.
        val steps = listOf(6200L, 8400L, 5100L, 9800L, 7300L, 10400L, 6900L)
        val sleep = listOf(410L, 445L, 380L, 470L, 425L, 455L, 400L)
        for (i in 0 until 7) {
            val d = day(i - 7)
            out += RecordSignalCommand(
                signalId = SignalIds.of(SignalKinds.HEALTH_DAILY, "starter|$batch|$d"),
                source = SOURCE,
                kind = SignalKinds.HEALTH_DAILY,
                at = at(d, 23),
                data = buildJsonObject { put("day", d.toString()); put("steps", steps[i]); put("sleep_min", sleep[i]) },
                ttlUntil = nowMs + HealthDailyReader.RETENTION_MS,
                sensitivity = HealthRecordSnapshot.SENSITIVITY_HEALTH,
                caps = CAPS,
            )
        }
        return Pack(out, Counts(habits.size, ticks, 2, walkWeeks.size + books.size, tasks.size, 7, 7, 7))
    }

    private const val AREA_FITNESS = "fitness"
    private const val AREA_SKILLS = "skills"
}
