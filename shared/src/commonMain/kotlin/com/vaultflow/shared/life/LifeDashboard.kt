package com.vaultflow.shared.life

import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.LocalDate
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
    val food: FoodTodayUi = FoodTodayUi(),
    val templates: List<SlotTemplateUi> = emptyList(),
    /** Life hub bento (goals, habits, health ring, sleep, skills, work); null = not built (tests, old callers). */
    val bento: LifeBentoModel? = null,
)

/** Today's food log (kcal / protein are offline ESTIMATES) and optional daily targets. */
data class FoodTodayUi(
    val kcal: Int = 0,
    val proteinG: Int = 0,
    val water: Int = 0,
    val kcalTarget: Int? = null,
    val proteinTarget: Int? = null,
    val waterTarget: Int? = null,
    val items: List<FoodItemUi> = emptyList(),
)

data class FoodItemUi(val meal: String, val name: String, val qty: String, val kcal: Int, val proteinG: Int, val time: String)

data class SlotTemplateUi(val id: String, val label: String, val area: String, val days: String, val time: String)

/** Builds the Life screen model from read models only (no writes). */
class LifeDashboard(private val database: VaultFlowDatabase, private val coach: CoachEngine, private val clockNowMs: () -> Long, private val bento: LifeBentoBuilder? = null) {
    private val life = database.lifeQueries

    fun build(now: Long = clockNowMs()): LifeScreenModel {
        val today = IstTime.toLocalDateTime(now).date
        val days = coach.week(today, now)
        val meds = life.selectLiveMedications().executeAsList().mapNotNull(Med::from)
        val weekFrom = MedSchedule.dayStartMs(today.minus(DatePeriod(days = 6)))
        val statements = life.selectDosesBetween(weekFrom - 86_400_000L, now + 86_400_000L).executeAsList()
        val rows = areaRows(days, today, now)
        val due = dueDoses(now, meds, statements)
        val medUis = meds.map { m ->
            val st = statements.filter { it.med_id == m.id }.associate { it.slot_at to it.status }
            val a = MedSchedule.adherence(m, st, weekFrom, now, now)
            val left = MedSchedule.remaining(m, m.pillsSetAt?.let { life.countTakenSince(m.id, it).executeAsOne().toInt() } ?: 0)
            MedUi(m.id, m.label, m.times.joinToString(", ") { MedSchedule.hhmm(it) } + if (m.withFood) " · with food" else "", a.percent, left, m.active && MedSchedule.isLow(m, left), m.active)
        }
        val cards = life.selectOpenCards(20).executeAsList().map { CoachCardUi(it.id, it.kind, it.title, it.body, it.severity) }
        val limits = life.selectAllLimits().executeAsList().filterNot { it.category.startsWith(LifeCommand.TARGET_PREFIX) }.mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()
        val bentoModel = bento?.let { b -> runCatching { b.build(days, tasksToday(today), now) }.getOrNull() } // display-only
        return LifeScreenModel(rows, due, medUis, cards, limits, foodToday(today), templates(), bentoModel)
    }

