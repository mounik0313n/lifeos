package com.vaultflow.shared.health

import com.vaultflow.shared.engines.Rrule
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus

/**
 * Condition-aware reminders the owner can switch on (they are never switched on automatically).
 * Each routine is ONE recurring reminder through the existing reminder engine (Flow D), attached to a
 * `note` item with sensitivity `health` (notes are not ranked in Now; non-normal sensitivity never reaches
 * the Planner context). Ids are deterministic so phone and laptop converge on one reminder per routine.
 */
data class HealthRoutine(
    val key: String,
    val title: String,
    val hour: Int,
    val minute: Int,
    val rrule: String,
    /** Condition keys that make this routine relevant; empty = everyone (companion check-ins). */
    val forConditions: Set<String>,
    /** Vital kind whose log counts as "done" for adherence (null = check-in routine). */
    val vitalKind: String? = null,
    val checkinKind: String? = null,
) {
    val itemId: String get() = "health:routine:$key"
    val reminderId: String get() = "health:rem:$key"
    val time: String get() = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"

    /** First fire time strictly after [nowMs] (IST wall clock). */
    fun firstFireAt(nowMs: Long): Long {
        val today = IstTime.toLocalDateTime(nowMs).date
        val anchor = IstTime.toEpochMs(LocalDateTime(today.minus(DatePeriod(days = 1)), LocalTime(hour, minute)))
        return checkNotNull(Rrule.nextOccurrence(rrule, anchorMs = anchor, nowMs = nowMs)) { "bad rrule $rrule" }
    }
}

object HealthRoutines {
    private const val DAILY = "FREQ=DAILY"

    val ALL: List<HealthRoutine> = listOf(
        HealthRoutine("sugar_fasting", "Fasting sugar check", 7, 0, DAILY, setOf("diabetes", "prediabetes"), vitalKind = VitalKind.SUGAR_FASTING),
        HealthRoutine("sugar_post", "After-lunch sugar check", 14, 30, DAILY, setOf("diabetes"), vitalKind = VitalKind.SUGAR_POST),
        HealthRoutine("bp_morning", "Morning BP log", 7, 30, DAILY, setOf("hypertension"), vitalKind = VitalKind.BP),
        HealthRoutine("bp_evening", "Evening BP log", 19, 0, DAILY, setOf("hypertension", "heart", "kidney"), vitalKind = VitalKind.BP),
        HealthRoutine("weight_weekly", "Weekly weigh-in", 8, 0, "FREQ=WEEKLY;BYDAY=SU", setOf("diabetes", "pcos", "hypothyroid", "hyperthyroid", "hypertension"), vitalKind = VitalKind.WEIGHT),
        HealthRoutine("checkin_morning", "Morning check-in: sleep and energy", 8, 30, DAILY, emptySet(), checkinKind = CHECKIN_MORNING),
        HealthRoutine("checkin_evening", "Evening check-in: how was today?", 21, 30, DAILY, emptySet(), checkinKind = CHECKIN_EVENING),
    )

    const val CHECKIN_MORNING = "morning"
    const val CHECKIN_EVENING = "evening"

    fun byKey(key: String): HealthRoutine? = ALL.firstOrNull { it.key == key }

    /** Routines worth offering for these conditions (companion check-ins are always offered). */
    fun suggestedFor(conditions: Set<String>): List<HealthRoutine> =
        ALL.filter { it.forConditions.isEmpty() || it.forConditions.any { c -> c in conditions } }
}
