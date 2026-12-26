package com.vaultflow.shared.health

import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.events.LIFE_LOG_FITNESS
import com.vaultflow.shared.life.DoseSlotUi
import com.vaultflow.shared.life.LifeCapture
import com.vaultflow.shared.life.MedSchedule
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.ui.kit.ChartMath
import com.vaultflow.shared.ui.kit.Period
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** One IST day on the health dashboard. Sensor numbers are null when Health Connect has no row for the day. */
data class HealthDayStat(
    val day: String,
    val steps: Long? = null,
    val sleepMin: Long? = null,
    val restingHr: Long? = null,
    /** Health Connect active minutes, else the minutes the user logged (gym 45 min, walk 20 min). */
    val activeMin: Long? = null,
    val loggedMin: Int = 0,
    val water: Int = 0,
)

/** A recent log line ("08:10 · Walk · 20 min") shown with a check mark. */
data class HealthLogLine(val at: Long, val time: String, val title: String, val detail: String)

/** Everything the top of the health dashboard shows; [days] = the last [DAYS] IST days, oldest first. */
data class HealthDash(
    val days: List<HealthDayStat> = emptyList(),
    /** Logged activity minutes per IST hour today (24 values). */
    val hourlyMin: List<Int> = List(24) { 0 },
    val hasSensor: Boolean = false,
    val stepGoal: Int? = null,
    val sleepGoalH: Double? = null,
    val waterGoal: Int? = null,
    val dueDoses: List<DoseSlotUi> = emptyList(),
    val recent: List<HealthLogLine> = emptyList(),
) {
    companion object {
        const val DAYS = 30
        /** Daily activity goal used when there is no step data and no fitness target (WHO: 150 min / week ≈ 30 min on 5 days). */
        const val DEFAULT_ACTIVE_GOAL_MIN = 30
    }
}

/** Ring + tiles numbers for one period (averages per day for Week / Month; today for Day). */
data class HealthPeriodSummary(
    val steps: Double?,
    val activeMin: Double?,
    val sleepMin: Double?,
    val restingHr: Double?,
    val water: Double?,
    val daysWithData: Int,
)

object HealthDashMath {
    /** The last [period].days entries of [days] (oldest first). */
    fun window(days: List<HealthDayStat>, period: Period): List<HealthDayStat> = days.takeLast(period.days)

    fun summarize(days: List<HealthDayStat>, period: Period): HealthPeriodSummary {
        val w = window(days, period)
        fun avg(f: (HealthDayStat) -> Number?) = ChartMath.avg(w.map(f))
        return HealthPeriodSummary(
            steps = avg { it.steps },
            activeMin = ChartMath.avg(w.map { it.activeMin ?: it.loggedMin.takeIf { m -> m > 0 }?.toLong() }),
            sleepMin = avg { it.sleepMin },
            restingHr = avg { it.restingHr },
            water = if (period == Period.DAY) w.lastOrNull()?.water?.toDouble() else ChartMath.avg(w.map { it.water.takeIf { n -> n > 0 } }),
            daysWithData = w.count { it.steps != null || it.sleepMin != null || it.loggedMin > 0 || it.water > 0 },
        )
    }

    /** Sums timestamped [minutes] into 24 IST hours of [day]. */
    fun hourly(entries: List<Pair<Long, Int>>, day: LocalDate): List<Int> {
        val out = IntArray(24)
        for ((at, min) in entries) {
            val t = IstTime.toLocalDateTime(at)
            if (t.date == day) out[t.hour] += min
        }
        return out.toList()
    }

    /** Sums timestamped values into the [count] IST days ending [endDay] (oldest first). */
    fun daily(entries: List<Pair<Long, Int>>, endDay: LocalDate, count: Int): List<Int> {
        val first = endDay.minus(DatePeriod(days = count - 1))
        val out = IntArray(count)
        for ((at, v) in entries) {
            val d = IstTime.toLocalDateTime(at).date
            val i = (d.toEpochDays() - first.toEpochDays()).toInt()
            if (i in 0 until count) out[i] += v
        }
        return out.toList()
    }
}

/** Builds [HealthDash] from read models only (signals, life logs, food logs, medications). Never writes. */
class HealthDashboardReader(private val database: VaultFlowDatabase, private val eventStore: com.vaultflow.shared.store.EventStore) {
    private val life = database.lifeQueries

    fun build(nowMs: Long, profile: HealthProfile, vitals: List<HealthRecordView>): HealthDash {
        val today = IstTime.toLocalDateTime(nowMs).date
        val first = today.minus(DatePeriod(days = HealthDash.DAYS - 1))
        val fromMs = MedSchedule.dayStartMs(first)
        val toMs = MedSchedule.dayStartMs(today.plus(DatePeriod(days = 1)))
        val sensor = runCatching { HealthDailyReader(database).range(first, today, nowMs) }.getOrDefault(emptyList()).associateBy { it.day }
        val fit = life.selectLiveLogsBetween(LIFE_LOG_FITNESS, fromMs, toMs).executeAsList()
        val food = life.selectLiveFoodBetween(fromMs, toMs).executeAsList()
        val water = food.filter { it.name == FOOD_WATER }
        val logged = HealthDashMath.daily(fit.map { it.at to it.minutes.toInt() }, today, HealthDash.DAYS)
        val glasses = HealthDashMath.daily(water.map { it.at to it.qty.toInt() }, today, HealthDash.DAYS)
        val sleep = com.vaultflow.shared.sleep.SleepReadModel(database) // tracked nights fill days without a Health Connect total
        val days = (0 until HealthDash.DAYS).map { i ->
            val d = first.plus(DatePeriod(days = i)).toString()
            val s = sensor[d]
            HealthDayStat(d, s?.steps, sleep.preferredMinutes(d, s?.sleepMin), s?.restingHr, s?.activeMin, logged[i], glasses[i])
        }
        val dayStart = MedSchedule.dayStartMs(today)
        val recent = buildList {
            for (f in fit.filter { it.at >= dayStart }) add(HealthLogLine(f.at, hhmm(f.at), LifeCapture.display(f.log_key), "${f.minutes} min"))
            for (w in water.filter { it.at >= dayStart }) add(HealthLogLine(w.at, hhmm(w.at), "Water", "${w.qty.toInt()} glass" + if (w.qty.toInt() == 1) "" else "es"))
            for (v in vitals.filter { it.at >= dayStart - 86_400_000L }) v.reading()?.let { add(HealthLogLine(v.at, hhmm(v.at), VitalKind.label(v.subkind), it.display())) }
        }.sortedByDescending { it.at }.take(8)
        val waterGoal = life.selectAllLimits().executeAsList().firstOrNull { it.category == LifeCommand.TARGET_WATER }?.limit_min?.toInt()
        return HealthDash(
            days = days,
            hourlyMin = HealthDashMath.hourly(fit.map { it.at to it.minutes.toInt() }, today),
            hasSensor = sensor.isNotEmpty() || days.any { it.sleepMin != null },
            stepGoal = profile.targetSteps,
            sleepGoalH = profile.targetSleepH,
            waterGoal = waterGoal,
            dueDoses = runCatching { dueDoses(nowMs) }.getOrDefault(emptyList()),
            recent = recent,
        )
    }

    private fun dueDoses(now: Long): List<DoseSlotUi> {
        val coach = com.vaultflow.shared.life.CoachEngine(database, eventStore, { now })
        return com.vaultflow.shared.life.LifeDashboard(database, coach, { now }).dueDoses(now)
    }

    private fun hhmm(ms: Long) = IstTime.toLocalDateTime(ms).let { "${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }
}
