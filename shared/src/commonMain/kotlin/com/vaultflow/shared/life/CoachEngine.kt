package com.vaultflow.shared.life

import com.vaultflow.shared.connectors.RecordedSignal
import com.vaultflow.shared.connectors.Signal
import com.vaultflow.shared.connectors.SignalIds
import com.vaultflow.shared.connectors.SignalKinds
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.WorkActivity
import com.vaultflow.shared.engines.WorkBucketing
import com.vaultflow.shared.engines.WorkSignalReader
import com.vaultflow.shared.events.CoachCardIssuedPayload
import com.vaultflow.shared.events.LIFE_LOG_FITNESS
import com.vaultflow.shared.events.LIFE_LOG_SKILL
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FOOD_WATER
import com.vaultflow.shared.engines.SlotTemplates
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.rules.CmpOp
import com.vaultflow.shared.rules.Expr
import com.vaultflow.shared.rules.NudgeSpec
import com.vaultflow.shared.rules.Rule
import com.vaultflow.shared.rules.RuleAction
import com.vaultflow.shared.rules.RuleFiring
import com.vaultflow.shared.rules.RuleTrigger
import com.vaultflow.shared.rules.RuleValue
import com.vaultflow.shared.rules.RulesEngine
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.LifeCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One day, per life area, as plain numbers (inputs to cards, dashboard and tests). */
data class LifeDay(
    val day: String,
    val sleepMin: Int?,
    val steps: Int?,
    val dosesScheduled: Int,
    val dosesTaken: Int,
    val dosesMissed: Int,
    val workoutMin: Int,
    val skillMin: Int,
    val skillMinBySkill: Map<String, Int>,
    val focusMin: Int,
    val plannedDeepMin: Int,
    val focusInDeepMin: Int,
    val contextSwitches: Int,
    val focusMinByProject: Map<String, Int>,
    val screenMinByCategory: Map<String, Int>,
    val distractionInDeepMin: Int,
    val overLimit: Map<String, Pair<Int, Int>>,
    // Wave 2: Health Connect resting HR, food (estimates), ideal-week slots.
    val restingHr: Int? = null,
    val kcal: Int = 0,
    val proteinG: Double = 0.0,
    val waterGlasses: Int = 0,
    val foodItems: Int = 0,
    val slotsDue: Int = 0,
    val slotsKept: Int = 0,
    val slotsMissed: List<String> = emptyList(),
) {
    val screenMin: Int get() = screenMinByCategory.values.sum()
    /** Planned deep-work minutes that were actually focused (null when nothing was planned). */
    val planAdherencePct: Int? get() = if (plannedDeepMin == 0) null else (focusInDeepMin * 100 / plannedDeepMin).coerceIn(0, 100)
}

data class CoachTick(val firings: List<RuleFiring>, val cardsIssued: List<String>)

/** Coach nudges are ordinary §10 rules on bus-only `coach.*` signals: budget, quiet hours, cooldown and mute apply. */
object CoachRules {
    const val DISTRACTION_IN_BLOCK = "coach_distraction_in_block"
    const val OVER_LIMIT = "coach_over_limit"
    const val WORKOUT_DUE = "coach_workout_due"
    const val LOW_PROTEIN = "coach_low_protein"

    const val SIG_DISTRACTION = "coach.distraction_in_block"
    const val SIG_OVER_LIMIT = "coach.over_limit"
    const val SIG_WORKOUT_DUE = "coach.workout_due"
    const val SIG_LOW_PROTEIN = "coach.low_protein"

    /** "No protein logged by 2 PM": only for people who log food (any meal in the last 7 days). */
    const val LOW_PROTEIN_G = 15
    const val LOW_PROTEIN_FROM_MIN = 14 * 60

    const val DISTRACTION_THRESHOLD_MIN = 30
    private const val MIN = 60_000L

