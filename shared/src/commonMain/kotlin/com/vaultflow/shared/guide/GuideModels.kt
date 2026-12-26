package com.vaultflow.shared.guide

import com.vaultflow.shared.model.CapSource

/*
 * GUIDE (docs/plans/guide-agentic.md): "what should I do now?" for the whole day, deterministic and explainable.
 * Everything in this file is plain data. Labels are ALWAYS provenance-safe ([GuideText.safeLabel]): an item whose
 * caps are not entirely USER is shown as a `[from note]`-style marker, never by its (untrusted) title.
 */

/** Open task as the guide sees it. [label] is provenance-safe. */
data class GuideTask(
    val id: String,
    val label: String,
    val dueAtMs: Long?,
    val priority: Int = 0,
    val estimateMin: Int? = null,
    val energyNeed: Int? = null,
    val area: String? = null,
    val updatedAtMs: Long = 0L,
    val trusted: Boolean = true,
    /** Pinned for today in last night's Close the day (top 3). */
    val pinned: Boolean = false,
)

/** Today's plan block (task or habit). [status]: planned | started | done | skipped. */
data class GuideBlock(
    val id: String,
    val itemId: String?,
    val label: String,
    val kind: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val status: String = "planned",
    val locked: Boolean = false,
)

/** Fixed event / calendar meeting. */
data class GuideMeeting(val id: String, val label: String, val startAtMs: Long, val endAtMs: Long)

/** A medication dose (from the meds lane via [GuideMedsPort]). */
data class GuideMedDose(val id: String, val label: String, val dueAtMs: Long, val taken: Boolean = false)

/** An active habit scheduled for today. */
data class GuideHabit(val id: String, val label: String, val durationMin: Int, val doneToday: Boolean, val plannedToday: Boolean)

/** A time-slot template instance for today (from the life lane via [GuideTimeSlotsPort]), e.g. "Gym 07:00-08:00". */
data class GuideTimeSlot(val id: String, val label: String, val area: String, val startAtMs: Long, val endAtMs: Long)

/** Daily skill practice (from the skills lane via [GuideSkillsPort]). */
data class GuideSkillPractice(val id: String, val label: String, val targetMin: Int, val doneMin: Int)

/** Numbers only (sensor / connector aggregates). Null = no data, never "zero". */
data class GuideWellbeing(
    val sleepMin: Long? = null,
    val steps: Long? = null,
    val screenMin: Long? = null,
    val energy: Int? = null,
    val workMin: Int? = null,
    val afterHoursWorkMin: Int? = null,
    val minutesSinceBreak: Int? = null,
    val longestRunMin: Int? = null,
    val isWeekend: Boolean = false,
    val onBreakUntilMs: Long? = null,
)

/** Owner-facing guide switches. Persisted device-locally as `local_nudge_mutes` keys (see [GuideSettingsKeys]). */
data class GuideSettings(
    val morning: Boolean = true,
    val midday: Boolean = true,
    val shutdown: Boolean = true,
    val weekly: Boolean = true,
    val protectEvening: Boolean = true,
    val workTargetMin: Int = 8 * 60,
    val screenTargetMin: Int = 3 * 60,
    val breakEveryMin: Int = 90,
    val sleepTargetMin: Int = 7 * 60,
    val stepsTarget: Int = 7_000,
) {
    fun enabled(r: GuideRoutine): Boolean = when (r) {
        GuideRoutine.MORNING -> morning
        GuideRoutine.MIDDAY -> midday
        GuideRoutine.SHUTDOWN -> shutdown
        GuideRoutine.WEEKLY -> weekly
    }
}

object GuideSettingsKeys {
    fun routineOff(r: GuideRoutine) = "guide.off.${r.id}"
    const val PROTECT_EVENING_OFF = "guide.off.protect_evening"

    fun fromMutes(keys: Set<String>): GuideSettings = GuideSettings(
        morning = routineOff(GuideRoutine.MORNING) !in keys,
        midday = routineOff(GuideRoutine.MIDDAY) !in keys,
        shutdown = routineOff(GuideRoutine.SHUTDOWN) !in keys,
        weekly = routineOff(GuideRoutine.WEEKLY) !in keys,
        protectEvening = PROTECT_EVENING_OFF !in keys,
    )
}

/** Everything the deterministic engines read. Built by [GuideSnapshotReader] from read models + ports. */
data class GuideSnapshot(
    val nowMs: Long,
    val dayStartMs: Long,
    val shutdownMs: Long,
    val tasks: List<GuideTask> = emptyList(),
    val blocks: List<GuideBlock> = emptyList(),
    val meetings: List<GuideMeeting> = emptyList(),
    val meds: List<GuideMedDose> = emptyList(),
    val habits: List<GuideHabit> = emptyList(),
    val slots: List<GuideTimeSlot> = emptyList(),
    val skills: List<GuideSkillPractice> = emptyList(),
    val wellbeing: GuideWellbeing = GuideWellbeing(),
    val pendingApprovals: Int = 0,
    val settings: GuideSettings = GuideSettings(),
    /** "Work anyway" tapped for this evening: protect-evening does not demote work. */
    val eveningForced: Boolean = false,
    /** Action keys snoozed by the owner (in-memory UX state). */
    val snoozed: Set<String> = emptySet(),
    /** Personal-patterns why-hint for the primary action (null = none relevant now). */
    val patternHint: GuidePatternHint? = null,
)

enum class GuideKind { MEETING_NOW, MEETING_PREP, MED, BLOCK, TASK, BREAK, SHUTDOWN, REST, SCREEN, HABIT, SLOT, SKILL, APPROVALS, CLEAR }