    /** One row per area: today's line + one value per day of [days] for the sparkline. */
    fun areaRows(days: List<LifeDay>, today: LocalDate, now: Long): List<LifeRow> {
        val d = days.last()
        val (fitWeek, fitTarget) = coach.fitnessWeek(today, now)
        return listOf(
            LifeRow(LifeAreas.HEALTH, "Health",
                listOfNotNull(d.sleepMin?.let { "${it / 60}h ${it % 60}m sleep" }, d.steps?.let { "${grouped(it)} steps" }).joinToString(" · ").ifEmpty { "No Health Connect data" },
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
    }

    /** 7877 → "7,877" (device pass 2026-12-26: the big number above already used the grouped form). */
    private fun grouped(n: Int): String = n.toString().reversed().chunked(3).joinToString(",").reversed()

    /** Dose slots due now or in the last 24 h that are not marked yet (Life screen + Health dashboard). */
    fun dueDoses(now: Long = clockNowMs()): List<DoseSlotUi> = dueDoses(
        now,
        life.selectLiveMedications().executeAsList().mapNotNull(Med::from),
        life.selectDosesBetween(now - 2 * 86_400_000L, now + 86_400_000L).executeAsList(),
    )

    private fun dueDoses(now: Long, meds: List<Med>, statements: List<com.vaultflow.shared.store.Med_doses>): List<DoseSlotUi> {
        val marked = statements.map { it.med_id to it.slot_at }.toSet()
        return meds.filter { it.active }.flatMap { m ->
            MedSchedule.slots(m, now - 86_400_000L, now + 60L * 60_000L).filter { (m.id to it) !in marked }
                .map { DoseSlotUi(m.id, m.label, it, hhmm(it), m.withFood) }
        }.sortedBy { it.slotAt }
    }

    fun foodToday(day: LocalDate): FoodTodayUi {
        val from = MedSchedule.dayStartMs(day)
        val rows = life.selectLiveFoodBetween(from, from + 86_400_000L).executeAsList()
        val meals = rows.filter { it.name != FOOD_WATER }
        val t = targets()
        return FoodTodayUi(
            kcal = meals.sumOf { it.kcal.toInt() },
            proteinG = meals.sumOf { it.protein_g }.toInt(),
            water = rows.filter { it.name == FOOD_WATER }.sumOf { it.qty.toInt() },
            kcalTarget = t[LifeCommand.TARGET_KCAL], proteinTarget = t[LifeCommand.TARGET_PROTEIN], waterTarget = t[LifeCommand.TARGET_WATER],
            items = meals.takeLast(12).map {
                FoodItemUi(it.meal, it.name, if (it.qty == kotlin.math.floor(it.qty)) it.qty.toInt().toString() else it.qty.toString(), it.kcal.toInt(), it.protein_g.toInt(), hhmm(it.at))
            },
        )
    }

    fun templates(): List<SlotTemplateUi> = life.selectLiveSlotTemplates().executeAsList().map {
        SlotTemplateUi(it.id, it.label, it.area, SlotTemplates.daysLabel(it.days.split(",")), "${SlotTemplates.hhmm(it.start_min.toInt())}–${SlotTemplates.hhmm(it.end_min.toInt())}")
    }

    private fun targets(): Map<String, Int> =
        life.selectAllLimits().executeAsList().filter { it.category.startsWith(LifeCommand.TARGET_PREFIX) }
            .mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()

    /** Wave 2 Dashboard: the last 7 days per area + today's screen time vs limits (read models only). */
    fun insights(now: Long = clockNowMs(), count: Int = 7): DashboardModel {
        val today = IstTime.toLocalDateTime(now).date
        val days = coach.range(today, count, now)
        val dates = (days.size - 1 downTo 0).map { today.minus(DatePeriod(days = it)) }
        val d = days.last()
        val limits = life.selectAllLimits().executeAsList().filterNot { it.category.startsWith(LifeCommand.TARGET_PREFIX) }
            .mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()
        val social = setOf(AppCategories.SOCIAL, AppCategories.VIDEO, AppCategories.MESSAGING)
        val areaWeek = days.map { x ->
            AreaMinutes(
                work = x.focusMin, fitness = x.workoutMin, skills = x.skillMin,
                social = x.screenMinByCategory.filterKeys { it in social }.values.sum(),
                other = x.screenMinByCategory.filterKeys { it !in social }.values.sum(),
            )
        }
        val screen = (d.screenMinByCategory.keys + limits.keys).distinct()
            .map { ScreenUi(it, d.screenMinByCategory[it] ?: 0, limits[it]) }
            .sortedWith(compareByDescending<ScreenUi> { it.minutes }.thenBy { it.category })
        val dosesDue = days.sumOf { it.dosesTaken + it.dosesMissed }
        val t = targets()
        return DashboardModel(
            dayLabels = dates.map { SlotTemplates.code(it.dayOfWeek).lowercase().replaceFirstChar { c -> c.uppercase() } },
            areaWeek = areaWeek,
            sleepMin = days.map { it.sleepMin }, steps = days.map { it.steps }, restingHr = days.map { it.restingHr },
            screenToday = screen,
            medPctWeek = if (dosesDue == 0) null else (days.sumOf { it.dosesTaken } * 100 + dosesDue / 2) / dosesDue,
            medDaily = days.map { x -> (x.dosesTaken + x.dosesMissed).takeIf { it > 0 }?.let { x.dosesTaken * 100 / it } },
            focusByProject = days.flatMap { it.focusMinByProject.entries }.groupBy({ it.key }, { it.value })
                .mapValues { it.value.sum() }.entries.filter { it.value > 0 }
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(5).map { it.key to it.value },
            skillsWeek = days.flatMap { it.skillMinBySkill.entries }.groupBy({ it.key }, { it.value })
                .mapValues { it.value.sum() }.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(5).map { LifeCapture.display(it.key) to it.value },
            streaks = coach.habitStreaks(today),
            kcalWeek = days.map { it.kcal }, proteinWeek = days.map { it.proteinG.toInt() },
            kcalTarget = t[LifeCommand.TARGET_KCAL], proteinTarget = t[LifeCommand.TARGET_PROTEIN],
            waterToday = d.waterGlasses, waterTarget = t[LifeCommand.TARGET_WATER],
            slotsKeptWeek = days.sumOf { it.slotsKept }, slotsDueWeek = days.sumOf { it.slotsDue }, slotsMissedToday = d.slotsMissed,
            areas = areaRows(days, today, now),
            tasks = tasksToday(today),
            dates = dates.map { it.toString() },
        )
    }

    /** Today's planned task blocks and how many are done (block progress or the item itself). */
    fun tasksToday(today: LocalDate): Pair<Int, Int> {
        val blocks = database.vaultFlowQueries.selectActivePlanBlocksForDay(today.toString()).executeAsList().filter { it.kind == com.vaultflow.shared.store.DayPlanService.KIND_TASK }
        val progress = database.goalsQueries.selectBlockProgressForDay("plan:$today:%").executeAsList().associateBy { it.block_id }
        val done = blocks.count { b ->
            progress[b.id]?.status == "done" ||
                b.item_id?.let { database.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()?.status == "done" } == true
        }
        return done to blocks.size
    }

    private fun hhmm(ms: Long) = IstTime.toLocalDateTime(ms).let { "${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }
}

/** Minutes per dashboard area for one day (work = focused WorkSensor minutes; social / other = screen time). */
data class AreaMinutes(val work: Int, val fitness: Int, val skills: Int, val social: Int, val other: Int) {
    val total: Int get() = work + fitness + skills + social + other
}

data class ScreenUi(val category: String, val minutes: Int, val limit: Int?)

/** Dashboard model: every list holds 7 values, oldest first (today last). */
data class DashboardModel(
    val dayLabels: List<String>,
    val areaWeek: List<AreaMinutes>,
    val sleepMin: List<Int?>,
    val steps: List<Int?>,
    val restingHr: List<Int?>,
    val screenToday: List<ScreenUi>,
    val medPctWeek: Int?,
    val medDaily: List<Int?>,
    val focusByProject: List<Pair<String, Int>>,
    val skillsWeek: List<Pair<String, Int>>,
    val streaks: List<Pair<String, Int>>,
    val kcalWeek: List<Int>,
    val proteinWeek: List<Int>,
    val kcalTarget: Int?,
    val proteinTarget: Int?,
    val waterToday: Int,
    val waterTarget: Int?,
    val slotsKeptWeek: Int,
    val slotsDueWeek: Int,
    val slotsMissedToday: List<String>,
    /** One row per area (Health, Fitness, Meds, Work, Skills, Wellbeing) over the same days. */
    val areas: List<LifeRow> = emptyList(),
    /** Today's (done, planned) task blocks. */
    val tasks: Pair<Int, Int> = 0 to 0,
    /** ISO days matching [dayLabels]. */
    val dates: List<String> = emptyList(),
)

/**
 * Extra dashboard card from another lane (health profile: BMI / vitals; money: MoneySummary; guide:
 * work-life score). Plain numbers/text only, built from read models; [openId] = tab name or destination id.
 */
data class DashboardTile(val key: String, val title: String, val value: String, val lines: List<String> = emptyList(), val openId: String? = null, val attention: Boolean = false)

/** Contract the other lanes implement; the default composition passes none (no-op). Must not write state. */
fun interface DashboardFeed {
    fun tiles(nowMs: Long): List<DashboardTile>
}
