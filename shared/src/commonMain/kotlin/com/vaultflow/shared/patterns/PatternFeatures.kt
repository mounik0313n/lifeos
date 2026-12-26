package com.vaultflow.shared.patterns

import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkSignalReader
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.health.HealthRoutines
import com.vaultflow.shared.health.HealthService
import com.vaultflow.shared.health.VitalKind
import com.vaultflow.shared.life.AppCategories
import com.vaultflow.shared.life.CoachEngine
import com.vaultflow.shared.life.LifeCapture
import com.vaultflow.shared.life.LifeCaptureIntent
import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.GoalsProjector
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One IST day as plain numbers: the input row of [PatternsEngine]. Built from read models and hot-tier signals only
 * ([PatternFeatureReader]); never written anywhere. Null = no data for that measure that day (not zero).
 */
data class DayFeatures(
    val day: String,
    /** ISO weekday, 1 = Monday … 7 = Sunday. */
    val weekday: Int,
    val sleepMin: Int? = null,
    val steps: Int? = null,
    val workoutMin: Int = 0,
    /** A fitness habit or ideal-week fitness slot was scheduled that day. */
    val workoutPlanned: Boolean = false,
    val dosesTaken: Int = 0,
    val dosesMissed: Int = 0,
    val foodItems: Int = 0,
    /** Meals logged at or after 22:00 IST. */
    val lateMeals: Int = 0,
    /** Fixed calendar events (meetings), minutes. */
    val meetingMin: Int = 0,
    /** Focused work: Desk WorkSensor focus minutes, else done plan task blocks. */
    val deepWorkMin: Int = 0,
    /** IST hour → focused Desk minutes (the WorkSensor timeline; empty on phone-only days). */
    val focusByHour: Map<Int, Int> = emptyMap(),
    /** Social + video + games minutes (phone usage + Desk). */
    val distractingScreenMin: Int = 0,
    /** Screen minutes from 23:00 that evening to 03:00 the next morning (phone + Desk). */
    val lateScreenMin: Int = 0,
    val callsCount: Int = 0,
    val callMin: Int = 0,
    val emailsCount: Int = 0,
    val spendPaise: Long = 0,
    val skillMin: Int = 0,
    /** Mean of the day's 1–5 mood / energy check-ins. */
    val mood: Double? = null,
    val energy: Double? = null,
) {
    /** Any measure recorded at all: the "N of 14 days" counter counts these. */
    val hasData: Boolean
        get() = sleepMin != null || steps != null || workoutMin > 0 || dosesTaken + dosesMissed > 0 || foodItems > 0 ||
            meetingMin > 0 || deepWorkMin > 0 || distractingScreenMin > 0 || lateScreenMin > 0 || callsCount > 0 ||
            emailsCount > 0 || spendPaise > 0 || skillMin > 0 || mood != null || energy != null
}

/**
 * Builds [DayFeatures] rows from the read models (life, plan, fixed events, ledger, health check-ins) and the hot-tier
 * signals (`health.daily`, `usage.apps`, `work.activity`, `call.log`, `email.received`). Read-only. The same code runs on
 * the phone and on Desk over synced data; on Desk the WorkSensor timeline adds [DayFeatures.focusByHour].
 * [coach] supplies the per-area day numbers so Life, Dashboard and Patterns always agree.
 */
class PatternFeatureReader(private val database: VaultFlowDatabase, private val coach: CoachEngine) {
    private val work = database.workQueries
    private val life = database.lifeQueries
    private val vf = database.vaultFlowQueries
    private val goals = database.goalsQueries
    private val workReader = WorkSignalReader(database)

    /** [days] IST days ending at [endDay] (inclusive), oldest first. */
    fun range(endDay: LocalDate, days: Int, nowMs: Long): List<DayFeatures> {
        val from = endDay.minus(DatePeriod(days = days - 1))
        val moods = checkinScores(MedSchedule.dayStartMs(from), MedSchedule.dayStartMs(endDay) + DAY_MS)
        return (0 until days).map { day(from.plus(DatePeriod(days = it)), nowMs, moods) }
    }