/** One-tap actions. Each maps to an EXISTING intent / command (see GuideIntents.kt). */
enum class GuideButton(val label: String) {
    START("Start"),
    DONE("Done"),
    SNOOZE("Snooze 30m"),
    MOVE_TOMORROW("Move to tomorrow"),
    BREAK("Take a 10-min break"),
    TAKEN("Taken"),
    OPEN_APPROVALS("Review approvals"),
    OPEN_PLAN("Open Plan"),
    WORK_ANYWAY("Work anyway"),
    CLOSE_OUT("Close the day"),
}

data class GuideAction(
    /** Stable key, e.g. `task:<id>`, `block:<id>`, `break`. */
    val key: String,
    val kind: GuideKind,
    val label: String,
    val why: String,
    val score: Int,
    val itemId: String? = null,
    val blockId: String? = null,
    val refId: String? = null,
    val buttons: List<GuideButton> = emptyList(),
)

data class GuideRanking(val primary: GuideAction, val alternatives: List<GuideAction>, val all: List<GuideAction>)

enum class GuideRoutine(val id: String, val title: String) {
    MORNING("morning", "Good morning"),
    MIDDAY("midday", "Midday check"),
    SHUTDOWN("shutdown", "Close the day"),
    WEEKLY("weekly", "Weekly review"),
    ;

    val ruleId: String get() = "guide.$id"
}

// ---------------------------------------------------------------- ports owned by other lanes

/** Meds lane (life lane). Default: no meds. */
interface GuideMedsPort {
    fun dosesToday(nowMs: Long): List<GuideMedDoseSource>
    suspend fun markTaken(doseId: String, nowMs: Long): Boolean
}

/** Skills lane. Default: none. */
interface GuideSkillsPort {
    fun practiceToday(nowMs: Long): List<GuideSkillSource>
}

/** Life lane time-slot templates. Default: none. */
interface GuideTimeSlotsPort {
    fun slotsToday(nowMs: Long): List<GuideTimeSlotSource>
}

/** Raw port rows carry their caps; [GuideSnapshotReader] turns them into provenance-safe labels. */
data class GuideMedDoseSource(val id: String, val name: String, val dueAtMs: Long, val taken: Boolean, val caps: List<CapSource> = listOf(CapSource.USER))
data class GuideSkillSource(val id: String, val name: String, val targetMin: Int, val doneMin: Int, val caps: List<CapSource> = listOf(CapSource.USER))
data class GuideTimeSlotSource(val id: String, val title: String, val area: String, val startAtMs: Long, val endAtMs: Long, val caps: List<CapSource> = listOf(CapSource.USER))

object NoGuideMeds : GuideMedsPort {
    override fun dosesToday(nowMs: Long): List<GuideMedDoseSource> = emptyList()
    override suspend fun markTaken(doseId: String, nowMs: Long): Boolean = false
}

object NoGuideSkills : GuideSkillsPort {
    override fun practiceToday(nowMs: Long): List<GuideSkillSource> = emptyList()
}

object NoGuideTimeSlots : GuideTimeSlotsPort {
    override fun slotsToday(nowMs: Long): List<GuideTimeSlotSource> = emptyList()
}

/**
 * Personal patterns lane: the top visible insight as a short why-hint, ONLY when it is relevant right now
 * (e.g. the deep-work peak hour). Built from code templates + numbers, never from untrusted text. Default: none.
 */
fun interface GuidePatternsPort {
    fun hint(nowMs: Long): GuidePatternHint?
}

/** Appended to the primary action's why when the primary's kind is in [kinds]. */
data class GuidePatternHint(val insightId: String, val kinds: Set<GuideKind>, val why: String)

object NoGuidePatterns : GuidePatternsPort {
    override fun hint(nowMs: Long): GuidePatternHint? = null
}

/** Composition-root seam for the other lanes (wired at merge; defaults are no-ops). */
data class GuidePorts(
    val meds: GuideMedsPort = NoGuideMeds,
    val skills: GuideSkillsPort = NoGuideSkills,
    val slots: GuideTimeSlotsPort = NoGuideTimeSlots,
    val patterns: GuidePatternsPort = NoGuidePatterns,
)

/** Dashboard lane reads the daily work-life score through this. */
interface WorkLifeScoreSource {
    fun workLifeToday(nowMs: Long): WorkLifeScoreView
}

// ---------------------------------------------------------------- text helpers

object GuideText {
    /** Title when every cap is USER, otherwise a marker + generic noun (untrusted text never reaches guide output). */
    fun safeLabel(title: String, caps: List<CapSource>, noun: String = "item"): String {
        if (CapSource.isTrustedOnly(caps)) return title.trim().replace('\n', ' ').take(MAX_LABEL).ifEmpty { "(untitled)" }
        return "${marker(caps)} $noun"
    }

    fun marker(caps: List<CapSource>): String {
        val tags = caps.map { it.tag }
        return when {
            tags.any { it.startsWith("NOTIF:") } -> "[from notification]"
            tags.any { it == "OCR" } -> "[from scan]"
            tags.any { it.endsWith("calendar") } -> "[from calendar]"
            else -> "[from note]"
        }
    }

    /** `90` → `1h 30m`, `45` → `45m`. */
    fun dur(min: Long): String = when {
        min >= 60 -> "${min / 60}h" + if (min % 60 != 0L) " ${(min % 60).toString().padStart(2, '0')}m" else ""
        else -> "${min}m"
    }

    const val MAX_LABEL = 80
}