    val ALL: List<Rule> = listOf(
        Rule(
            DISTRACTION_IN_BLOCK, "Coach: social/video during a deep-work block",
            RuleTrigger.OnSignal(SIG_DISTRACTION),
            Expr.Cmp("minutes", CmpOp.GE, RuleValue.Num(DISTRACTION_THRESHOLD_MIN.toDouble())),
            RuleAction(nudge = NudgeSpec("{minutes} min on {category} during {block_title}", "Your deep-work block runs until {block_end}.")),
            cooldownMs = 60 * MIN,
        ),
        Rule(
            OVER_LIMIT, "Coach: daily screen-time limit reached",
            RuleTrigger.OnSignal(SIG_OVER_LIMIT),
            Expr.Cmp("minutes", CmpOp.GE, RuleValue.Num(1.0)),
            RuleAction(nudge = NudgeSpec("{category}: {minutes} of {limit} min today", "Your own limit for {category} is reached.")),
            cooldownMs = 4 * 60 * MIN,
        ),
        Rule(
            WORKOUT_DUE, "Coach: planned workout starting soon",
            RuleTrigger.OnSignal(SIG_WORKOUT_DUE),
            Expr.Cmp("in_min", CmpOp.LE, RuleValue.Num(15.0)),
            RuleAction(nudge = NudgeSpec("You planned {title} at {start}", "Starts in {in_min} min.")),
            cooldownMs = 3 * 60 * MIN,
        ),
        Rule(
            LOW_PROTEIN, "Coach: little protein logged by 2 PM",
            RuleTrigger.OnSignal(SIG_LOW_PROTEIN),
            Expr.Cmp("protein_g", CmpOp.LT, RuleValue.Num(LOW_PROTEIN_G.toDouble())),
            RuleAction(nudge = NudgeSpec("{protein_g} g protein logged so far", "Estimate from your food log. Dal, eggs, curd, paneer or chana add protein.")),
            cooldownMs = 20 * 60 * MIN,
        ),
    )
}

/**
 * Deterministic Coach (no LLM). Reads today's plan, the `signals` read model (phone `usage.apps` and
 * `health.daily` from the connectors, Desk `work.activity` from the WorkSensor), check-ins, doses and
 * goals, then:
 * - (a) real-time nudges: emits bus-only `coach.*` signals into the [RulesEngine] (never stored);
 * - (b) evening review card at/after 21:30 IST, (c) weekly review on Sunday at/after 20:00 IST,
 *   plus morning missed-dose and low-refill cards at/after 06:30 IST, all as `coach.card.issued` events
 *   with deterministic ids (idempotent). Medication reminders are Flow D reminders, not nudges.
 * Card text is code-built from numbers and USER-provenance names; it never gives dosing advice.
 */
