package com.vaultflow.shared.engines

/**
 * Owner's planning day profile and default hourly energy curve (1..5).
 * Defaults recorded in `docs/HANDOFF.md` §7 (editable in settings later).
 */
data class DayProfile(
    val dayStartMin: Int = 6 * 60 + 30,   // 06:30 IST
    val dayEndMin: Int = 22 * 60 + 30,    // 22:30 IST
    val maxDeepWorkMin: Int = 240,        // 4h max deep work
    val meetingBufferMin: Int = 10,       // 10m buffer around fixed events
    val slotGranularityMin: Int = 15,     // 15m grid
    val defaultEstimateMin: Int = 30,     // used when a task has no estimate (owner decision 2026-12-25)
) {
    /** Default energy level (1..5) for local IST hour (0..23). */
    fun energyAtHour(hour: Int): Int = when (hour) {
        in 9..11 -> 5   // high 09-12
        in 14..15 -> 2  // dip 14-16
        in 16..18 -> 3  // medium 16-19
        in 6..8 -> 3
        in 12..13 -> 3
        in 19..20 -> 3
        else -> 2
    }
}

data class PlanningGoal(
    val id: String,
    val area: String,
    val title: String,
    val target: String = "",
    val status: String = "active",
)

data class PlanningProject(
    val id: String,
    val goalId: String?,
    val area: String,
    val title: String,
    val status: String = "active",
    val deadlineMs: Long? = null,
)

data class PlanningHabit(
    val id: String,
    val title: String,
    val durationMin: Int = 30,
    val schedule: String = "daily",
)

data class EnergyCheckin(
    val atMs: Long,
    val energy: Int, // 1..5
)

data class FixedEvent(
    val id: String,
    val title: String,
    val startAtMs: Long,
    val endAtMs: Long,
)

data class CandidateTask(
    val id: String,
    val title: String,
    val estimateMin: Int,
    val priority: Int = 0,          // 0..3
    val energyNeed: Int = 3,        // 1..5 (>=4 counts as deep work)
    val dueAtMs: Long? = null,
    val createdAtMs: Long = 0L,
    val goalLinked: Boolean = false,
    val recentlyTouched: Boolean = false,
    val userPinned: Boolean = false,
    /** Item area (work, fitness, ...); lets an ideal-week slot of that area attract the task. */
    val area: String? = null,
)

data class PlannedBlock(
    val id: String,
    val day: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val itemId: String?,
    val kind: String, // "task" | "fixed" | "habit"
    val locked: Boolean = false,
    val reason: String = "",
)

data class NotTodayEntry(
    val itemId: String,
    val reason: String, // "no_capacity" | "energy_mismatch" | "deadline_missed"
)

data class DayPlan(
    val day: String,
    val blocks: List<PlannedBlock>,
    val notToday: List<NotTodayEntry>,
    val totalDeepWorkMin: Int,
    val objectiveScore: Double,
)