    fun day(date: LocalDate, nowMs: Long, scores: Map<String, Pair<List<Int>, List<Int>>> = emptyMap()): DayFeatures {
        val from = MedSchedule.dayStartMs(date)
        val to = from + DAY_MS
        val d = coach.day(date, nowMs)
        val acts = workReader.activitiesBetween(from, to, nowMs)
        val focus = acts.filter { AppCategories.of(WorkBucketing.normalizeApp(it.app), it.title) !in NOT_FOCUS }
        val byHour = focus.groupBy { IstTime.toLocalDateTime(it.bucketStartMs).hour }.mapValues { (_, v) -> v.sumOf { it.seconds } / 60 }.filterValues { it > 0 }
        val doneBlockMin = doneTaskBlockMinutes(date)
        val meetings = vf.selectActiveFixedEventsBetween(from, to).executeAsList()
            .sumOf { ((minOf(it.end_at, to) - maxOf(it.start_at, from)).coerceAtLeast(0L) / MIN).toInt() }
        val lateFrom = from + 23 * HOUR
        val lateTo = to + 3 * HOUR
        val lateScreen = usageMinutesStartingIn(lateFrom, lateTo, nowMs) +
            workReader.activitiesBetween(lateFrom, lateTo, nowMs).sumOf { it.seconds } / 60
        val calls = work.selectSignalsBetween(SignalKinds.CALL_LOG, from, to, nowMs).executeAsList().mapNotNull { obj(it.data_) }
        val connected = calls.filter { (it.long("duration_sec") ?: 0L) > 0L }
        val emails = work.selectSignalsBetween(SignalKinds.EMAIL_RECEIVED, from, to, nowMs).executeAsList().mapNotNull { obj(it.data_) }
        val spend = database.connectorsQueries.sumLedgerBetween("debit", from, to).executeAsOne().total
        val late = life.selectLiveFoodBetween(from, to).executeAsList().count { it.name != FOOD_WATER && IstTime.toLocalDateTime(it.at).hour >= 22 }
        val (mood, energy) = scores[date.toString()] ?: (emptyList<Int>() to emptyList())
        return DayFeatures(
            day = date.toString(),
            weekday = date.dayOfWeek.ordinal + 1,
            sleepMin = d.sleepMin, steps = d.steps,
            workoutMin = d.workoutMin, workoutPlanned = workoutPlanned(date),
            dosesTaken = d.dosesTaken, dosesMissed = d.dosesMissed,
            foodItems = d.foodItems, lateMeals = late,
            meetingMin = meetings,
            deepWorkMin = if (d.focusMin > 0) d.focusMin else doneBlockMin,
            focusByHour = byHour,
            distractingScreenMin = d.screenMinByCategory.filterKeys { it in AppCategories.DISTRACTING }.values.sum(),
            lateScreenMin = lateScreen,
            callsCount = connected.size,
            callMin = ((connected.sumOf { it.long("duration_sec") ?: 0L } + 30) / 60).toInt(),
            emailsCount = emails.sumOf { (it.long("count") ?: 1L).toInt() },
            spendPaise = spend ?: 0L,
            skillMin = d.skillMin,
            mood = mood.takeIf { it.isNotEmpty() }?.average(),
            energy = energy.takeIf { it.isNotEmpty() }?.average(),
        )
    }

    /** IST day → (mood scores, energy scores) from health check-ins and quick logs ("mood 4"). */
    private fun checkinScores(fromMs: Long, toMs: Long): Map<String, Pair<List<Int>, List<Int>>> {
        val h = database.healthQueries
        val checkins = h.selectVisibleHealthRecordsSince(HealthService.KIND_CHECKIN, fromMs).executeAsList().filter { it.at < toMs }
        val vitals = h.selectVisibleHealthRecordsSince(HealthService.KIND_VITAL, fromMs).executeAsList().filter { it.at < toMs }
        fun dayOf(at: Long) = IstTime.toLocalDateTime(at).date.toString()
        val mood = (checkins.filter { it.subkind == HealthRoutines.CHECKIN_EVENING }.mapNotNull { r -> r.v3?.let { dayOf(r.at) to it.toInt() } } +
            vitals.filter { it.subkind == VitalKind.MOOD }.mapNotNull { r -> r.v1?.let { dayOf(r.at) to it.toInt() } }).filter { it.second in 1..5 }
        val energy = (checkins.filter { it.subkind == HealthRoutines.CHECKIN_MORNING }.mapNotNull { r -> r.v2?.let { dayOf(r.at) to it.toInt() } } +
            vitals.filter { it.subkind == VitalKind.ENERGY }.mapNotNull { r -> r.v1?.let { dayOf(r.at) to it.toInt() } }).filter { it.second in 1..5 }
        val days = (mood.map { it.first } + energy.map { it.first }).toSet()
        return days.associateWith { d -> mood.filter { it.first == d }.map { it.second } to energy.filter { it.first == d }.map { it.second } }
    }

    private fun usageMinutesStartingIn(fromMs: Long, toMs: Long, nowMs: Long): Int =
        work.selectSignalsBetween(SignalKinds.USAGE_APPS, fromMs - DAY_MS, toMs, nowMs).executeAsList().mapNotNull { obj(it.data_) }
            .filter { (it.long("window_start") ?: -1L) in fromMs until toMs }
            .sumOf { o -> (o["apps"] as? JsonObject)?.values?.sumOf { ((it as? JsonPrimitive)?.longOrNull ?: 0L).toInt() } ?: 0 }

    private fun doneTaskBlockMinutes(date: LocalDate): Int {
        val progress = goals.selectBlockProgressForDay("plan:$date:%").executeAsList().associateBy { it.block_id }
        return vf.selectActivePlanBlocksForDay(date.toString()).executeAsList()
            .filter { it.kind == DayPlanService.KIND_TASK && progress[it.id]?.status == GoalsProjector.STATUS_DONE }
            .sumOf { ((it.end_at - it.start_at) / MIN).toInt() }
    }

    private fun workoutPlanned(date: LocalDate): Boolean {
        val slot = DayPlanService.slotTemplatesOf(life).any { it.area == SlotTemplates.AREA_FITNESS && it.appliesOn(date) }
        if (slot) return true
        return goals.selectVisibleHabits().executeAsList().any {
            it.status == "active" && HabitSchedule.matches(it.schedule, date) && LifeCapture.parse("${it.title} 30 min") is LifeCaptureIntent.Workout
        }
    }

    private fun obj(json: String): JsonObject? = runCatching { EventCodec.json.parseToJsonElement(json) as JsonObject }.getOrNull()

    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 3_600_000L
        const val DAY_MS = 86_400_000L
        val NOT_FOCUS = AppCategories.DISTRACTING // same rule as CoachEngine.focusMin
    }
}