class CoachEngine(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val bucketMs: Long = 5 * 60_000L,
) {
    private val life = database.lifeQueries
    private val vf = database.vaultFlowQueries
    private val goals = database.goalsQueries
    private val work = database.workQueries
    private val workReader = WorkSignalReader(database)
    private val skillService by lazy { com.vaultflow.shared.skills.SkillService(database, eventStore, clockNowMs) }
    private var skillDaysKey: Pair<Long, Long>? = null
    private var skillDays: com.vaultflow.shared.skills.SkillSignalsResult? = null

    /**
     * Practised minutes of ADDED skills per IST day from the skill map's evidence (laptop work in that skill, done
     * tasks, habits, Skills-screen practice), cached per (event count, minute) so a 30-day range reads it once
     * (lane skills-work-real). Quick logs are not in it: [day] reads those directly.
     */
    private fun trackedSkills(nowMs: Long): com.vaultflow.shared.skills.SkillSignalsResult? {
        val key = database.nightQueries.countEvents().executeAsOne() to nowMs / 60_000L
        if (key == skillDaysKey) return skillDays
        val v = runCatching { skillService.trackedPractice(nowMs) }.getOrNull()
        skillDays = v
        skillDaysKey = key
        return v
    }

    // ---------------- per-day numbers ----------------

    /** [isoDay] = `yyyy-MM-dd` (IST day); for callers without kotlinx-datetime on their classpath (Desk). */
    fun dayOf(isoDay: String, nowMs: Long = clockNowMs()): LifeDay = day(LocalDate.parse(isoDay), nowMs)

    fun day(date: LocalDate, nowMs: Long = clockNowMs()): LifeDay {
        val from = MedSchedule.dayStartMs(date)
        val to = from + DAY_MS
        val end = minOf(to, maxOf(nowMs, from))
        val health = healthFor(date.toString(), from, to, nowMs)
        val meds = life.selectLiveMedications().executeAsList().mapNotNull(Med::from)
        val statements = life.selectDosesBetween(from, to).executeAsList().associate { (it.med_id to it.slot_at) to it.status }
        var scheduled = 0
        var taken = 0
        var missed = 0
        for (m in meds) {
            val st = statements.filterKeys { it.first == m.id }.mapKeys { it.key.second }
            val a = MedSchedule.adherence(m, st, from, to, nowMs)
            scheduled += MedSchedule.slots(m, from, to).size
            taken += a.taken
            missed += a.missed
        }
        val fit = life.selectLiveLogsBetween(LIFE_LOG_FITNESS, from, to).executeAsList()
        val skills = life.selectLiveLogsBetween(LIFE_LOG_SKILL, from, to).executeAsList()
        val tracked = trackedSkills(nowMs)
        val trackedBySkill = tracked?.trackedByDay?.get(date.toString()).orEmpty().mapKeys { LifeCapture.slug(it.key) }
        val skillBySlug = skills.groupBy { it.log_key }.mapValues { (_, v) -> v.sumOf { it.minutes.toInt() } }.toMutableMap()
        for ((k, v) in trackedBySkill) skillBySlug[k] = (skillBySlug[k] ?: 0) + v

        val acts = workReader.activitiesBetween(from, to, nowMs)
        val blocks = vf.selectActivePlanBlocksForDay(date.toString()).executeAsList().filter { it.kind == DayPlanService.KIND_TASK }
        val deep = blocks.map { it.start_at to minOf(it.end_at, end).coerceAtLeast(it.start_at) }
        val usage = usageWindows(from, to, nowMs)
        val focusActs = acts.filter { AppCategories.of(WorkBucketing.normalizeApp(it.app), it.title) !in AppCategories.DISTRACTING }
        val byCat = mutableMapOf<String, Int>()
        for (u in usage) for ((pkg, min) in u.apps) byCat[AppCategories.of(pkg)] = (byCat[AppCategories.of(pkg)] ?: 0) + min
        for (a in acts) {
            val c = AppCategories.of(WorkBucketing.normalizeApp(a.app), a.title)
            if (c != AppCategories.WORK && c != AppCategories.OTHER) byCat[c] = (byCat[c] ?: 0) + a.seconds / 60
        }
        val limits = life.selectAllLimits().executeAsList().filterNot { it.category.startsWith(LifeCommand.TARGET_PREFIX) }
            .mapNotNull { r -> r.limit_min?.let { r.category to it.toInt() } }.toMap()
        val food = life.selectLiveFoodBetween(from, to).executeAsList()
        val meals = food.filter { it.name != FOOD_WATER }
        val (slotsDue, slotsKept, slotsMissed) = slotsFor(date, from, nowMs, focusActs)
        return LifeDay(
            restingHr = health?.third,
            kcal = meals.sumOf { it.kcal.toInt() },
            proteinG = kotlin.math.round(meals.sumOf { it.protein_g } * 10.0) / 10.0,
            waterGlasses = food.filter { it.name == FOOD_WATER }.sumOf { it.qty.toInt() },
            foodItems = meals.size,
            slotsDue = slotsDue, slotsKept = slotsKept, slotsMissed = slotsMissed,
            day = date.toString(),
            sleepMin = health?.first, steps = health?.second,
            dosesScheduled = scheduled, dosesTaken = taken, dosesMissed = missed,
            workoutMin = fit.sumOf { it.minutes.toInt() },
            skillMin = skills.sumOf { it.minutes.toInt() } + (tracked?.trackedDayTotal?.get(date.toString()) ?: 0),
            skillMinBySkill = skillBySlug.filterValues { it > 0 },
            focusMin = focusActs.sumOf { it.seconds } / 60,
            plannedDeepMin = deep.sumOf { ((it.second - it.first) / 60_000L).toInt() },
            focusInDeepMin = deep.sumOf { (s, e) -> focusActs.sumOf { overlapSec(it, s, e) } } / 60,
            contextSwitches = contextSwitches(acts),
            focusMinByProject = focusActs.groupBy { it.repo ?: WorkBucketing.normalizeApp(it.app) }.mapValues { (_, v) -> v.sumOf { it.seconds } / 60 },
            screenMinByCategory = byCat.filterValues { it > 0 },
            distractionInDeepMin = deep.sumOf { (s, e) -> distractionMin(usage, acts, s, e) },
            overLimit = limits.mapNotNull { (cat, lim) -> (byCat[cat] ?: 0).takeIf { it >= lim }?.let { cat to (it to lim) } }.toMap(),
        )
    }

    fun week(endDay: LocalDate, nowMs: Long = clockNowMs()): List<LifeDay> = range(endDay, 7, nowMs)

    /** The [count] IST days ending [endDay] (oldest first); Dashboard Month = 30. */
    fun range(endDay: LocalDate, count: Int, nowMs: Long = clockNowMs()): List<LifeDay> =
        (count.coerceIn(1, 31) - 1 downTo 0).map { day(endDay.minus(DatePeriod(days = it)), nowMs) }

    // ---------------- real-time nudges (a) ----------------

    /** The bus-only coach signals for [now] (pure read; the rules engine decides whether to nudge). */
    fun realtimeSignals(now: Long = clockNowMs()): List<RecordedSignal> {
        val out = mutableListOf<RecordedSignal>()
        val date = IstTime.toLocalDateTime(now).date
        val from = MedSchedule.dayStartMs(date)
        val usage = usageWindows(from, from + DAY_MS, now)
        val acts = workReader.activitiesBetween(from, from + DAY_MS, now)
        val blocks = vf.selectActivePlanBlocksForDay(date.toString()).executeAsList()
        // Distraction inside the current deep-work block.
        blocks.firstOrNull { it.kind == DayPlanService.KIND_TASK && now in it.start_at until it.end_at }?.let { b ->
            val (cat, min) = distractionByCat(usage, acts, b.start_at, now).maxByOrNull { it.value }?.toPair() ?: return@let
            out += sig(CoachRules.SIG_DISTRACTION, "${b.id}|${now / bucketMs}", now) {
                put("minutes", min); put("category", cat); put("block_title", blockTitle(b.kind, b.item_id).take(40)); put("block_end", hhmm(b.end_at))
            }
        }
        // Over a user-set daily limit.
        val today = day(date, now)
        for ((cat, pair) in today.overLimit) {
            out += sig(CoachRules.SIG_OVER_LIMIT, "$cat|${date}", now) { put("category", cat); put("minutes", pair.first); put("limit", pair.second) }
        }
        // A planned workout habit block starting within 15 minutes.
        blocks.firstOrNull { b ->
            b.kind == DayPlanService.KIND_HABIT && b.start_at in now..(now + 15 * 60_000L) && isFitnessTitle(blockTitle(b.kind, b.item_id))
        }?.let { b ->
            out += sig(CoachRules.SIG_WORKOUT_DUE, b.id, now) {
                put("title", blockTitle(b.kind, b.item_id).take(40)); put("start", hhmm(b.start_at)); put("in_min", (b.start_at - now) / 60_000L)
            }
        }
        // Little protein logged by 2 PM (only when the user logs food at all; never before 14:00 or after the evening card).
        val minOfDay = IstTime.toLocalDateTime(now).let { it.hour * 60 + it.minute }
        if (minOfDay in CoachRules.LOW_PROTEIN_FROM_MIN until EVENING_MIN && life.countFoodLogsSince(now - 7 * DAY_MS).executeAsOne() > 0) {
            if (today.proteinG < CoachRules.LOW_PROTEIN_G) {
                out += sig(CoachRules.SIG_LOW_PROTEIN, date.toString(), now) { put("protein_g", today.proteinG.toInt()); put("kcal", today.kcal) }
            }
        }
        return out
    }

    /** Periodic entry point (Desk every sensor tick; phone from its worker): nudges + due cards. */
    suspend fun tick(rules: RulesEngine?, now: Long = clockNowMs()): CoachTick {
        val firings = if (rules == null) emptyList() else realtimeSignals(now).flatMap { rules.onSignal(it) }
        return CoachTick(firings, issueDueCards(now))
    }

    // ---------------- cards (b), (c), morning ----------------

    /** Issues every card whose time has come and that does not exist yet. Returns the new card ids. */
    suspend fun issueDueCards(now: Long = clockNowMs()): List<String> {
        val t = IstTime.toLocalDateTime(now)
        val minute = t.hour * 60 + t.minute
        val cmds = mutableListOf<LifeCommand.IssueCard>()
        if (minute >= MORNING_MIN) cmds += morningCards(now)
        if (minute >= EVENING_MIN) cmds += eveningCard(t.date, now)
        if (t.date.dayOfWeek == DayOfWeek.SUNDAY && minute >= WEEKLY_MIN) cmds += weeklyCard(t.date, now)
        val fresh = cmds.filter { life.selectCardById(it.cardId).executeAsOneOrNull()?.hlc.isNullOrEmpty() }
        if (fresh.isEmpty()) return emptyList()
        eventStore.append(fresh, Actor.SYSTEM)
        return fresh.map { it.cardId }
    }

    fun morningCards(now: Long): List<LifeCommand.IssueCard> {
        val y = MedSchedule.yesterday(now)
        val from = MedSchedule.dayStartMs(y)
        val out = mutableListOf<LifeCommand.IssueCard>()
        for (row in life.selectLiveMedications().executeAsList()) {
            val m = Med.from(row) ?: continue
            val st = life.selectDosesBetween(from, from + DAY_MS).executeAsList().filter { it.med_id == m.id }.associate { it.slot_at to it.status }
            val missed = MedSchedule.slots(m, from, from + DAY_MS).filter { it !in st && it + MedSchedule.GRACE_MS <= now }
            if (missed.isNotEmpty()) {
                val day = y.toString()
                out += card(
                    "coach:${CoachCardIssuedPayload.KIND_MISSED_DOSE}:$day:${m.id}", CoachCardIssuedPayload.KIND_MISSED_DOSE, day,
                    "Not marked: ${m.label}",
                    "No dose recorded yesterday at ${missed.joinToString(", ") { hhmm(it) }}. If you took it, mark it on the Life screen. " +
                        "For any question about a missed dose, ask your doctor or pharmacist.",
                    "warn", m.id, row.caps,
                )
            }
            if (m.active) {
                val takenSince = m.pillsSetAt?.let { life.countTakenSince(m.id, it).executeAsOne().toInt() } ?: 0
                val left = MedSchedule.remaining(m, takenSince)
                if (MedSchedule.isLow(m, left)) {
                    out += card(
                        "coach:${CoachCardIssuedPayload.KIND_LOW_REFILL}:${m.id}:${m.pillsSetAt ?: 0}", CoachCardIssuedPayload.KIND_LOW_REFILL,
                        IstTime.toLocalDateTime(now).date.toString(), "Refill soon: ${m.label}",
                        "About $left dose(s) left (${(left ?: 0) / m.times.size.coerceAtLeast(1)} day(s) at ${m.times.size} a day). Update the count after a refill.",
                        "warn", m.id, row.caps,
                    )
                }
            }
        }
        return out
    }

    fun eveningCard(date: LocalDate, now: Long): LifeCommand.IssueCard {
        val d = day(date, now)
        val lines = summaryLines(d)
        return card(
            "coach:${CoachCardIssuedPayload.KIND_EVENING}:${d.day}", CoachCardIssuedPayload.KIND_EVENING, d.day, "Today, plan vs actual",
            (lines + ("Tomorrow: " + suggestion(d, weekFitness(date, now)))).joinToString("\n"), "info", null, null,
        )
    }

    fun weeklyCard(endDay: LocalDate, now: Long): LifeCommand.IssueCard {
        val days = week(endDay, now)
        val prev = week(endDay.minus(DatePeriod(days = 7)), now)
        fun trend(cur: Int, old: Int) = when { cur > old -> "up from $old"; cur < old -> "down from $old"; else -> "same as last week" }
        val dosesDue = days.sumOf { it.dosesTaken + it.dosesMissed }
        val lines = buildList {
            if (dosesDue > 0) add("Meds: ${pct(days.sumOf { it.dosesTaken }, dosesDue)}% taken (${days.sumOf { it.dosesMissed }} not marked)")
            add("Fitness: ${days.sumOf { it.workoutMin }} min, ${trend(days.sumOf { it.workoutMin }, prev.sumOf { it.workoutMin })}")
            add("Skills: ${days.sumOf { it.skillMin }} min, ${trend(days.sumOf { it.skillMin }, prev.sumOf { it.skillMin })}")
            add("Focus: ${days.sumOf { it.focusMin }} min, ${trend(days.sumOf { it.focusMin }, prev.sumOf { it.focusMin })}")
            add("Screen: ${days.sumOf { it.screenMin }} min, ${trend(days.sumOf { it.screenMin }, prev.sumOf { it.screenMin })}")
            val slotsDue = days.sumOf { it.slotsDue }
            if (slotsDue > 0) add("Ideal week: ${days.sumOf { it.slotsKept }} of $slotsDue slots kept")
            val foodDays = days.filter { it.foodItems > 0 }
            if (foodDays.isNotEmpty()) add("Food (estimate): avg ${foodDays.sumOf { it.kcal } / foodDays.size} kcal, ${foodDays.sumOf { it.proteinG }.toInt() / foodDays.size} g protein on ${foodDays.size} logged day(s)")
            streaks(endDay).takeIf { it.isNotEmpty() }?.let { add("Streaks: " + it.joinToString(", ") { (t, n) -> "$t $n" }) }
            slipped(days).takeIf { it.isNotEmpty() }?.let { add("Slipped: " + it.joinToString(", ")) }
        }
        return card("coach:${CoachCardIssuedPayload.KIND_WEEKLY}:$endDay", CoachCardIssuedPayload.KIND_WEEKLY, endDay.toString(), "This week", lines.joinToString("\n"), "info", null, null)
    }

    /** Lines per area for a day (evening card + Life screen). Areas with no data are left out. */
    fun summaryLines(d: LifeDay): List<String> = buildList {
        if (d.sleepMin != null || d.steps != null) {
            add("Health: " + listOfNotNull(d.sleepMin?.let { "slept ${it / 60}h${(it % 60).toString().padStart(2, '0')}" }, d.steps?.let { "$it steps" }).joinToString(", "))
        }
        if (d.dosesScheduled > 0) add("Meds: ${d.dosesTaken}/${d.dosesScheduled} taken" + if (d.dosesMissed > 0) ", ${d.dosesMissed} not marked" else "")
        add("Fitness: ${d.workoutMin} min")
        add("Work: ${d.focusMin} min focus" + (d.planAdherencePct?.let { ", $it% of ${d.plannedDeepMin} planned deep-work min" } ?: "") + ", ${d.contextSwitches} switches")
        if (d.skillMin > 0) add("Skills: " + d.skillMinBySkill.entries.sortedByDescending { it.value }.joinToString(", ") { "${LifeCapture.display(it.key)} ${it.value} min" })
        if (d.screenMin > 0) {
            val top = d.screenMinByCategory.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).first()
            add("Wellbeing: ${d.screenMin} min screen, most on ${top.key} (${top.value} min)" + if (d.overLimit.isNotEmpty()) ", over limit: ${d.overLimit.keys.sorted().joinToString()}" else "")
        }
        if (d.foodItems > 0 || d.waterGlasses > 0) {
            add("Food (estimate): ${d.kcal} kcal, ${d.proteinG.toInt()} g protein" + if (d.waterGlasses > 0) ", ${d.waterGlasses} glasses water" else "")
        }
        if (d.slotsDue > 0) add("Ideal week: ${d.slotsKept}/${d.slotsDue} slots kept" + if (d.slotsMissed.isNotEmpty()) ", missed ${d.slotsMissed.joinToString()}" else "")
    }

    /** One deterministic suggestion for tomorrow (first matching rule wins). */
    fun suggestion(d: LifeDay, fitnessWeek: Pair<Int, Int?>): String {
        val (weekMin, target) = fitnessWeek
        return when {
            d.dosesMissed > 0 -> "mark each dose when its reminder rings."
            d.slotsMissed.isNotEmpty() -> "protect ${d.slotsMissed.first()}; it is in your ideal week."
            d.distractionInDeepMin >= CoachRules.DISTRACTION_THRESHOLD_MIN -> "keep social and video apps closed during your first deep-work block."
            d.overLimit.isNotEmpty() -> d.overLimit.entries.sortedBy { it.key }.first().let { "stay under your ${it.value.second} min ${it.key} limit." }
            d.planAdherencePct != null && d.planAdherencePct!! < 50 -> "plan fewer deep-work blocks; today ${d.planAdherencePct}% of them were focused."
            target != null && weekMin < target && d.workoutMin == 0 -> "plan a 30-min workout; this week ${weekMin} of ${target} min so far."
            d.skillMin == 0 && skillGoals().isNotEmpty() -> "20 min of ${skillGoals().first()}."
            else -> "keep the same plan shape."
        }
    }

    // ---------------- helpers ----------------

    private fun weekFitness(date: LocalDate, now: Long): Pair<Int, Int?> {
        val monday = date.minus(DatePeriod(days = date.dayOfWeek.ordinal))
        val from = MedSchedule.dayStartMs(monday)
        val min = life.selectLiveLogsBetween(LIFE_LOG_FITNESS, from, minOf(now, from + 7 * DAY_MS) + 1).executeAsList().sumOf { it.minutes.toInt() }
        val target = goals.selectVisibleGoals().executeAsList().firstOrNull { it.area == LifeAreas.FITNESS && it.status == "active" }?.target?.toIntOrNull()
        return min to target
    }

    fun fitnessWeek(date: LocalDate, now: Long = clockNowMs()): Pair<Int, Int?> = weekFitness(date, now)

    private fun skillGoals(): List<String> =
        goals.selectVisibleGoals().executeAsList().filter { it.area == LifeAreas.SKILLS && it.status == "active" }.map { it.title }

    /** Active habits with a streak of 2+ days (top 3). */
    fun habitStreaks(today: LocalDate): List<Pair<String, Int>> = streaks(today)

    private fun streaks(today: LocalDate): List<Pair<String, Int>> =
        goals.selectVisibleHabits().executeAsList().filter { it.status == "active" }.mapNotNull { h ->
            val done = goals.selectDoneHabitDays(h.id).executeAsList().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
            HabitSchedule.streak(h.schedule, done, today).takeIf { it >= 2 }?.let { h.title to it }
        }.sortedByDescending { it.second }.take(3)

    private fun slipped(days: List<LifeDay>): List<String> = buildList {
        if (days.sumOf { it.dosesMissed } > 0) add("${days.sumOf { it.dosesMissed }} dose(s) not marked")
        val lowPlan = days.count { (it.planAdherencePct ?: 100) < 50 }
        if (lowPlan > 0) add("$lowPlan day(s) under 50% of planned deep work")
        val over = days.count { it.overLimit.isNotEmpty() }
        if (over > 0) add("$over day(s) over a screen limit")
    }

    private fun card(id: String, kind: String, day: String, title: String, body: String, severity: String, ref: String?, capsJson: String?) =
        LifeCommand.IssueCard(
            id, CoachCardIssuedPayload(kind, day, title.take(80), body.take(600), severity, ref),
            // Cards derive from sensor data too (usage / work / health signals): never USER-only, never planner context.
            caps = (capsJson?.let(EventCodec::decodeCaps).orEmpty() + CapSource(COACH_CAP)).distinct().sorted(),
        )

    private class UsageWindow(val start: Long, val end: Long, val apps: Map<String, Int>)

    private fun usageWindows(from: Long, to: Long, now: Long): List<UsageWindow> =
        work.selectSignalsBetween(SignalKinds.USAGE_APPS, from, to, now).executeAsList().mapNotNull { r ->
            val o = runCatching { EventCodec.json.parseToJsonElement(r.data_) as JsonObject }.getOrNull() ?: return@mapNotNull null
            val s = (o["window_start"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val e = (o["window_end"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val apps = (o["apps"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.longOrNull?.let { k to it.toInt() } }?.toMap().orEmpty()
            UsageWindow(s, e, apps)
        }

    /** (sleep_min, steps, resting_hr) of the Health Connect daily aggregate for [day], or null. */
    private fun healthFor(day: String, from: Long, to: Long, now: Long): Triple<Int?, Int?, Int?>? {
        val hideStarter = com.vaultflow.shared.datatools.StarterGate.hidesStarterSignals(database) // removed starter pack
        val rows = work.selectSignalsBetween(SignalKinds.HEALTH_DAILY, from - DAY_MS, to + DAY_MS, now).executeAsList()
            .filter { com.vaultflow.shared.datatools.StarterGate.visible(it.source, hideStarter) }
        val o = rows.mapNotNull { runCatching { EventCodec.json.parseToJsonElement(it.data_) as JsonObject }.getOrNull() }
            .lastOrNull { (it["day"] as? JsonPrimitive)?.content == day }
        fun n(k: String) = (o?.get(k) as? JsonPrimitive)?.longOrNull?.toInt()
        // Tracked nights (phone screen-off time / Health Connect session / owner fix) fill or refine sleep.
        val sleep = runCatching { com.vaultflow.shared.sleep.SleepReadModel(database).preferredMinutes(day, n("sleep_min")?.toLong()) }.getOrNull()?.toInt()
        if (o == null && sleep == null) return null
        return Triple(sleep, n("steps"), n("resting_hr"))
    }

    /**
     * Ideal-week check for one day: each template occurrence that has ended counts as kept when matching
     * activity happened in it (fitness / skill log within ±60 min, ≥ 50% focused minutes for deep work,
     * otherwise a done plan block inside the slot). Returns (due, kept, missed labels with time).
     */
    private fun slotsFor(date: LocalDate, from: Long, nowMs: Long, focusActs: List<WorkActivity>): Triple<Int, Int, List<String>> {
        val templates = DayPlanService.slotTemplatesOf(life).filter { it.appliesOn(date) }
        if (templates.isEmpty()) return Triple(0, 0, emptyList())
        val fit = life.selectLiveLogsBetween(LIFE_LOG_FITNESS, from, from + DAY_MS).executeAsList().map { it.at }
        val skill = life.selectLiveLogsBetween(LIFE_LOG_SKILL, from, from + DAY_MS).executeAsList().map { it.at }
        val progress = goals.selectBlockProgressForDay("plan:$date:%").executeAsList().associateBy { it.block_id }
        val doneBlocks = vf.selectActivePlanBlocksForDay(date.toString()).executeAsList()
            .filter { progress[it.id]?.status == com.vaultflow.shared.store.GoalsProjector.STATUS_DONE }
        var due = 0
        var kept = 0
        val missed = mutableListOf<String>()
        for (t in templates) {
            val s = from + t.startMin * 60_000L
            val e = from + t.endMin * 60_000L
            if (e > nowMs || s < t.createdAtMs) continue
            due++
            val ok = when {
                t.isDeepWork -> focusActs.sumOf { overlapSec(it, s, e) } / 60 * 2 >= t.durationMin
                t.area == SlotTemplates.AREA_FITNESS -> fit.any { it in (s - HOUR_MS)..(e + HOUR_MS) }
                t.area == SlotTemplates.AREA_SKILLS -> skill.any { it in (s - HOUR_MS)..(e + HOUR_MS) }
                else -> false
            } || doneBlocks.any { it.start_at < e && s < it.end_at }
            if (ok) kept++ else missed += "${t.label} ${SlotTemplates.hhmm(t.startMin)}"
        }
        return Triple(due, kept, missed)
    }

    private fun overlapSec(a: WorkActivity, s: Long, e: Long): Int {
        val ov = minOf(a.bucketStartMs + bucketMs, e) - maxOf(a.bucketStartMs, s)
        return if (ov <= 0) 0 else (a.seconds * ov / bucketMs).toInt()
    }

    /** Distracting minutes per category inside [s, e): phone windows pro rata + Desk buckets pro rata. */
    private fun distractionByCat(usage: List<UsageWindow>, acts: List<WorkActivity>, s: Long, e: Long): Map<String, Int> {
        val m = mutableMapOf<String, Double>()
        for (u in usage) {
            val ov = minOf(u.end, e) - maxOf(u.start, s)
            if (ov <= 0) continue
            val frac = ov.toDouble() / (u.end - u.start)
            for ((pkg, min) in u.apps) {
                val c = AppCategories.of(pkg)
                if (c in AppCategories.DISTRACTING) m[c] = (m[c] ?: 0.0) + min * frac
            }
        }
        for (a in acts) {
            val c = AppCategories.of(WorkBucketing.normalizeApp(a.app), a.title)
            if (c in AppCategories.DISTRACTING) m[c] = (m[c] ?: 0.0) + overlapSec(a, s, e) / 60.0
        }
        return m.mapValues { kotlin.math.round(it.value).toInt() }.filterValues { it > 0 }
    }

    private fun distractionMin(usage: List<UsageWindow>, acts: List<WorkActivity>, s: Long, e: Long): Int =
        distractionByCat(usage, acts, s, e).values.sum()

    private fun contextSwitches(acts: List<WorkActivity>): Int {
        val seq = acts.sortedBy { it.bucketStartMs }.map { it.repo ?: WorkBucketing.normalizeApp(it.app) }
        return seq.zipWithNext().count { (a, b) -> a != b }
    }

    private fun blockTitle(kind: String, itemId: String?): String = itemId?.let {
        if (kind == DayPlanService.KIND_HABIT) goals.selectHabitById(it).executeAsOneOrNull()?.title else vf.selectItemById(it).executeAsOneOrNull()?.title
    } ?: "your block"

    private fun isFitnessTitle(title: String): Boolean = LifeCapture.parse("$title 30 min") is LifeCaptureIntent.Workout

    private fun hhmm(ms: Long): String = IstTime.toLocalDateTime(ms).let { "${it.hour.toString().padStart(2, '0')}:${it.minute.toString().padStart(2, '0')}" }

    private fun pct(a: Int, b: Int) = if (b == 0) 0 else (a * 100 + b / 2) / b

    private fun sig(kind: String, key: String, now: Long, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        RecordedSignal(Signal(SignalIds.of(kind, key), "coach", kind, now, buildJsonObject(build)), listOf(CapSource(COACH_CAP)))

    companion object {
        const val COACH_CAP = "SENSOR:coach"
        const val MORNING_MIN = 6 * 60 + 30
        const val EVENING_MIN = 21 * 60 + 30
        const val WEEKLY_MIN = 20 * 60
        private const val DAY_MS = 86_400_000L
        private const val HOUR_MS = 3_600_000L
    }
}

/** IST helpers shared by the life screens. */
internal fun istDate(ms: Long): LocalDate = IstTime.toLocalDateTime(ms).date
internal fun istMs(date: LocalDate, time: LocalTime): Long = IstTime.toEpochMs(LocalDateTime(date, time))
internal fun LocalDate.nextDay(): LocalDate = plus(DatePeriod(days = 1))
