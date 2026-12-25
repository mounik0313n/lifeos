package com.vaultflow.shared.companion

import com.vaultflow.shared.health.HealthMath
import com.vaultflow.shared.health.HealthRoutine
import com.vaultflow.shared.health.HealthRoutines
import com.vaultflow.shared.health.VitalKind
import kotlin.math.roundToInt

/** Which daily check-in card is due now (null = none). Morning 05:00–11:59, evening 18:00–23:59 IST. */
enum class CheckinDue { MORNING, EVENING }

object CheckinCards {
    fun due(istHour: Int, hasMorningToday: Boolean, hasEveningToday: Boolean): CheckinDue? = when {
        istHour in 5..11 && !hasMorningToday -> CheckinDue.MORNING
        istHour in 18..23 && !hasEveningToday -> CheckinDue.EVENING
        else -> null
    }

    fun prompt(due: CheckinDue): String = when (due) {
        CheckinDue.MORNING -> "Good morning. How did you sleep, and how's your energy?"
        CheckinDue.EVENING -> "How was today? One tap for mood, one line if you like."
    }
}

/** Where a number came from. Only [USER] numbers may be handed to an LLM phraser (§5 USER provenance). */
enum class FactSource { USER, SENSOR }

/** One number the weekly summary is built from. */
data class CompanionFact(val key: String, val value: Double, val source: FactSource)

data class RoutineAdherence(val routine: HealthRoutine, val daysDone: Int, val days: Int)

/** Inputs for one 7-day window (all already aggregated from read models; no raw text, no journal lines). */
data class WeekInputs(
    val days: Int = 7,
    val morningCheckins: Int,
    val eveningCheckins: Int,
    /** Check-in sleep quality 1–5 (USER). */
    val sleepQuality: List<Int>,
    val energy: List<Int>,
    val mood: List<Int>,
    val vitalsLogged: Map<String, Int>,
    val flagsRaised: Int,
    val adherence: List<RoutineAdherence>,
    /** Health Connect (SENSOR provenance): average minutes of sleep and steps, when connected. */
    val sensorSleepMin: Long? = null,
    val sensorSteps: Long? = null,
)

data class WeeklySummary(
    val headline: String,
    val lines: List<String>,
    val facts: List<CompanionFact>,
)

/**
 * Optional LLM phrasing (the companion may phrase text) — the boundary is a plain function of USER numbers.
 * Not wired to a model in this round (the brain package is owned by the brain agent); the deterministic text is used.
 */
fun interface CompanionPhraser {
    /** [facts] are USER provenance only; return null to keep the deterministic text. */
    fun phrase(facts: List<CompanionFact>): String?
}

/**
 * Gentle, deterministic weekly "how you're doing". Never diagnoses, never compares with other people,
 * never mentions journal text. Missing data is named neutrally ("no check-ins yet") rather than scolded.
 */
object WeeklyCompanion {
    fun summarize(w: WeekInputs, phraser: CompanionPhraser? = null): WeeklySummary {
        val facts = buildList {
            add(CompanionFact("checkins.morning", w.morningCheckins.toDouble(), FactSource.USER))
            add(CompanionFact("checkins.evening", w.eveningCheckins.toDouble(), FactSource.USER))
            avg(w.sleepQuality)?.let { add(CompanionFact("sleep.quality.avg", it, FactSource.USER)) }
            avg(w.energy)?.let { add(CompanionFact("energy.avg", it, FactSource.USER)) }
            avg(w.mood)?.let { add(CompanionFact("mood.avg", it, FactSource.USER)) }
            for ((k, n) in w.vitalsLogged.toSortedMapCompat()) add(CompanionFact("vitals.$k", n.toDouble(), FactSource.USER))
            add(CompanionFact("flags", w.flagsRaised.toDouble(), FactSource.USER))
            for (a in w.adherence) add(CompanionFact("routine.${a.routine.key}", a.daysDone.toDouble(), FactSource.USER))
            w.sensorSleepMin?.let { add(CompanionFact("sensor.sleepMin.avg", it.toDouble(), FactSource.SENSOR)) }
            w.sensorSteps?.let { add(CompanionFact("sensor.steps.avg", it.toDouble(), FactSource.SENSOR)) }
        }
        val lines = mutableListOf<String>()
        val checkins = w.morningCheckins + w.eveningCheckins
        lines += if (checkins == 0) "No check-ins this week yet — one tap in the morning is enough to start."
        else "You checked in $checkins time${if (checkins == 1) "" else "s"} (${w.morningCheckins} mornings, ${w.eveningCheckins} evenings)."
        avg(w.sleepQuality)?.let { lines += "Sleep felt ${quality(it)} on average (${one(it)}/5)." }
        w.sensorSleepMin?.let { lines += "Health Connect: about ${hm(it)} of sleep a night." }
        avg(w.energy)?.let { lines += "Energy averaged ${one(it)}/5." }
        avg(w.mood)?.let { m ->
            lines += "Mood averaged ${one(m)}/5" + if (m < 2.5) " — a heavier week. Be kind to yourself; talking to someone you trust can help." else "."
        }
        w.sensorSteps?.let { lines += "Steps: about ${HealthMath.fmtInt(it.toInt())} a day." }
        for (a in w.adherence) lines += "${a.routine.title}: ${a.daysDone} of ${a.days} ${if (a.routine.rrule.contains("WEEKLY")) "weeks" else "days"}."
        val logged = w.vitalsLogged.filterValues { it > 0 }
        if (logged.isNotEmpty()) lines += "Logged: " + logged.toSortedMapCompat().entries.joinToString(", ") { "${VitalKind.label(it.key).lowercase()} ×${it.value}" } + "."
        if (w.flagsRaised > 0) lines += "${w.flagsRaised} reading${if (w.flagsRaised == 1) " was" else "s were"} outside your range — worth mentioning at your next doctor visit."
        val headline = phraser?.phrase(facts.filter { it.source == FactSource.USER })?.take(240)
            ?: when {
                checkins == 0 && logged.isEmpty() -> "A quiet week — start with one check-in tomorrow."
                avg(w.mood)?.let { it < 2.5 } == true -> "A harder week. Small steps count."
                checkins >= w.days -> "Steady week — you kept showing up."
                else -> "Here's your week, gently."
            }
        return WeeklySummary(headline, lines, facts)
    }

    fun adherence(routine: HealthRoutine, daysWithLog: Set<String>, days: List<String>): RoutineAdherence {
        val weekly = routine.rrule.contains("WEEKLY")
        val window = if (weekly) 1 else days.size
        val done = if (weekly) (if (daysWithLog.any { it in days }) 1 else 0) else days.count { it in daysWithLog }
        return RoutineAdherence(routine, done, window)
    }

    private fun avg(xs: List<Int>): Double? = if (xs.isEmpty()) null else xs.sum().toDouble() / xs.size
    private fun one(v: Double): String = ((v * 10).roundToInt() / 10.0).toString()
    private fun quality(v: Double): String = when {
        v >= 4.0 -> "restful"
        v >= 3.0 -> "okay"
        else -> "light"
    }
    private fun hm(min: Long): String = "${min / 60}h ${(min % 60).toString().padStart(2, '0')}m"
    private fun <V> Map<String, V>.toSortedMapCompat(): Map<String, V> = entries.sortedBy { it.key }.associate { it.key to it.value }

    /** Routines that are on, for adherence. */
    fun enabledRoutines(keys: Set<String>): List<HealthRoutine> = HealthRoutines.ALL.filter { it.key in keys }
}
