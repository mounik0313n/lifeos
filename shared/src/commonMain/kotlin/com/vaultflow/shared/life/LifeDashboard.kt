package com.vaultflow.shared.life

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.minus

/** One Life-screen row: today's status line + 7 values (oldest first) for the sparkline. */
data class LifeRow(val area: String, val label: String, val today: String, val spark: List<Int>, val attention: Boolean = false)

/** A dose slot the user can mark (due now or in the last 24 h, not yet marked). */
data class DoseSlotUi(val medId: String, val label: String, val slotAt: Long, val time: String, val withFood: Boolean)

data class MedUi(val id: String, val label: String, val times: String, val adherence7d: Int?, val left: Int?, val low: Boolean, val active: Boolean)

data class CoachCardUi(val id: String, val kind: String, val title: String, val body: String, val severity: String)

data class LifeScreenModel(
    val rows: List<LifeRow>,
    val dueDoses: List<DoseSlotUi>,
    val meds: List<MedUi>,
    val cards: List<CoachCardUi>,
    val limits: Map<String, Int>,
)

/** Builds the Life screen model from read models only (no writes). */
class LifeDashboard(private val database: VaultFlowDatabase, private val coach: CoachEngine, private val clockNowMs: () -> Long) {
    private val life = database.lifeQueries

    fun build(now: Long = clockNowMs()): LifeScreenModel {
        val today = IstTime.toLocalDateTime(now).date
        val days = coach.week(today, now)
        val d = days.last()
        val (fitWeek, fitTarget) = coach.fitnessWeek(today, now)
        val meds = life.selectLiveMedications().executeAsList().mapNotNull(Med::from)
        val weekFrom = MedSchedule.dayStartMs(today.minus(DatePeriod(days = 6)))
        val statements = life.selectDosesBetween(weekFrom - 86_400_000L, now + 86_400_000L).executeAsList()
        val rows = listOf(
            LifeRow(LifeAreas.HEALTH, "Health",
                listOfNotNull(d.sleepMin?.let { "${it / 60}h${(it % 60).toString().padStart(2, '0')} sleep" }, d.steps?.let { "$it steps" }).joinToString(" · ").ifEmpty { "No Health Connect data" },
                days.map { it.steps ?: 0 }),
            LifeRow(LifeAreas.FITNESS, "Fitness",
                "${d.workoutMin} min today · ${fitWeek}${fitTarget?.let { "/$it" } ?: ""} min this week", days.map { it.workoutMin },
                attention = fitTarget != null && fitWeek < fitTarget),
            LifeRow(LifeAreas.MEDS, "Meds",
                if (d.dosesScheduled == 0) "No doses today" else "${d.dosesTaken}/${d.dosesScheduled} taken" + if (d.dosesMissed > 0) " · ${d.dosesMissed} not marked" else "",
                days.map { if (it.dosesTaken + it.dosesMissed == 0) 0 else it.dosesTaken * 100 / (it.dosesTaken + it.dosesMissed) },
                attention = d.dosesMissed > 0),
            LifeRow(LifeAreas.WORK, "Work",
                "${d.focusMin} min focus" + (d.planAdherencePct?.let { " · $it% of plan" } ?: "") + " · ${d.contextSwitches} switches", days.map { it.focusMin }),
            LifeRow(LifeAreas.SKILLS, "Skills",
                if (d.skillMin == 0) "Nothing logged today" else d.skillMinBySkill.entries.joinToString(" · ") { "${LifeCapture.display(it.key)} ${it.value} min" },
                days.map { it.skillMin }),
            LifeRow(LifeAreas.WELLBEING, "Wellbeing",
                if (d.screenMin == 0) "No screen-time data" else "${d.screenMin} min screen" + if (d.overLimit.isNotEmpty()) " · over: ${d.overLimit.keys.sorted().joinToString()}" else "",
                days.map { it.screenMin }, attention = d.overLimit.isNotEmpty()),
        )
        val marked = statements.map { it.med_id to it.slot_at }.toSet()
        val due = meds.filter { it.active }.flatMap { m ->
            MedSchedule.slots(m, now - 86_400_000L, now + 60L * 60_000L).filter { (m.id to it) !in marked }
                .map { DoseSlotUi(m.id, m.label, it, hhmm(it), m.withFood) }
        }.sortedBy { it.slotAt }
        val medUis = meds.map { m ->
            val st = statements.filter { it.med_id == m.id }.associate { it.slot_at to it.status }
            val a = MedSchedule.adherence(m, st, weekFrom, now, now)
            val left = MedSchedule.remaining(m, m.pillsSetAt?.let { life.countTakenSince(m.id, it).executeAsOne().toInt() } ?: 0)
            MedUi(m.id, m.label, m.times.joinToString(", ") { MedSchedule.hhmm(it) } + if (m.withFood) " · with food" else "", a.percent, left, m.active && MedSchedule.isLow(m, left), m.active)
        }
        val cards = life.selectOpenCards(20).executeAsList().map { CoachCardUi(it.id, it.kind, it.title, it.body, it.severity) }
        val limits = life.selectAllLimits().executeAsList().mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()
        return LifeScreenModel(rows, due, medUis, cards, limits)
    }

    private fun hhmm(ms: Long) = IstTime.toLocalDateTime(ms).let { "${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }
}
